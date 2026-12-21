"""Оплата Deep и тестового пополнения. Только имитация кассы и временная БД."""
import asyncio
from decimal import Decimal

import pytest

from sonar import payments, subs
from sonar.api import pay
from sonar.platega import _STATUS_JSON
from test_payments import HOOK, add_user, app, client, order

CALLBACK = "/api/pay/platega/callback"


@pytest.mark.parametrize("plan", subs.PLANS)
@pytest.mark.parametrize("period", payments.PERIODS)
@pytest.mark.parametrize("first", ["callback", "poll"])
def test_all_sbp_subscriptions(client, app, con, plan, period, first):
    ref = add_user(con, "sponsor")
    uid = add_user(con, "bob", referred_by=ref)
    reply = order(client, plan=plan, period=period, method=2, amount=1, buyer_fee_kopecks=0)
    assert reply.status_code == 201
    oid = reply.json()["order_id"]
    base = payments.price(plan, period)
    assert app.state.platega.created[0]["amount"] == reply.json()["amount"] == base
    total = Decimal(base) * Decimal("1.01")
    tx = app.state.platega.states["tx-1"]
    tx.update(status="CONFIRMED", paymentMethod="SBPQR")
    tx["paymentDetails"] = _STATUS_JSON('{"currency":"RUB","amount":' + format(total, ".16f") + '}')
    event = {"id": "tx-1", "payload": oid, "status": "CONFIRMED", "amount": str(total),
             "currency": "RUB", "paymentMethod": 2}
    if first == "poll":
        assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == "paid"
    for _ in range(2):
        assert client.post(CALLBACK, json=event, headers=HOOK).status_code == 200
        assert client.get(f"/api/pay/orders/{oid}").json()["status"] == "paid"
        assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == "noop"
    assert subs.active(con, uid).plan == plan
    rows = con.execute("SELECT amount FROM subscriptions WHERE user_id=?", (uid,)).fetchall()
    assert [r[0] for r in rows] == [base]
    assert payments.balance(con, ref) == base * payments.REFERRAL_PERCENT // 100
    assert app.state.notices == [(oid, "paid")]


@pytest.mark.parametrize("topup", [False, True])
@pytest.mark.parametrize("bad", ["nominal", "short", "extra", "fraction", "id", "payload", "method",
                                 "currency", "missing", "conflict", "refund"])
def test_sbp_requires_exact_verified_total(client, app, con, topup, bad):
    uid = add_user(con, "bob")
    if topup:
        oid = payments.create_test_topup(con, uid).id
        payments.attach(con, oid, "tx-1", invoice_kopecks=1000)
        total = Decimal("10.10")
    else:
        oid = order(client, plan="ping", period="1m").json()["order_id"]
        total = Decimal("151.50")
    info = {"amount": total, "currency": "RUB"}
    tx = {"id": "tx-1", "payload": oid, "paymentMethod": "SBPQR", "status": "CONFIRMED",
          "paymentDetails": info, "comission": Decimal("0.8"), "comissionType": 0}
    app.state.platega.states["tx-1"] = tx
    event = {"id": "tx-1", "status": "CONFIRMED", "amount": str(total), "currency": "RUB"}
    if bad == "nominal":
        info["amount"] = payments.get(con, oid).amount
    elif bad in ("short", "extra", "fraction"):
        info["amount"] += Decimal({"short": "-0.01", "extra": "0.01", "fraction": "0.0000000000000001"}[bad])
    elif bad in ("id", "payload"):
        tx[bad] = "other"
    elif bad == "method":
        tx["paymentMethod"] = 13
    elif bad == "currency":
        info["currency"] = "USD"
    elif bad == "missing":
        del info["amount"]
    elif bad == "conflict":
        event["amount"] = str(total + 1)
    elif bad == "refund":
        tx["refundStatus"] = "Succeeded"
    client.post(CALLBACK, headers=HOOK, json=event)
    asyncio.run(pay.check_order(app.state, payments.get(con, oid)))
    assert payments.get(con, oid).status != "paid"
    assert subs.active(con, uid) is None and payments.balance(con, uid) == 0
    assert con.execute("SELECT count(*) FROM balance_ledger WHERE payment_id=?", (oid,)).fetchone()[0] == 0


