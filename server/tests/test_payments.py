"""Оплата Sonar Deep (payments.py, api/pay.py): цены как у клиентов, заказ, вебхук Platega, рефералка, места, баланс."""
import hashlib
import itertools
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import payments, subs
from sonar.config import Settings
from sonar.db import now_ms
from sonar.platega import Created, PlategaError
from sonar.web import create_app

REPO = Path(__file__).resolve().parents[2]
_numbers = itertools.count(1)
MERCHANT, SECRET = "m-1", "s-1"


def add_user(con, name, referred_by=None, token=None):
    uid = f"u_{name}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, referred_by)"
                " VALUES (?,?,?,?,?,?,?)", (uid, next(_numbers), name, name, name, 1, referred_by))
    if token:
        con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, created_at, last_seen_at)"
                    " VALUES (?,?,?,'dev-1','PC','windows',1,1)", (f"s_{name}", uid, hashlib.sha256(token.encode()).hexdigest()))
    return uid


class FakePlatega:
    """Вместо HTTP: запоминает созданные платежи, статус отдаёт из словаря."""

    def __init__(self):
        self.created, self.states, self.fail = [], {}, False

    def authentic(self, headers):
        return headers.get("x-merchantid") == MERCHANT and headers.get("x-secret") == SECRET

    async def create(self, **kw):
        if self.fail:
            raise PlategaError("нет связи")
        self.created.append(kw)
        tid = f"tx-{len(self.created)}"
        self.states[tid] = {"id": tid, "status": "PENDING", "payload": kw["order_id"],
                            "paymentDetails": {"amount": kw["amount"], "currency": "RUB"}}
        return Created(tid, f"https://pay.example/{tid}")

    async def status(self, tid):
        if self.fail:
            raise PlategaError("нет связи")
        return self.states.get(tid)


@pytest.fixture
def app(con, tmp_path):
    app = create_app(con, Settings(data_dir=tmp_path))
    app.state.platega = FakePlatega()
    app.state.settings.platega_methods = (2, 11)
    app.state.notices = []

    async def on_payment(order_id, outcome):
        app.state.notices.append((order_id, outcome))
    app.state.on_payment = on_payment
    return app


@pytest.fixture
def client(app):
    return TestClient(app, base_url="http://testserver")


HOOK = {"X-MerchantId": MERCHANT, "X-Secret": SECRET}


def order(client, **kw):
    data = {"username": "bob", "plan": "echo", "period": "3m", "method": 2, "agree": True, **kw}
    return client.post("/api/pay/orders", json=data)


# ---- цены ----

def test_prices_match_site_plans_json():
    data = json.loads((REPO / "site/data/plans.json").read_text())
    assert {p["id"]: (p["seats"], p["monthly"]) for p in data["plans"]} == {k: (v[1], v[2]) for k, v in subs.PLANS.items()}
    assert {p["id"]: (p["months"], p["discount"]) for p in data["periods"]} == payments.PERIODS


def test_price_rounds_down_to_five():
    assert payments.price("ping", "1m") == 150
    assert payments.price("ping", "3m") == 405
    assert payments.price("echo", "12m") == 2565
    with pytest.raises(payments.PayError):
        payments.price("ping", "2m")


# ---- заказ ----

def test_order_needs_agreement_and_known_user(client, con):
    add_user(con, "bob")
    assert order(client, agree=False).json()["error"]["code"] == "agree_required"
    r = order(client, username="nobody")
    assert r.status_code == 404 and r.json()["error"]["code"] == "user_not_found"
    assert order(client, method=14).json()["error"]["code"] == "bad_method"
    assert order(client, plan="gold").json()["error"]["code"] == "bad_plan"


def test_default_platega_methods_are_sbp_and_crypto():
    assert Settings().platega_methods == (2, 13)


def test_order_without_method_is_rejected(client, con):
    uid = add_user(con, "bob")
    for bad in (None, "2", True, 2.5):
        r = order(client, method=bad)
        assert r.status_code == 400 and r.json()["error"]["code"] == "bad_method", bad
    data = {"username": "bob", "plan": "echo", "period": "3m", "agree": True}      # ключа method нет вовсе
    r = client.post("/api/pay/orders", json=data)
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_method"
    assert con.execute("SELECT COUNT(*) FROM payments WHERE user_id = ?", (uid,)).fetchone()[0] == 0


def test_order_with_default_methods_only_sbp_and_crypto(client, app, con):
    app.state.settings.platega_methods = Settings().platega_methods
    add_user(con, "bob")
    assert order(client, method=11).json()["error"]["code"] == "bad_method"
    assert order(client, method=2).status_code == 201
    assert order(client, method=13).status_code == 201


def test_order_off_without_keys(con, tmp_path):
    client = TestClient(create_app(con, Settings(data_dir=tmp_path)))
    add_user(con, "bob")
    assert order(client).status_code == 503
    assert client.get("/api/config").json()["payments"] == {"enabled": False, "methods": [], "any": False}


def test_order_created_with_server_price(client, app, con):
    add_user(con, "bob")
    r = order(client, amount=1, lang="en")
    assert r.status_code == 201
    body = r.json()
    assert body["amount"] == 765 and body["url"] == "https://pay.example/tx-1"
    sent = app.state.platega.created[0]
    assert sent["amount"] == 765 and sent["method"] == 2
    assert sent["return_url"].endswith(f"/en/pay/?order={body['order_id']}")
    assert payments.get(con, body["order_id"]).status == "pending"


def test_one_checkout_after_delayed_provider_lost_response_and_reordered_events(client, app, con, monkeypatch):
    """TRIAL20. Вторая попытка уже во время ожидания кассы, затем потерянный ответ."""
    uid = add_user(con, "bob")
    checkout = "017b37a9-390d-4cf6-bcd3-099af817365b"
    provider = app.state.platega
    create = provider.create

    async def delayed(**kw):
        # До первого ответа ключ уже должен быть записан вместе с заказом.
        with pytest.raises(payments.PayError) as conflict:
            payments.create(con, uid, "echo", "3m", 2, (2,), checkout_id=checkout)
        assert conflict.value.code == "checkout_exists"
        return await create(**kw)

    monkeypatch.setattr(provider, "create", delayed)
    assert order(client, checkout_id=checkout).status_code == 201
    retry = order(client, checkout_id=checkout)
    assert retry.status_code == 409 and retry.json()["error"]["code"] == "checkout_exists"
    assert "url" not in retry.json()
    assert len(provider.created) == con.execute("SELECT COUNT(*) FROM payments").fetchone()[0] == 1
    oid = provider.created[0]["order_id"]
    assert payments.get(con, oid).status == "pending"
    assert subs.effective(con, uid) is None
    for status in ("CANCELED", "CONFIRMED", "CONFIRMED"):
        provider.states["tx-1"]["status"] = status
        hook = {"id": "tx-1", "status": status, "payload": oid}
        assert client.post("/api/pay/platega/callback", json=hook, headers=HOOK).status_code == 200
    assert payments.get(con, oid).status == "paid"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id=?", (uid,)).fetchone()[0] == 1
    assert order(client, checkout_id=checkout).status_code == 409
    assert len(provider.created) == 1


