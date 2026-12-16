"""Уведомления об оплате в группу поддержки (pay_notify.py, Э6 пункт E): одно сообщение на событие, без повторов
колбэка, без почты и ключей, сбой отправки заказ не трогает."""
import asyncio

import pytest
from fastapi.testclient import TestClient

from sonar import pay_notify, payments, subs
from sonar.api import pay
from sonar.config import Settings
from sonar.db import now_ms
from sonar.pay_notify import PayLog
from sonar.platega import PlategaError
from sonar.web import create_app

from test_payments import HOOK, MERCHANT, SECRET, FakePlatega, add_user, order

GROUP = -1003910646265
CALLBACK = "/api/pay/platega/callback"


class FakeBot:
    def __init__(self):
        self.sent, self.fail = [], False

    async def send_message(self, **kw):
        if self.fail:
            raise RuntimeError("Forbidden: bot is not a member of the supergroup chat")
        self.sent.append(kw)


@pytest.fixture
def bot():
    return FakeBot()


@pytest.fixture
def app(con, tmp_path, bot):
    app = create_app(con, Settings(data_dir=tmp_path, platega_merchant_id=MERCHANT, platega_secret=SECRET))
    app.state.platega = FakePlatega()
    app.state.settings.platega_methods = (2, 11)
    app.state.pay_log = PayLog(bot, GROUP)
    return app


@pytest.fixture
def client(app):
    return TestClient(app, base_url="http://testserver")


def hook(client, app, status, platega_status=None, **extra):
    tx = app.state.platega.states["tx-1"]
    tx["status"] = platega_status or status
    if "refundStatus" in extra:
        tx["refundStatus"] = extra["refundStatus"]
    return client.post(CALLBACK, json={"id": "tx-1", "status": status, "amount": 765, "currency": "RUB", **extra},
                       headers=HOOK)


def paid_order(client, app, con):
    bob = con.execute("SELECT id FROM users WHERE username = 'bob'").fetchone()
    bob = bob[0] if bob else add_user(con, "bob")
    oid = order(client).json()["order_id"]
    assert hook(client, app, "CONFIRMED").status_code == 200
    return bob, oid


def texts(bot):
    return [m["text"] for m in bot.sent]


# ---- события ----

def test_paid_one_message_to_support_group(client, app, con, bot):
    _, oid = paid_order(client, app, con)
    assert len(bot.sent) == 1
    m = bot.sent[0]
    assert m["chat_id"] == GROUP and m["message_thread_id"] is None
    assert m["text"].startswith(f"Оплата: заказ {oid[-8:]}, 765 ₽, СБП, @bob — оплачено")
    assert "Echo" in m["text"] and "tx-1" in m["text"] and "МСК" in m["text"]


def test_thread_is_passed_when_set(client, app, con, bot):
    app.state.pay_log = PayLog(bot, GROUP, thread_id=7)
    paid_order(client, app, con)
    assert [(m["chat_id"], m["message_thread_id"]) for m in bot.sent] == [(GROUP, 7)]


def test_mismatch_disputed_chargeback_refund_each_one_message(client, app, con, bot):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"]["paymentDetails"] = {"amount": 10, "currency": "RUB"}
    hook(client, app, "CONFIRMED")
    assert payments.get(con, oid).status == "mismatch"
    assert len(bot.sent) == 1 and "расхождение" in bot.sent[0]["text"] and subs.effective(con, bob) is None

    # новый заказ: оплачен → спор → возврат банком
    oid2 = order(client).json()["order_id"]
    tx = app.state.platega.states["tx-2"]
    app.state.platega.states["tx-1"] = tx

    def hook2(status, platega_status=None, **extra):
        tx["status"] = platega_status or status
        return client.post(CALLBACK, json={"id": "tx-2", "status": status, "amount": 765, "currency": "RUB", **extra},
                           headers=HOOK)

    hook2("CONFIRMED")
    hook2("DISPUTED", "CONFIRMED")
    hook2("DISPUTED", "CONFIRMED")          # повтор
    hook2("CHARGEBACKED")
    hook2("CHARGEBACKED")                   # повтор
    kinds = [t.split(" — ")[1].split("\n")[0] for t in texts(bot)[1:]]
    assert len(kinds) == 3
    assert kinds[0] == "оплачено" and kinds[1].startswith("открыт спор") and kinds[2].startswith("возврат платежа банком")
    assert all(f"заказ {oid2[-8:]}" in t for t in texts(bot)[1:])