@pytest.mark.parametrize("first", ["callback", "poll"])
def test_topup_exact_sbp_gross_credits_nominal_once(client, app, con, caplog, first):
    caplog.set_level("INFO", logger="sonar.pay_notify")
    ref = add_user(con, "sponsor")
    uid = add_user(con, "bob", referred_by=ref)
    oid = payments.create_test_topup(con, uid).id
    payments.attach(con, oid, "tx-1", invoice_kopecks=1000)
    tx = _STATUS_JSON('{"id":"tx-1","status":"CONFIRMED","paymentMethod":"SBPQR",'
                      '"paymentDetails":{"currency":"RUB","amount":10.1000000000000000},'
                      '"comission":0.8000000000000000,"comissionType":0}')
    tx["payload"] = oid
    app.state.platega.states["tx-1"] = tx
    event = {"id": "tx-1", "status": "CONFIRMED", "payload": oid, "amount": 10.10,
             "currency": "RUB", "paymentMethod": 2}
    if first == "poll":
        assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == "paid"
    for _ in range(2):
        assert client.post(CALLBACK, headers=HOOK, json=event).status_code == 200
        assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == "noop"
    assert "expected=10.10 RUB actual=10,10 ₽" in caplog.text
    assert payments.balance(con, uid) == 10 and payments.balance(con, ref) == 0
    assert subs.active(con, uid) is None
    assert [r[0] for r in con.execute("SELECT delta FROM balance_ledger WHERE payment_id=?", (oid,))] == [10]


@pytest.mark.parametrize(("total", "status"), [("150", "paid"), ("151.50", "mismatch"), ("150.01", "mismatch")])
def test_other_method_has_no_sbp_fee(client, app, con, total, status):
    add_user(con, "bob")
    app.state.settings.platega_methods = (2, 13)
    oid = order(client, plan="ping", period="1m", method=13).json()["order_id"]
    tx = app.state.platega.states["tx-1"]
    tx.update(status="CONFIRMED", paymentDetails={"amount": total, "currency": "RUB"})
    assert asyncio.run(pay.check_order(app.state, payments.get(con, oid))) == status


def test_fee_frozen_on_creation_and_no_repricing_legacy_orders(tmp_path, monkeypatch):
    from sonar.db import connect

    path = tmp_path / "old.sqlite"
    con = connect(path)
    uid = add_user(con, "old")
    old = payments.create_test_topup(con, uid)
    payments.attach(con, old.id, "legacy")
    con.execute("ALTER TABLE payments DROP COLUMN invoice_kopecks")
    con.execute("ALTER TABLE payments DROP COLUMN buyer_fee_kopecks")
    con.close()
    con = connect(path)
    assert payments.get(con, old.id).expected == 10
    assert payments.apply(con, old.id, "CONFIRMED", "10.10", "RUB", verified_provider=True) == "mismatch"
    fresh = payments.create_test_topup(con, add_user(con, "new"))
    monkeypatch.setattr(payments, "SBP_BUYER_PERCENT", 2)
    assert payments.get(con, fresh.id).expected == Decimal("10.10")
    assert payments.apply(con, old.id, "CONFIRMED", "10", "RUB", verified_provider=True) == "noop"
    assert payments.balance(con, uid) == 0
    con.close()


@pytest.mark.parametrize(("details", "base"), [
    ("10 RUB", 1000), ("10.100000 RUB", 1010), ("9.99 RUB", 999),
    ("10.00000000000001 RUB", None), ("10 USD", None), (None, None), ({"amount": 10}, None),
])
def test_create_binds_provider_invoice_to_id(monkeypatch, details, base):
    from sonar.platega import Payer, Platega
    provider = Platega("merchant", "test", "https://example.test")

    async def post(method, path, body):
        assert method == "POST" and path == "/transaction/process"
        assert body["paymentDetails"] == {"amount": 10, "currency": "RUB"}
        return {"transactionId": "tx-test", "paymentDetails": details, "paymentMethod": "SBPQR",
                "redirect": "https://example.test/pay", "merchantId": "merchant"}

    monkeypatch.setattr(provider, "_call", post)
    created = asyncio.run(provider.create(order_id="test", amount=10, method=2, description="Test",
                                         return_url="", failed_url="", payer=Payer("user", 1, "test", "127.0.0.1")))
    assert created.transaction_id == "tx-test" and created.invoice_kopecks == base


@pytest.mark.parametrize(("fee", "invoice", "reason"), [
    (1, None, "invoice_missing"), (1, 1010, "invoice_mismatch"),
    (1, 999, "invoice_mismatch"), (0, 1000, None), (1, 1000, None), (2, 1000, None),
])
def test_topup_needs_base_and_exact_total(app, con, monkeypatch, fee, invoice, reason):
    monkeypatch.setattr(payments, "SBP_BUYER_PERCENT", fee)
    uid = add_user(con, "owner")
    oid = payments.create_test_topup(con, uid).id
    payments.attach(con, oid, "tx-1", invoice_kopecks=invoice)
    app.state.platega.states["tx-1"] = {
        "id": "tx-1", "payload": oid, "status": "CONFIRMED", "paymentMethod": "SBPQR",
        "paymentDetails": {"currency": "RUB", "amount": Decimal("10") + Decimal(fee) / 10}}
    for _ in range(2):
        asyncio.run(pay.check_order(app.state, payments.get(con, oid)))
    assert pay.topup_check.reason_code(con, oid) == reason
    assert payments.balance(con, uid) == (0 if reason else 10)
    assert con.execute("SELECT COUNT(*) FROM balance_ledger WHERE payment_id=?", (oid,)).fetchone()[0] == int(not reason)