@pytest.mark.parametrize("key", ["", [], "unknown", False])
def test_bad_checkout_rejected_without_order(client, app, con, key):
    add_user(con, "bob")
    assert order(client, checkout_id=key).status_code == 400
    assert not app.state.platega.created
    assert con.execute("SELECT COUNT(*) FROM payments").fetchone()[0] == 0


def test_order_provider_down_marks_failed(client, app, con):
    add_user(con, "bob")
    app.state.platega.fail = True
    r = order(client)
    assert r.status_code == 502
    assert con.execute("SELECT status FROM payments").fetchone()[0] == "failed"


def test_too_many_open_orders(client, con):
    add_user(con, "bob")
    for _ in range(payments.OPEN_ORDERS_PER_HOUR):
        assert order(client).status_code == 201
    assert order(client).json()["error"]["code"] == "too_many_orders"


def test_order_passes_telegram_id_to_payer(client, app, con):
    bob = add_user(con, "bob")
    con.execute("UPDATE users SET tg_id = 5512345678 WHERE id = ?", (bob,))
    assert order(client).status_code == 201
    assert app.state.platega.created[0]["payer"].tg_id == 5512345678


# ---- вебхук ----

def test_callback_confirms_once_and_pays_referrer(client, app, con):
    ref = add_user(con, "alice")
    bob = add_user(con, "bob", referred_by=ref)
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    hook = {"id": "tx-1", "status": "CONFIRMED", "amount": 765, "currency": "RUB", "payload": oid}
    for _ in range(2):  # повтор вебхука ничего не удваивает
        assert client.post("/api/pay/platega/callback", json=hook, headers=HOOK).json() == {"ok": True}
    deep = subs.effective(con, bob)
    assert deep.plan == "echo" and deep.via == "own"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = ?", (bob,)).fetchone()[0] == 1
    assert payments.balance(con, ref) == 153  # 20 % от 765
    assert app.state.notices == [(oid, "paid")]
    assert client.get(f"/api/pay/orders/{oid}").json()["deep_until"] == deep.ends_at


def test_callback_empty_post_answers_200(client, app, con):
    """Platega при сохранении адреса в кабинете шлёт пустой POST и ждёт 200 (без заголовков и тела)."""
    add_user(con, "bob")
    oid = order(client).json()["order_id"]
    url = "/api/pay/platega/callback"
    for r in (client.post(url), client.post(url, headers=HOOK), client.post(url, content=b"", headers={"Content-Type": "application/json"}),
              client.post(url, content=b"not json"), client.post(url, json=[1, 2]), client.post(url, json={})):
        assert r.status_code == 200 and r.json() == {"ok": True}
    assert payments.get(con, oid).status == "pending" and app.state.notices == []


def test_callback_empty_post_answers_200_with_payments_off(con, tmp_path):
    """Адрес в кабинете могут сохранить до включения оплаты (нет ключей): всё равно 200."""
    client = TestClient(create_app(con, Settings(data_dir=tmp_path)))
    assert client.post("/api/pay/platega/callback").status_code == 200


def test_callback_unknown_id_answers_200_and_does_nothing(client, app, con):
    add_user(con, "bob")
    oid = order(client).json()["order_id"]
    r = client.post("/api/pay/platega/callback", json={"id": "tx-other", "status": "CONFIRMED", "payload": "p_nope"})
    assert r.status_code == 200
    # чужой id при нашем payload — тоже не наш платёж
    r = client.post("/api/pay/platega/callback", json={"id": "tx-other", "status": "CONFIRMED", "payload": oid})
    assert r.status_code == 200 and payments.get(con, oid).status == "pending" and app.state.notices == []


def test_callback_headers_are_not_required_nor_trusted(client, app, con):
    """Без заголовков и с неверными — тот же путь: статус из тела не берём, спрашиваем Platega."""
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    hook = {"id": "tx-1", "status": "CONFIRMED", "amount": 765, "currency": "RUB", "payload": oid}
    # Platega говорит «ещё не оплачено» — тело не помогает, ни с заголовками, ни без
    for headers in (None, {"X-MerchantId": MERCHANT, "X-Secret": "nope"}):
        assert client.post("/api/pay/platega/callback", json=hook, headers=headers).status_code == 503
    assert subs.effective(con, bob) is None and payments.get(con, oid).status == "pending"
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    assert client.post("/api/pay/platega/callback", json=hook).json() == {"ok": True}   # заголовков нет — всё равно сверка
    assert subs.effective(con, bob) is not None and app.state.notices == [(oid, "paid")]


def test_callback_amount_comes_from_platega_not_from_body(client, app, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"].update(status="CONFIRMED", paymentDetails={"amount": 10, "currency": "RUB"})
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "amount": 765, "currency": "RUB",
                                                    "payload": oid})
    assert subs.effective(con, bob) is None and payments.get(con, oid).status == "mismatch"


def test_callback_confirmed_but_not_confirmed_at_platega(client, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    r = client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "amount": 765, "payload": oid},
                    headers=HOOK)
    assert r.status_code == 503   # Platega повторит; не повторит — подберёт фоновая сверка
    assert subs.effective(con, bob) is None and payments.get(con, oid).status == "pending"


def test_callback_wrong_amount_gives_nothing(client, app, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"].update(status="CONFIRMED", paymentDetails={"amount": 10, "currency": "RUB"})
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "payload": oid}, headers=HOOK)
    assert subs.effective(con, bob) is None and app.state.notices == [(oid, "mismatch")]


def test_callback_retry_when_platega_unreachable(client, app, con):
    add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.fail = True
    r = client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "payload": oid}, headers=HOOK)
    assert r.status_code == 503


def test_chargeback_cuts_subscription_and_referral(client, app, con):
    ref = add_user(con, "alice")
    bob = add_user(con, "bob", referred_by=ref)
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "payload": oid}, headers=HOOK)
    app.state.platega.states["tx-1"]["status"] = "CHARGEBACKED"
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CHARGEBACKED", "amount": 765}, headers=HOOK)
    assert subs.effective(con, bob, now_ms() + 1) is None
    assert payments.balance(con, ref) == 0
    assert payments.get(con, oid).status == "chargeback"