def test_second_dispute_after_release_notifies_again(client, app, con, bot):
    import time
    paid_order(client, app, con)
    hook(client, app, "DISPUTED", "CONFIRMED")
    hook(client, app, "DISPUTED", "CONFIRMED")          # повтор того же спора — молчит
    assert sum("открыт спор" in t for t in texts(bot)) == 1
    time.sleep(0.01)
    hook(client, app, "CONFIRMED")                      # спор снят
    time.sleep(0.01)
    hook(client, app, "DISPUTED", "CONFIRMED")          # открыт новый
    assert sum("открыт спор" in t for t in texts(bot)) == 2


def test_own_refund_chargeback_is_announced_as_refund(client, app, con, bot):
    from sonar.admin import users
    paid_order(client, app, con)
    oid = con.execute("SELECT id FROM payments").fetchone()[0]
    users.audit(con, "owner", "pay_refund", oid, reason="просили", outcome="accepted", refund_id="r-1")
    hook(client, app, "CHARGEBACKED")
    assert payments.get(con, oid).status == "refunded"
    assert "возврат по запросу владельца выполнен" in texts(bot)[-1] and "chargeback" not in texts(bot)[-1]


def test_refund_dedup_by_refund_id(client, app, con, bot):
    paid_order(client, app, con)
    for _ in range(2):
        hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundStatus="Succeeded", refundId="r-1")
    hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundStatus="Succeeded", refundId="r-2")   # заказ уже refunded: noop
    assert len(bot.sent) == 2 and "возврат по запросу владельца выполнен, оплаченный срок оборван" in bot.sent[1]["text"]


def test_callback_retry_sends_no_second_message(client, app, con, bot):
    paid_order(client, app, con)
    for _ in range(3):
        assert hook(client, app, "CONFIRMED").status_code == 200
    assert len(bot.sent) == 1


def test_dedup_key_blocks_repeat_even_if_apply_says_paid_again(con, app, bot):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2,))
    payments.attach(con, o.id, "tx-1")
    payments.apply(con, o.id, "CONFIRMED", 765, "RUB")
    assert asyncio.run(pay_notify.announce(app.state, o.id, "paid", "tx-1:CONFIRMED")) is True
    assert asyncio.run(pay_notify.announce(app.state, o.id, "paid", "tx-1:CONFIRMED")) is False
    assert len(bot.sent) == 1


def test_quiet_outcomes_send_nothing(con, app, bot):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2,))
    for outcome in ("noop", "canceled", "released"):
        assert asyncio.run(pay_notify.announce(app.state, o.id, outcome)) is False
    assert bot.sent == []


# ---- сбой отправки ----

def test_send_failure_does_not_break_callback_or_credit(client, app, con, bot, caplog):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    bot.fail = True
    with caplog.at_level("WARNING"):
        r = hook(client, app, "CONFIRMED")
    assert r.status_code == 200 and r.json() == {"ok": True}
    assert payments.get(con, oid).status == "paid" and subs.effective(con, bob) is not None
    assert any("не ушло в группу поддержки" in rec.message for rec in caplog.records)


def test_send_timeout_does_not_hang(client, app, con, monkeypatch):
    class Slow:
        async def send_message(self, **kw):
            await asyncio.sleep(30)
    monkeypatch.setattr(pay_notify, "SEND_TIMEOUT_S", 0.05)
    app.state.pay_log = PayLog(Slow(), GROUP)
    bob, oid = paid_order(client, app, con)
    assert payments.get(con, oid).status == "paid"


def test_after_failed_send_key_is_free_for_next_try(client, app, con, bot):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2,))
    payments.attach(con, o.id, "tx-1")
    bot.fail = True
    assert asyncio.run(pay_notify.announce(app.state, o.id, "paid", "tx-1:CONFIRMED")) is False
    bot.fail = False
    assert asyncio.run(pay_notify.announce(app.state, o.id, "paid", "tx-1:CONFIRMED")) is True


def test_no_group_no_messages_no_errors(client, app, con, bot):
    app.state.pay_log = None
    bob, oid = paid_order(client, app, con)
    assert payments.get(con, oid).status == "paid" and bot.sent == []


def test_owner_hook_still_called(client, app, con, bot):
    notices = []

    async def on_payment(order_id, outcome):
        notices.append((order_id, outcome))
    app.state.on_payment = on_payment
    _, oid = paid_order(client, app, con)
    assert notices == [(oid, "paid")] and len(bot.sent) == 1


# ---- висит дольше часа и ошибки сверки ----

def aged_order(con, client, age_ms):
    add_user(con, "bob")
    oid = order(client).json()["order_id"]
    now = now_ms()
    con.execute("UPDATE payments SET created_at = ?, checked_at = ? WHERE id = ?", (now - age_ms, now - 10 * 60_000, oid))
    return oid


