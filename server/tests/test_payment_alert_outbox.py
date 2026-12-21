"""Доставка ошибок в тестовый лог: никаких вызовов кассы или Telegram."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar import pay_notify
from sonar.db import connect
from test_pay_notify import app, bot, client  # noqa: F401


class FakeGroup:
    def __init__(self, number=12, fail=False):
        self.chat_id, self.thread_id, self.fail = number, 4, fail
        self.sent, self.attempts = [], 0

    async def send(self, message):
        self.attempts += 1
        if self.fail:
            raise TimeoutError("do not log token=PRIVATE")
        self.sent.append(message)


def test_failed_send_survives_restart_without_duplicate(tmp_path, monkeypatch, caplog):
    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)
    db = tmp_path / "payments.db"
    first_group = FakeGroup(fail=True)
    st = SimpleNamespace(con=connect(db), pay_log=first_group)
    key = "technical:generated-id:mismatch"
    assert asyncio.run(pay_notify._send(st, key, "Сверить оплату", durable=True)) is False
    assert st.con.execute("SELECT attempts FROM pay_notify_outbox").fetchone()[0] == 1
    assert asyncio.run(pay_notify._send(st, key, "Сверить оплату", durable=True)) is False
    assert first_group.attempts == 1 and "PRIVATE" not in caplog.text
    st.con.close()

    at += 5 * 60_000
    second_group = FakeGroup()
    restarted = SimpleNamespace(con=connect(db), pay_log=second_group)
    assert asyncio.run(pay_notify.retry_pending(restarted)) == 1
    assert second_group.sent == ["Сверить оплату"]
    assert asyncio.run(pay_notify._send(restarted, key, "Сверить оплату", durable=True)) is False
    assert asyncio.run(pay_notify.retry_pending(restarted)) == 0
    assert second_group.attempts == 1


def test_absent_destination_waits_and_changed_destination_never_receives_old_alert(tmp_path, monkeypatch):
    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)
    st = SimpleNamespace(con=connect(tmp_path / "payments.db"), pay_log=None)
    assert asyncio.run(pay_notify._send(st, "technical:absent", "Ждём группу", durable=True)) is False
    assert asyncio.run(pay_notify.retry_pending(st)) == 0
    pending = st.con.execute("SELECT attempts, target_chat FROM pay_notify_outbox").fetchone()
    assert tuple(pending) == (0, None)
    original = FakeGroup(12)
    st.pay_log = original
    assert asyncio.run(pay_notify.retry_pending(st)) == 1
    assert original.sent == ["Ждём группу"]
    original.fail = True
    assert asyncio.run(pay_notify._send(st, "technical:original", "Только исходная группа", durable=True)) is False
    new_group = FakeGroup(13)
    st.pay_log = new_group
    at += 5 * 60_000
    assert asyncio.run(pay_notify.retry_pending(st)) == 0 and not new_group.sent
    original.fail = False
    st.pay_log = original
    assert asyncio.run(pay_notify.retry_pending(st)) == 1
    assert original.sent == ["Ждём группу", "Только исходная группа"]


def test_two_workers_claim_one_alert(tmp_path, monkeypatch):
    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)
    db = tmp_path / "payments.db"
    one = SimpleNamespace(con=connect(db), pay_log=None)
    assert asyncio.run(pay_notify._send(one, "technical:concurrent", "Один раз", durable=True)) is False

    class YieldingGroup(FakeGroup):
        async def send(self, message):
            await asyncio.sleep(0)
            await super().send(message)

    group = YieldingGroup()
    one.pay_log = group
    two = SimpleNamespace(con=connect(db), pay_log=group)

    async def drain_both():
        return await asyncio.gather(pay_notify.retry_pending(one), pay_notify.retry_pending(two))

    assert sum(asyncio.run(drain_both())) == 1
    assert group.sent == ["Один раз"]


def test_expiration_without_group_drops_and_marks_alert(tmp_path, monkeypatch, caplog):
    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)
    st = SimpleNamespace(con=connect(tmp_path / "payments.db"), pay_log=None)
    assert asyncio.run(pay_notify._send(st, "technical:expired", "Просрочено", durable=True)) is False
    at += pay_notify.OUTBOX_LIFE_MS
    assert asyncio.run(pay_notify.retry_pending(st)) == 0
    assert st.con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] == 0
    assert "вышел срок повторов" in caplog.text
    st.pay_log = FakeGroup()
    assert asyncio.run(pay_notify._send(st, "technical:expired", "Просрочено", durable=True)) is False
    assert not st.pay_log.sent


def test_mismatch_callback_preserves_queue_and_business_result_without_provider_retry(client, app, con, bot, monkeypatch):
    from sonar import payments
    from test_pay_notify import CALLBACK
    from test_payments import add_user

    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)
    uid = add_user(con, "owner_outbox_mismatch")
    order = payments.create_test_topup(con, uid)
    payments.attach(con, order.id, "mismatch-notify", invoice_kopecks=1000)
    app.state.platega.states["mismatch-notify"] = {
        "id": "mismatch-notify", "payload": order.id, "status": "CONFIRMED", "paymentMethod": 2,
        "paymentDetails": {"amount": "10.11", "currency": "RUB"},
    }
    bot.fail = True
    posted = client.post(CALLBACK, json={"id": "mismatch-notify", "status": "CONFIRMED"})
    assert posted.status_code == 200 and posted.json() == {"ok": True}
    assert payments.get(con, order.id).status == "mismatch" and payments.balance(con, uid) == 0
    assert con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] == 1
    assert con.execute("SELECT message FROM pay_notify_outbox").fetchone()[0].find("10.11 RUB") >= 0
    app.state.platega = None
    bot.fail = False
    at += 5 * 60_000
    assert asyncio.run(pay_notify.retry_pending(app.state)) == 1
    assert len(bot.sent) == 1 and payments.balance(con, uid) == 0



@pytest.mark.parametrize(("amount", "expected_status", "expected_balance"), [
    ("10.11", "mismatch", 0), ("10.10", "paid", 10),
])
def test_queue_storage_rollback_does_not_change_callback_or_payment_state(
        client, app, con, bot, caplog, amount, expected_status, expected_balance):
    from sonar import payments
    from test_pay_notify import CALLBACK
    from test_payments import add_user

    uid = add_user(con, "owner_outbox_storage")
    order = payments.create_test_topup(con, uid)
    payments.attach(con, order.id, "missing-outbox", invoice_kopecks=1000)
    app.state.platega.states["missing-outbox"] = {
        "id": "missing-outbox", "payload": order.id, "status": "CONFIRMED", "paymentMethod": 2,
        "paymentDetails": {"amount": amount, "currency": "RUB"},
    }
    # Force SQLite itself to roll back the transaction on outbox INSERT, as can happen with SQLITE_FULL.
    con.execute("CREATE TRIGGER outbox_write_failed BEFORE INSERT ON pay_notify_outbox"
                " BEGIN SELECT RAISE(ROLLBACK, 'database or disk is full'); END")
    response = client.post(CALLBACK, json={"id": "missing-outbox", "status": "CONFIRMED"})
    assert response.status_code == 200 and response.json() == {"ok": True}
    assert payments.get(con, order.id).status == expected_status
    assert payments.balance(con, uid) == expected_balance
    assert con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] == 0
    if expected_status == "mismatch":
        assert not bot.sent and "не сохранено" in caplog.text
    else:
        assert len(bot.sent) == 1 and "баланс пополнен" in bot.sent[0]["text"]


def test_transient_checkout_error_does_not_queue_a_stale_alert(client, app, con, bot):
    from test_payments import add_user, order

    add_user(con, "optional_notification")
    app.state.platega.fail = True
    bot.fail = True
    assert order(client, username="optional_notification").status_code == 502
    assert con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] == 0
    app.state.platega.fail = False
    bot.fail = False
    assert order(client, username="optional_notification").status_code == 201
    assert asyncio.run(pay_notify.retry_pending(app.state)) == 0
    assert not bot.sent


def test_attempt_budget_is_consumed_even_if_worker_cancels_mid_send(tmp_path, monkeypatch, caplog):
    at = 2_000_000_000_000
    monkeypatch.setattr(pay_notify, "now_ms", lambda: at)

    class CancelledGroup(FakeGroup):
        async def send(self, message):
            raise asyncio.CancelledError

    st = SimpleNamespace(con=connect(tmp_path / "payments.db"), pay_log=CancelledGroup())
    monkeypatch.setattr(pay_notify, "OUTBOX_MAX_ATTEMPTS", 1)
    with pytest.raises(asyncio.CancelledError):
        asyncio.run(pay_notify._send(st, "technical:crashed", "Расхождение", durable=True))
    assert st.con.execute("SELECT attempts FROM pay_notify_outbox").fetchone()[0] == 1
    st.pay_log = FakeGroup()
    at += pay_notify.OUTBOX_LEASE_MS
    assert asyncio.run(pay_notify.retry_pending(st)) == 0
    assert st.con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] == 0
    assert not st.pay_log.sent and "исчерпан лимит попыток" in caplog.text