def test_canceled_then_late_confirmed_still_pays(client, app, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"]["status"] = "CANCELED"
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CANCELED", "payload": oid}, headers=HOOK)
    assert payments.get(con, oid).status == "canceled"
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "payload": oid}, headers=HOOK)
    assert subs.effective(con, bob) is not None


def _paid_order(client, app, con, **kw):
    bob = add_user(con, "bob", **kw)
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED", "payload": oid})
    assert payments.get(con, oid).status == "paid"
    return bob, oid


def hook(client, app, status, platega_status=None, signed=True, **extra):
    """Вебхук Platega; `platega_status` — что она же ответит на GET /transaction/{id}; `signed` — с заголовками кассы."""
    tx = app.state.platega.states["tx-1"]
    tx["status"] = platega_status or status
    if "refundStatus" in extra:
        tx["refundStatus"] = extra["refundStatus"]
    return client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": status, "amount": 765, "currency": "RUB",
                                                           **extra}, headers=HOOK if signed else None)


def test_callback_confirmed_twice_grants_once(client, app, con):
    bob, oid = _paid_order(client, app, con)
    for _ in range(3):   # до трёх повторов от Platega
        assert hook(client, app, "CONFIRMED", payload=oid).status_code == 200
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = ?", (bob,)).fetchone()[0] == 1
    assert app.state.notices == [(oid, "paid")]   # одно «оплачено», повторы молчат


def test_callback_canceled_then_expired_pending_is_not_paid(client, app, con):
    """CANCELED (отказ или просрочка) — заказ canceled, подписки нет; повтор ничего не меняет."""
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    for _ in range(2):
        assert hook(client, app, "CANCELED", payload=oid).status_code == 200
    assert payments.get(con, oid).status == "canceled" and subs.effective(con, bob) is None


def test_callback_confirmed_but_platega_says_canceled(client, app, con):
    """Колбэк «оплачено», а касса отвечает CANCELED или PENDING: заказ не трогаем, 503 — касса повторит."""
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    for real in ("CANCELED", "PENDING"):
        assert hook(client, app, "CONFIRMED", real, payload=oid).status_code == 503
        assert payments.get(con, oid).status == "pending" and subs.effective(con, bob) is None
    assert app.state.notices == []


def test_callback_forged_chargeback_does_not_cut_subscription(client, app, con):
    """Тело говорит CHARGEBACKED, а у Platega платёж подтверждён — подписку не трогаем (пусть повторит)."""
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "CHARGEBACKED", "CONFIRMED").status_code == 503
    assert payments.get(con, oid).status == "paid" and subs.effective(con, bob, now_ms() + 1) is not None


def test_callback_disputed_then_released_then_chargeback(client, app, con):
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "DISPUTED", "CONFIRMED").status_code == 200
    assert payments.get(con, oid).status == "disputed"
    assert subs.effective(con, bob, now_ms() + 1) is not None          # пока проверка идёт, срок не обрываем
    assert hook(client, app, "DISPUTED", "CONFIRMED").status_code == 200  # повторный DISPUTED
    assert hook(client, app, "CONFIRMED").status_code == 200              # проверка снята
    assert payments.get(con, oid).status == "paid"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = ?", (bob,)).fetchone()[0] == 1
    hook(client, app, "DISPUTED", "CONFIRMED")
    assert hook(client, app, "CHARGEBACKED").status_code == 200           # проверка закончилась возвратом
    assert payments.get(con, oid).status == "chargeback" and subs.effective(con, bob, now_ms() + 1) is None
    assert hook(client, app, "CHARGEBACKED").status_code == 200           # повтор
    assert payments.get(con, oid).status == "chargeback"
    assert [o for _, o in app.state.notices] == ["paid", "disputed", "disputed", "chargeback"]   # повторы молчат


def test_callback_partial_refund_by_refund_id_once(client, app, con):
    ref = add_user(con, "alice")
    bob, oid = _paid_order(client, app, con, referred_by=ref)
    assert payments.balance(con, ref) == 153
    for _ in range(2):   # тот же refundId дважды (повтор вебхука)
        r = hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundStatus="Succeeded", refundId="r-1", refundAmount=100)
        assert r.status_code == 200
    assert payments.get(con, oid).status == "refunded" and subs.effective(con, bob, now_ms() + 1) is None
    assert payments.balance(con, ref) == 0   # начисление списано один раз
    r = hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundStatus="Succeeded", refundId="r-2", refundAmount=50)
    assert r.status_code == 200 and payments.balance(con, ref) == 0


def test_callback_declined_refund_changes_nothing(client, app, con):
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundStatus="Declined", refundId="r-9").status_code == 200
    assert hook(client, app, "CONFIRMED", refundStatus="Declined", refundId="r-9").status_code == 200
    assert payments.get(con, oid).status == "paid" and subs.effective(con, bob, now_ms() + 1) is not None


def test_callback_partial_refund_not_seen_by_platega_is_not_applied(client, app, con):
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", refundId="r-1").status_code == 503
    assert payments.get(con, oid).status == "paid"


def test_reconcile_does_not_release_dispute_but_callback_does(client, app, con):
    """«Сверить сейчас» и фоновая сверка спор не снимают (у спорного платежа `GET` тоже CONFIRMED): только колбэк."""
    import asyncio

    from sonar.api.pay import check_order
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "DISPUTED", "CONFIRMED").status_code == 200
    assert payments.get(con, oid).status == "disputed"
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    assert payments.get(con, oid).status == "disputed"
    assert payments.apply(con, oid, "CONFIRMED", 765, "RUB") == "noop"          # без колбэка спор не снимается
    assert app.state.notices == [(oid, "paid"), (oid, "disputed")]
    assert hook(client, app, "CONFIRMED").status_code == 200                   # колбэк CONFIRMED снимает спор
    assert payments.get(con, oid).status == "paid"
    assert [o for _, o in app.state.notices] == ["paid", "disputed"]            # «снят» владельцу в бота не шлём
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = ?", (bob,)).fetchone()[0] == 1


def test_reconcile_chargeback_of_disputed_order_still_applies(client, app, con):
    import asyncio

    from sonar.api.pay import check_order
    bob, oid = _paid_order(client, app, con)
    hook(client, app, "DISPUTED", "CONFIRMED")
    app.state.platega.states["tx-1"]["status"] = "CHARGEBACKED"
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "chargeback"
    assert subs.effective(con, bob, now_ms() + 1) is None