def run_loop(st, seconds=0.25):
    async def go():
        task = asyncio.create_task(pay.reconcile_loop(st, every_s=0.01))
        await asyncio.sleep(seconds)
        task.cancel()
    asyncio.run(go())


def test_pending_over_hour_one_message_and_no_repeat(client, app, con, bot):
    oid = aged_order(con, client, 61 * 60_000)
    run_loop(app.state)
    assert len(bot.sent) == 1
    t = bot.sent[0]["text"]
    assert t.startswith(f"Оплата: заказ {oid[-8:]}, 765 ₽, СБП, @bob — не оплачен уже больше часа")
    con.execute("UPDATE payments SET checked_at = 0 WHERE id = ?", (oid,))
    run_loop(app.state)                       # повторный проход сверки — без повтора
    assert len(bot.sent) == 1


def test_pending_under_hour_is_silent(client, app, con, bot):
    aged_order(con, client, 30 * 60_000)
    run_loop(app.state)
    assert bot.sent == []


def test_pending_that_got_paid_is_not_reported_as_stuck(client, app, con, bot):
    oid = aged_order(con, client, 90 * 60_000)
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    run_loop(app.state)
    assert payments.get(con, oid).status == "paid"
    assert len(bot.sent) == 1 and "оплачено" in bot.sent[0]["text"]


def test_reconcile_error_once_per_order_per_hour(client, app, con, bot):
    oid = aged_order(con, client, 10 * 60_000)
    app.state.platega.fail = True
    o = payments.get(con, oid)
    for _ in range(3):
        assert asyncio.run(pay.check_order(app.state, o)) == "noop"
    assert len(bot.sent) == 1 and "ошибка сверки с Platega: нет связи" in bot.sent[0]["text"]
    # через час снова можно
    con.execute("UPDATE kv SET value = ? WHERE key = ?", (str(now_ms() - 61 * 60_000), f"paynotify:{oid}:recon-error"))
    asyncio.run(pay.check_order(app.state, o))
    assert len(bot.sent) == 2


def test_reconcile_unexpected_exception_is_reported_by_class_name(client, app, con, bot, caplog):
    oid = aged_order(con, client, 10 * 60_000)

    async def boom(tid):
        raise ValueError("secret-token user@example.com")
    app.state.platega.status = boom
    run_loop(app.state)
    texts_ = texts(bot)
    assert len(texts_) == 1 and "ValueError" in texts_[0] and oid[-8:] in texts_[0]
    assert "secret-token" not in texts_[0] and "example.com" not in texts_[0]
    assert "ValueError" in caplog.text and oid[-8:] in caplog.text
    assert "secret-token" not in caplog.text and "example.com" not in caplog.text


# ---- касса ----

def test_kassa_error_throttled_and_cleaned(app, bot):
    st = app.state
    st.settings.platega_secret, st.settings.platega_merchant_id = "sec-ret-0123", "merch-0456"
    text = "GET /balance/all: 401, ключ sec-ret-0123 / merch-0456, user@mail.ru"
    assert asyncio.run(pay_notify.notify_kassa_error(st, text)) is True
    assert asyncio.run(pay_notify.notify_kassa_error(st, text)) is False
    assert asyncio.run(pay_notify.notify_kassa_error(st, "DNS: не резолвится")) is True
    assert len(bot.sent) == 2
    first = bot.sent[0]["text"]
    assert first.startswith("Касса Platega: ") and "sec-ret" not in first and "merch-0456" not in first
    assert "mail.ru" not in first


def test_kassa_error_without_group_is_silent(app):
    app.state.pay_log = None
    assert asyncio.run(pay_notify.notify_kassa_error(app.state, "x")) is False


# ---- текст ----

def test_text_has_no_email_or_secrets(client, app, con, bot):
    bob = add_user(con, "bob")
    con.execute("UPDATE users SET login = 'bob@mail.ru' WHERE id = ?", (bob,))
    paid_order(client, app, con)
    t = bot.sent[0]["text"]
    assert "@mail.ru" not in t and "@telegram.org" not in t and "@bob" in t
    assert SECRET not in t and MERCHANT not in t and "X-Secret" not in t
    assert "<" not in t           # обычный текст, без разметки


def test_deleted_account_text(con, app, bot):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2,))
    con.execute("UPDATE payments SET user_id = NULL, method = NULL WHERE id = ?", (o.id,))   # старый заказ без способа
    assert asyncio.run(pay_notify.announce(app.state, o.id, "mismatch")) is True
    assert "аккаунт удалён" in bot.sent[0]["text"] and "способ не выбран" in bot.sent[0]["text"]