def test_unsigned_dispute_and_partial_refund_are_ignored(client, app, con):
    """Спора и частичного возврата в `GET` нет: без заголовков кассы такой колбэк — 200 без изменений."""
    bob, oid = _paid_order(client, app, con)
    assert hook(client, app, "DISPUTED", "CONFIRMED", signed=False).status_code == 200
    assert payments.get(con, oid).status == "paid"
    r = hook(client, app, "PARTIALLY_REFUNDED", "CONFIRMED", signed=False, refundStatus="Succeeded", refundId="r-1")
    assert r.status_code == 200 and payments.get(con, oid).status == "paid"
    assert subs.effective(con, bob, now_ms() + 1) is not None and app.state.notices == [(oid, "paid")]
    wrong = {"X-MerchantId": MERCHANT, "X-Secret": "nope"}
    r = client.post("/api/pay/platega/callback", headers=wrong,
                    json={"id": "tx-1", "status": "DISPUTED", "amount": 765, "currency": "RUB"})
    assert r.status_code == 200 and payments.get(con, oid).status == "paid"
    assert hook(client, app, "DISPUTED", "CONFIRMED").status_code == 200       # с заголовками — принимается
    assert payments.get(con, oid).status == "disputed"


def test_check_order_marks_last_check_even_for_unknown_payment(client, app, con):
    import asyncio

    from sonar.api.pay import LAST_CHECK_KEY, check_order
    from sonar.db import kv_get
    add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states.clear()           # касса ответила, но такого платежа не знает
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    assert kv_get(con, LAST_CHECK_KEY) is not None


def test_config_any_flag_is_always_false(client, app, con):
    from sonar.admin import prefs
    from sonar.db import kv_set
    app.state.settings.payments_enabled = True
    assert client.get("/api/config").json()["payments"] == {
        "enabled": True, "methods": [{"id": 2, "key": "sbp"}, {"id": 11, "key": "card"}], "any": False}
    kv_set(con, "setting:pay_method_2", "0")
    cfg = client.get("/api/config").json()["payments"]
    assert cfg["methods"] == [{"id": 11, "key": "card"}] and cfg["any"] is False
    assert prefs.pay_available(app.state)
    kv_set(con, "setting:pay_method_11", "0")
    assert client.get("/api/config").json()["payments"] == {"enabled": False, "methods": [], "any": False}
    assert not prefs.pay_available(app.state)                                   # как /config: способов не осталось


def test_order_status_polls_platega_when_webhook_lost(client, app, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    con.execute("UPDATE payments SET checked_at = 0")
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    assert client.get(f"/api/pay/orders/{oid}").json()["status"] == "paid"
    assert subs.effective(con, bob) is not None


def test_no_referral_from_banned_referrer(con):
    ref = add_user(con, "alice")
    bob = add_user(con, "bob", referred_by=ref)
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (ref,))
    o = payments.create(con, bob, "ping", "1m", 2, (2,))
    payments.attach(con, o.id, "tx")
    assert payments.apply(con, o.id, "CONFIRMED", 150, "RUB") == "paid"
    assert payments.balance(con, ref) == 0


# ---- места и баланс ----

def befriend(con, x, y):
    a, b = (x, y) if x < y else (y, x)
    con.execute("INSERT INTO friends (a, b, since) VALUES (?,?,1)", (a, b))


def test_seats_follow_plan_and_owner(client, con):
    owner = add_user(con, "olga", token="t-olga")
    a, b = add_user(con, "ann"), add_user(con, "ben")
    befriend(con, owner, a)
    befriend(con, owner, b)
    auth = {"Authorization": "Bearer t-olga"}
    assert client.post("/api/me/subscription/seats", json={"username": "ann"}, headers=auth).json()["error"]["code"] \
        == "no_subscription"
    subs.grant(con, owner, "echo", 30)
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers=auth).json()
    assert r["seats"]["total"] == 1 and r["seats"]["members"][0]["username"] == "ann"
    assert client.post("/api/me/subscription/seats", json={"username": "ben"}, headers=auth).json()["error"]["code"] \
        == "no_free_seats"
    deep = subs.effective(con, a)
    assert deep.via == "seat" and deep.owner_id == owner
    assert subs.deep_ids(con, [owner, a, b]) == {owner, a}
    me = client.get("/api/me", headers=auth).json()["subscription"]
    assert me["deep"] and me["plan"] == "echo" and me["via"] == "own" and me["limits"] is False  # Settings без ключей
    client.delete("/api/me/subscription/seats/ann", headers=auth)
    assert subs.effective(con, a) is None


def hook_calls(app):
    """Ставит `on_sub_granted`, что запоминает вызовы; вернёт список вызовов."""
    calls = []

    async def on_sub_granted(user_id, kind, by=None, *, subscription_id=None):
        calls.append((user_id, kind, by, subscription_id))
    app.state.on_sub_granted = on_sub_granted
    return calls


def test_add_seat_notifies_member(app, client, con):
    owner = add_user(con, "olga", token="t-olga")
    ann = add_user(con, "ann")
    befriend(con, owner, ann)
    subs.grant(con, owner, "echo", 30)
    calls = hook_calls(app)
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers={"Authorization": "Bearer t-olga"})
    assert r.status_code == 200 and calls == [(ann, "seat", "olga", None)]


def test_add_seat_refused_does_not_notify(app, client, con):
    add_user(con, "olga", token="t-olga")
    add_user(con, "ann")
    calls = hook_calls(app)
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers={"Authorization": "Bearer t-olga"})
    assert r.status_code != 200 and calls == []


def test_add_seat_survives_failed_hook(app, client, con):
    owner = add_user(con, "olga", token="t-olga")
    ann = add_user(con, "ann")
    befriend(con, owner, ann)
    subs.grant(con, owner, "echo", 30)

    async def boom(user_id, kind, by=None):
        raise RuntimeError("бот лёг")
    app.state.on_sub_granted = boom
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers={"Authorization": "Bearer t-olga"})
    assert r.status_code == 200 and r.json()["seats"]["members"][0]["username"] == "ann"


def test_seat_member_can_leave(client, con):
    owner = add_user(con, "olga")
    a = add_user(con, "ann", token="t-ann")
    befriend(con, owner, a)
    subs.grant(con, owner, "pod", 30)
    subs.add_seat(con, owner, a)
    r = client.delete("/api/me/subscription/seats/ann", headers={"Authorization": "Bearer t-ann"})
    assert r.status_code == 200 and r.json()["deep"] is False


def test_seat_only_for_friends(client, con):
    owner = add_user(con, "olga", token="t-olga")
    add_user(con, "ann")
    subs.grant(con, owner, "echo", 30)
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers={"Authorization": "Bearer t-olga"})
    assert r.status_code == 403 and r.json()["error"]["code"] == "not_friends"
    assert subs.seat_members(con, owner) == []


def test_seat_candidates(client, con):
    owner = add_user(con, "olga", token="t-olga")
    ann, ben, cat, dan, eve, zed = (add_user(con, n) for n in ("ann", "ben", "cat", "dan", "eve", "zed"))
    for u in (ann, ben, cat, dan, eve):
        befriend(con, owner, u)                    # zed — не друг
    other = add_user(con, "otto")
    subs.grant(con, ben, "ping", 30)               # у ben своя подписка
    subs.grant(con, other, "echo", 30)
    befriend(con, other, dan)
    subs.add_seat(con, other, dan)                 # у dan место у другого
    con.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES (?,?,1)", (owner, eve))
    auth = {"Authorization": "Bearer t-olga"}

    assert client.get("/api/me/subscription", headers=auth).json()["seats"] is None   # своей подписки нет
    subs.grant(con, owner, "echo", 30)
    seats = client.get("/api/me/subscription", headers=auth).json()["seats"]
    assert [c["username"] for c in seats["candidates"]] == ["ann", "cat"]
    assert set(seats["candidates"][0]) == {"username", "display_name", "avatar_url"}

    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers=auth).json()
    assert [m["username"] for m in r["seats"]["members"]] == ["ann"]
    assert r["seats"]["candidates"] == []          # свободных мест не осталось

    subs.grant(con, owner, "pod", 30)              # тариф больше: место появилось снова, ann уже не кандидат
    seats = client.get("/api/me/subscription", headers=auth).json()["seats"]
    assert [c["username"] for c in seats["candidates"]] == ["cat"]
    assert [m["username"] for m in seats["members"]] == ["ann"]


def test_seat_of_ended_subscription_does_not_block_new_owner(client, con):
    former = add_user(con, "otto")
    owner = add_user(con, "olga", token="t-olga")
    ann = add_user(con, "ann")
    befriend(con, former, ann)
    befriend(con, owner, ann)
    subs.grant(con, former, "fleet", 30)
    subs.add_seat(con, former, ann)
    subs.grant(con, owner, "echo", 90)
    auth = {"Authorization": "Bearer t-olga"}

    # подписка прежнего владельца идёт — место занято
    assert client.get("/api/me/subscription", headers=auth).json()["seats"]["candidates"] == []
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers=auth)
    assert r.status_code == 409 and r.json()["error"]["code"] == "seat_taken"

    con.execute("UPDATE subscriptions SET started_at = 1, ends_at = 2 WHERE user_id = ?", (former,))
    seats = client.get("/api/me/subscription", headers=auth).json()["seats"]
    assert [c["username"] for c in seats["candidates"]] == ["ann"]
    r = client.post("/api/me/subscription/seats", json={"username": "ann"}, headers=auth)
    assert r.status_code == 200
    assert [(m["username"], m["active"]) for m in r.json()["seats"]["members"]] == [("ann", True)]
    assert subs.effective(con, ann).owner_id == owner

    # прежний владелец продлил — место осталось у нового
    subs.grant(con, former, "fleet", 30)
    assert subs.seat_members(con, former) == [] and subs.effective(con, ann).owner_id == owner


def test_own_inactive_seat_is_not_a_candidate(client, con):
    owner = add_user(con, "olga", token="t-olga")
    ann, ben = add_user(con, "ann"), add_user(con, "ben")
    for u in (ann, ben):
        befriend(con, owner, u)
    subs.grant(con, owner, "pod", 30)
    subs.add_seat(con, owner, ann)
    subs.add_seat(con, owner, ben)
    con.execute("UPDATE subscriptions SET plan = 'echo' WHERE user_id = ?", (owner,))
    subs.remove_seat(con, owner, ann)
    con.execute("UPDATE subscriptions SET plan = 'pod' WHERE user_id = ?", (owner,))
    seats = client.get("/api/me/subscription", headers={"Authorization": "Bearer t-olga"}).json()["seats"]
    assert [c["username"] for c in seats["candidates"]] == ["ann"]


def test_balance_payment_notifies_and_survives_failed_hook(app, client, con):
    ann = add_user(con, "ann", token="t-ann")
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 400, 'referral', 1)", (ann,))
    auth = {"Authorization": "Bearer t-ann"}
    calls = hook_calls(app)
    assert client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"}, headers=auth).status_code == 200
    sub_id = con.execute("SELECT id FROM subscriptions WHERE user_id = ? AND source = 'balance'", (ann,)).fetchone()[0]
    assert calls == [(ann, "balance", None, sub_id)]

    async def boom(user_id, kind, by=None, *, subscription_id=None):
        raise RuntimeError("бот лёг")
    app.state.on_sub_granted = boom
    r = client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"}, headers=auth)
    assert r.status_code == 200 and r.json()["deep"]


def test_balance_payment_refused_does_not_notify(app, client, con):
    add_user(con, "ann", token="t-ann")
    calls = hook_calls(app)
    r = client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"},
                    headers={"Authorization": "Bearer t-ann"})
    assert r.status_code == 402 and calls == []


def test_pay_from_balance(client, con):
    ann = add_user(con, "ann", token="t-ann")
    auth = {"Authorization": "Bearer t-ann"}
    r = client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"}, headers=auth)
    assert r.status_code == 402
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 200, 'referral', 1)", (ann,))
    r = client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"}, headers=auth).json()
    assert r["deep"] and r["balance"] == 50
    assert payments.reset_balance(con, ann) == 50 and payments.balance(con, ann) == 0


# ---- группа подписчиков в Telegram ----

class FakeBot:
    def __init__(self):
        self.calls = []

    async def create_chat_invite_link(self, chat, **kw):
        self.calls.append(("invite", chat, kw.get("creates_join_request")))
        return type("Link", (), {"invite_link": "https://t.me/+abc"})()

    async def ban_chat_member(self, chat, tg_id):
        self.calls.append(("ban", tg_id))

    async def unban_chat_member(self, chat, tg_id, only_if_banned=False):
        self.calls.append(("unban", tg_id, only_if_banned))

    async def approve_chat_join_request(self, chat, tg_id):
        self.calls.append(("approve", tg_id))

    async def decline_chat_join_request(self, chat, tg_id):
        self.calls.append(("decline", tg_id))


def test_background_notices_for_seat_and_balance_reach_the_member_once(app, client, con, acc):
    from functools import partial
    from types import SimpleNamespace
    from unittest.mock import AsyncMock

    from sonar.bot.deep import sub_notice

    owner = add_user(con, "alex", token="t-alex")
    member = add_user(con, "anna", token="t-anna")
    con.execute("UPDATE users SET tg_id = 77 WHERE id = ?", (member,))
    befriend(con, owner, member)
    subs.grant(con, owner, "echo", 30)
    ctx = SimpleNamespace(accounts=acc, settings=Settings(deep_chat_id=-100), bot=FakeBot(), shower=AsyncMock())
    app.state.on_sub_granted = partial(sub_notice, ctx)
    url = "/api/me/subscription/seats"
    auth = {"Authorization": "Bearer t-alex"}
    for status in (200, 409):
        assert client.post(url, headers=auth, json={"username": "anna"}).status_code == status
    for status in (200, 404):
        assert client.delete(url + "/anna", headers=auth).status_code == status
    assert subs.effective(con, member) is None
    sent, = ctx.shower.send.await_args_list
    chat, screen = sent.args
    assert chat == 77 and "@alex" in screen.html

    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 400, 'referral', 1)", (member,))
    response = client.post("/api/me/subscription/balance", headers={"Authorization": "Bearer t-anna"},
                           json={"plan": "ping", "period": "1m"})
    assert response.status_code == 200
    _, receipt = ctx.shower.send.await_args_list
    chat, screen = receipt.args
    assert chat == 77 and "Срок: 1 мес." in screen.html and "Ping" in screen.html


def test_deep_chat_invite_and_kick(con, acc):
    import asyncio
    from types import SimpleNamespace

    from sonar.bot import deep as bot_deep
    uid = add_user(con, "ann")
    con.execute("UPDATE users SET tg_id = 77 WHERE id = ?", (uid,))
    bot = FakeBot()
    ctx = SimpleNamespace(bot=bot, accounts=acc, settings=Settings(deep_chat_id=-100))
    user = acc.by_id(uid)
    assert asyncio.run(bot_deep.invite(ctx, user)) is None          # без Deep ссылки нет
    sub = subs.grant(con, uid, "ping", 30)
    assert asyncio.run(bot_deep.invite(ctx, user)) == "https://t.me/+abc"
    assert ("invite", -100, True) in bot.calls                      # ссылка с заявкой: пускает бот, а не кто угодно
    assert asyncio.run(bot_deep.kick_expired(ctx)) == 0             # Deep идёт — остаётся
    con.execute("UPDATE subscriptions SET ends_at = 1 WHERE id = ?", (sub,))
    assert asyncio.run(bot_deep.kick_expired(ctx)) == 1
    assert ("ban", 77) in bot.calls and ("unban", 77, True) in bot.calls
    assert con.execute("SELECT COUNT(*) FROM deep_chat").fetchone()[0] == 0


def _join(bot_deep, ctx, chat, tg_id):
    import asyncio
    from types import SimpleNamespace
    req = SimpleNamespace(chat=SimpleNamespace(id=chat), from_user=SimpleNamespace(id=tg_id))
    asyncio.run(bot_deep.join_request(ctx, req))


def test_deep_chat_join_request_only_for_own_people(con, acc):
    from types import SimpleNamespace

    from sonar.bot import deep as bot_deep
    uid = add_user(con, "ann")
    con.execute("UPDATE users SET tg_id = 77 WHERE id = ?", (uid,))
    bot = FakeBot()
    ctx = SimpleNamespace(bot=bot, accounts=acc, settings=Settings(deep_chat_id=-100))
    subs.grant(con, uid, "ping", 30)
    import asyncio
    asyncio.run(bot_deep.invite(ctx, acc.by_id(uid)))
    _join(bot_deep, ctx, -100, 77)
    _join(bot_deep, ctx, -100, 99)              # ссылку переслали чужому
    _join(bot_deep, ctx, -555, 77)              # заявка в другой чат — не наше дело
    assert ("approve", 77) in bot.calls and ("decline", 99) in bot.calls
    assert sum(c[0] in ("approve", "decline") for c in bot.calls) == 2
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (uid,))
    _join(bot_deep, ctx, -100, 77)
    assert bot.calls[-1] == ("decline", 77)


# ---- клиент Platega и настройки ----

def test_platega_authentic_needs_both_headers():
    from sonar.platega import Platega
    p = Platega(MERCHANT, SECRET, "https://api.example/")
    assert p.base_url == "https://api.example"
    assert p.authentic({"x-merchantid": MERCHANT, "x-secret": SECRET})
    assert not p.authentic({"x-merchantid": MERCHANT, "x-secret": "s-2"})
    assert not p.authentic({"x-secret": SECRET})


def test_platega_create_sends_our_mail_and_method():
    import asyncio

    from sonar.platega import Payer, Platega
    p = Platega(MERCHANT, SECRET, "https://api.example")
    sent = []

    async def fake_call(method, path, body, missing_ok=False):
        sent.append((method, path, body))
        return {"transactionId": "tx-9", "redirect": "https://pay.example/tx-9"}
    p._call = fake_call
    payer = Payer("u_bob", 42, "bob", "1.2.3.4")
    kw = dict(order_id="o-1", amount=150, description="d", return_url="r", failed_url="f", payer=payer)
    assert asyncio.run(p.create(method=2, **kw)) == Created("tx-9", "https://pay.example/tx-9")
    assert asyncio.run(p.create(method=None, **kw)).transaction_id == "tx-9"
    (_, path1, body1), (_, path2, body2) = sent[:2]
    assert path1 == "/transaction/process" and body1["paymentMethod"] == 2
    assert path2 == "/v2/transaction/process" and "paymentMethod" not in body2
    assert body1["metadata"]["user_email"] == "42@mail.ru" and body1["payload"] == "o-1"
    tg = Payer("u_bob", 42, "bob", "1.2.3.4", 5512345678)   # с Telegram — числовой ID и telegram.org, всегда один и тот же
    asyncio.run(p.create(method=2, **{**kw, "payer": tg}))
    asyncio.run(p.create(method=None, **{**kw, "payer": tg, "order_id": "o-2"}))
    assert sent[2][2]["metadata"]["user_email"] == sent[3][2]["metadata"]["user_email"] == "5512345678@telegram.org"

    async def bad_call(method, path, body, missing_ok=False):
        return {"transactionId": "tx-9", "redirect": "http://insecure"}
    p._call = bad_call
    with pytest.raises(PlategaError):
        asyncio.run(p.create(method=2, **kw))


def test_payments_need_flag_and_both_keys(monkeypatch):
    from sonar.config import _payments
    for k in ("PAYMENTS_ENABLED", "PLATEGA_MERCHANT_ID", "PLATEGA_SECRET", "PLATEGA_METHODS", "PLATEGA_BASE_URL"):
        monkeypatch.delenv(k, raising=False)
    s = Settings()
    monkeypatch.setenv("PLATEGA_MERCHANT_ID", "m")
    monkeypatch.setenv("PLATEGA_SECRET", "s")
    _payments(s)
    assert s.payments_enabled is False                     # ключи есть, флага нет
    monkeypatch.setenv("PAYMENTS_ENABLED", "1")
    monkeypatch.setenv("PLATEGA_METHODS", "2, 11")
    _payments(s)
    assert s.payments_enabled and s.platega_methods == (2, 11)
    monkeypatch.setenv("PLATEGA_SECRET", "")
    _payments(s)
    assert s.payments_enabled is False                     # флаг есть, ключа нет
    monkeypatch.setenv("PLATEGA_METHODS", "2,card")
    _payments(s)
    assert s.platega_methods == (2, 11)                    # мусор в списке — оставляем прежний


def test_me_limits_only_with_payments(con, tmp_path):
    add_user(con, "ann", token="t-ann")
    auth = {"Authorization": "Bearer t-ann"}
    off = TestClient(create_app(con, Settings(data_dir=tmp_path)))
    assert off.get("/api/me", headers=auth).json()["subscription"]["limits"] is False
    on = TestClient(create_app(con, Settings(data_dir=tmp_path, payments_enabled=True,
                                             platega_merchant_id="m", platega_secret="s")))
    assert on.get("/api/me", headers=auth).json()["subscription"]["limits"] is True


def test_orders_limited_per_ip(client, con):
    from sonar.api.deps import ORDERS_PER_IP
    for i in range(ORDERS_PER_IP):
        add_user(con, f"u{i}")
        assert order(client, username=f"u{i}").status_code == 201
    add_user(con, "late")
    r = order(client, username="late")
    assert r.status_code == 429 and r.json()["error"]["code"] == "too_many_orders"
    assert r.headers["Retry-After"] == "3600"


# ---- сроки подписки ----

DAY = subs.DAY_MS


def test_bigger_plan_starts_now_and_shifts_paid_days(con):
    ann = add_user(con, "ann")
    t0 = 1_000 * DAY
    subs.grant(con, ann, "ping", 30, now=t0)
    subs.grant(con, ann, "ping", 30, now=t0)                # продлила заранее — в очереди
    now = t0 + 10 * DAY
    subs.grant(con, ann, "echo", 30, now=now)
    act = subs.active(con, ann, now)
    assert act.plan == "echo" and act.ends_at == now + 30 * DAY + 50 * DAY   # 20 + 30 дней Ping — за Echo
    assert subs.active(con, ann, now + 31 * DAY).plan == "ping"
    lived = con.execute("SELECT started_at, ends_at FROM subscriptions WHERE source = 'upgrade'").fetchone()
    assert (lived["started_at"], lived["ends_at"]) == (t0, now)


def test_smaller_plan_waits_in_queue(con):
    ann = add_user(con, "ann")
    t0 = 1_000 * DAY
    subs.grant(con, ann, "echo", 30, now=t0)
    subs.grant(con, ann, "ping", 30, now=t0 + DAY)
    assert subs.active(con, ann, t0 + DAY).plan == "echo"
    assert subs.active(con, ann, t0 + 31 * DAY).plan == "ping"


def test_refund_pulls_queued_period_back(con):
    ann = add_user(con, "ann")
    t0 = 1_000 * DAY
    first = subs.grant(con, ann, "ping", 30, now=t0)
    second = subs.grant(con, ann, "ping", 30, now=t0)
    now = t0 + 10 * DAY
    payments._cut(con, first, now)
    act = subs.active(con, ann, now)
    assert act is not None and act.plan == "ping"            # очередь подтянулась без дыры
    row = con.execute("SELECT started_at, ends_at FROM subscriptions WHERE id = ?", (second,)).fetchone()
    assert (row["started_at"], row["ends_at"]) == (now, now + 30 * DAY)


# ---- заказ без адресата и сверка ----

def test_mismatch_is_final(client, app, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    assert payments.apply(con, oid, "CONFIRMED", 10, "RUB") == "mismatch"
    assert payments.apply(con, oid, "CONFIRMED", 765, "RUB") == "noop"   # повтор с верной суммой — разбирает владелец
    assert payments.get(con, oid).status == "mismatch" and subs.effective(con, bob) is None
    assert client.get(f"/api/pay/orders/{oid}").json()["status"] == "mismatch"


def test_paid_after_account_deleted_is_mismatch(client, con):
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    con.execute("DELETE FROM users WHERE id = ?", (bob,))
    assert payments.get(con, oid).user_id is None             # заказ остаётся владельцу для разбора
    assert payments.apply(con, oid, "CONFIRMED", 765, "RUB") == "mismatch"
    assert client.get(f"/api/pay/orders/{oid}").json()["username"] is None


def test_stale_pending_and_reconcile(client, app, con):
    import asyncio

    from sonar.api.pay import check_order
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    now = now_ms()
    assert payments.stale_pending(con, now) == []              # только что создан
    later = now + payments.STALE_MS + 1
    assert [o.id for o in payments.stale_pending(con, later)] == [oid]
    assert payments.stale_pending(con, now + payments.STALE_HORIZON_MS + 1) == []   # Platega сама отменила
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "paid"
    assert subs.effective(con, bob) is not None and app.state.notices == [(oid, "paid")]
    assert payments.stale_pending(con, later) == []


def test_check_order_ignores_foreign_payload(client, app, con):
    import asyncio

    from sonar.api.pay import check_order
    bob = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    app.state.platega.states["tx-1"].update(status="CONFIRMED", payload="someone-else")
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    app.state.platega.fail = True
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    assert subs.effective(con, bob) is None


def test_order_over_provider_limit_is_refused(monkeypatch):
    """Предел одной транзакции Platega — 10 000 ₽: дороже заказ не создаётся, самый дорогой тариф в пределе."""
    import sqlite3
    from sonar import payments
    assert max(payments.price(p, per) for p in payments.subs.PLANS for per in payments.PERIODS) <= payments.MAX_ORDER_RUB
    monkeypatch.setattr(payments, "MAX_ORDER_RUB", 100)
    with pytest.raises(payments.PayError) as err:
        payments.create(sqlite3.connect(":memory:"), "u1", "fleet", "12m", 2, ())
    assert err.value.code == "too_expensive"


@pytest.mark.parametrize("event", ["FAILED", "EXPIRED", "REFUNDED", "CHARGEBACKED", "PARTIALLY_REFUNDED",
                                   "DISPUTED", "CONFIRMED"])
def test_no_fee_reversal_before_first_payment_blocks_replay(client, app, con, event):
    uid = add_user(con, "bob")
    oid = order(client).json()["order_id"]
    assert payments.quote_for(con, oid) is None
    receipt = app.state.platega.states["tx-1"]
    if event == "CONFIRMED":
        receipt["refundStatus"] = "succeeded"
    for _ in range(2):
        assert hook(client, app, event, payload=oid).is_success
    receipt.pop("refundStatus", None)
    assert hook(client, app, "CONFIRMED", payload=oid).is_success
    assert payments.get(con, oid).status == "mismatch"
    assert not subs.effective(con, uid)


def test_no_fee_refund_on_poll_once(client, app, con):
    import asyncio
    from sonar.api.pay import check_order

    ref = add_user(con, "alice")
    uid, oid = _paid_order(client, app, con, referred_by=ref)
    paid = payments.get(con, oid)
    receipt = app.state.platega.states["tx-1"]
    receipt["refundStatus"] = "declined"
    assert asyncio.run(check_order(app.state, paid)) == "noop"
    receipt["refundStatus"] = "succeeded"
    assert asyncio.run(check_order(app.state, paid)) == "refunded"
    assert asyncio.run(check_order(app.state, paid)) == "noop"
    assert not subs.effective(con, uid) and payments.balance(con, ref) == 0
    assert con.execute("SELECT count(*) FROM balance_ledger WHERE payment_id=?", (oid,)).fetchone()[0] == 2


def test_access_follows_the_request_even_on_the_same_device(client, con, monkeypatch):
    """SVC-11. Один device_id, три независимые сессии и управляемое время подписки."""
    owner = add_user(con, "studioowner", token="studio-own")
    member = add_user(con, "studiomember", token="studio-seat")
    dev = add_user(con, "studiodev", token="studio-dev")
    con.execute("UPDATE users SET dev = 1 WHERE id = ?", (dev,))
    befriend(con, owner, member)
    start = 1_800_000_000_000
    now = start
    monkeypatch.setattr(subs, "now_ms", lambda: now)

    def auth(key):
        return {"Authorization": "Bearer studio-" + key}

    def check(key, uid, via=None, developer=False):
        response = client.get("/api/me", headers=auth(key))
        assert response.status_code == 200
        profile = response.json()
        assert profile["id"] == uid
        state = profile["subscription"]
        assert state["limits"] is False
        assert state["dev"] is developer
        assert state["via"] == via and state["deep"] is (via is not None)
        assert ("dev" in profile["build_channels"]) is developer
        assert state["plan"] == ("echo" if via else None)
        assert state["until"] == (start + subs.DAY_MS if via else None)

    assert client.get("/api/me").status_code == 401
    check("own", owner)
    check("dev", dev, developer=True)
    check("seat", member)
    subs.grant(con, owner, "echo", 1)
    subs.add_seat(con, owner, member)
    check("own", owner, "own")
    check("seat", member, "seat")
    path = "/api/me/subscription/seats/studiomember"
    assert client.delete(path, headers=auth("dev")).status_code == 404
    check("seat", member, "seat")
    assert client.delete(path, headers=auth("own")).is_success
    check("seat", member)
    subs.add_seat(con, owner, member)
    now = start + subs.DAY_MS - 1
    check("seat", member, "seat")
    now += 1
    check("seat", member)
    check("own", owner)
    check("dev", dev, developer=True)
    assert client.get("/api/me").status_code == 401


def test_subscription_dates_distinguish_current_upgrade_and_paid_tail(client, con, monkeypatch):
    from sonar import subsign
    from sonar.api import pay
    uid = add_user(con, "dateowner", token="date-owner")
    now = now_ms()
    day = subs.DAY_MS
    subs.grant(con, uid, "ping", 30, now=now - 18 * day)
    subs.grant(con, uid, "echo", 30, now=now)
    monkeypatch.setattr(pay, "now_ms", lambda: now)
    monkeypatch.setattr(subs, "now_ms", lambda: now)
    auth = {"Authorization": "Bearer date-owner"}
    status = client.get("/api/me/subscription", headers=auth).json()
    profile = client.get("/api/me", headers=auth).json()["subscription"]
    expected = {"plan_ends_at": now + 30 * day, "subscription_ends_at": now + 42 * day,
                "next_plan": "ping", "next_plan_starts_at": now + 30 * day}
    for key, value in expected.items():
        assert status[key] == profile[key] == value
    assert status["plan"] == profile["plan"] == "echo"
    assert status["ends_at"] == profile["until"] == now + 42 * day
    assert subsign.verify(subsign.public_key(con), uid, profile)
    # The display-only fields deliberately do not change the legacy signed message.
    old = {k: v for k, v in profile.items() if k not in expected}
    assert subsign.verify(subsign.public_key(con), uid, old)


def test_subscription_schedule_repeated_upgrades_same_tier_and_gaps(con):
    uid = add_user(con, "sched")
    now = now_ms()
    d = subs.DAY_MS
    def grant(plan, days, at=now, source="manual"):
        return subs.grant(con, uid, plan, days, source=source, now=at)
    def schedule(at):
        return subs.schedule_json(con, uid, at, subs.effective(con, uid, at))
    grant("ping", 12, source="trial")
    grant("ping", 18, source="promo")
    assert schedule(now) == {"plan_ends_at": now + 30*d, "subscription_ends_at": now + 30*d,
                             "next_plan": None, "next_plan_starts_at": None}
    grant("echo", 30, now + d)
    grant("pod", 5, now + 2*d)
    result = schedule(now + 2*d)
    assert result == {"plan_ends_at": now + 7*d, "subscription_ends_at": now + 65*d,
                      "next_plan": "echo", "next_plan_starts_at": now + 7*d}
    assert schedule(now + 7*d)["next_plan"] == "ping"
    assert schedule(now + 36*d)["plan_ends_at"] == now + 65*d
    # A refund/cancellation may leave a gap before a previously bought future period.
    con.execute("UPDATE subscriptions SET started_at = started_at + ? WHERE user_id = ? AND plan='ping' AND started_at > ?",
                (2*d, uid, now))
    result = schedule(now + 7*d)
    assert result["plan_ends_at"] == result["subscription_ends_at"] == now + 36*d
    assert result["next_plan"] is None
    assert subs.effective(con, uid, now + 7*d).ends_at == now + 65*d
    assert schedule(now + 65*d) == {"plan_ends_at": None, "subscription_ends_at": None,
                                  "next_plan": None, "next_plan_starts_at": None}
