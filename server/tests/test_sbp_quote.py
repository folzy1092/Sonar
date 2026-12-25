"""Both website entry points use a pre-payment quote and a second independent, exact GET. No live cashier."""
import asyncio
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

from sonar import payments, subs, web_sessions
from sonar.api.pay import check_order
from test_payments import app, client, add_user, order

PATH = "/api/web/profile/test-topup"
HOOK = "/api/pay/platega/callback"


def setup(app, con, monkeypatch, *, quoted=None, changes=None):
    uid = add_user(con, "bob")
    con.execute("UPDATE users SET tg_id=42 WHERE id=?", (uid,))
    st = app.state
    st.settings.owner_tg_id, st.settings.test_topup_enabled = 42, True
    st.settings.platega_sbp_buyer_fee_percent = "1"
    st.platega.merchant_id = "fixture-merchant"
    original = st.platega.create

    async def create(**kw):
        created = await original(**kw)
        tx = st.platega.states[created.transaction_id]
        tx["paymentMethod"] = "SBPQR"
        tx["paymentDetails"]["amount"] = quoted if quoted is not None else Decimal(kw["amount"]) * Decimal("1.01")
        tx.update(changes or {})
        return created

    monkeypatch.setattr(st.platega, 'create', create)
    token = web_sessions.create(con, uid, None)
    return uid, { "Cookie": f"{web_sessions.COOKIE}={token}", "Origin": st.settings.site_url }


@pytest.mark.parametrize("topup,nominal", [(True,10), (True,37), (True,1000), (False,150)])
@pytest.mark.parametrize("first", ["poll","callback"])
def test_split_site_to_credit_or_deep_exactly_once(app, client, con, monkeypatch, topup, nominal, first):
    uid, headers = setup(app, con, monkeypatch)
    started = client.post(PATH, headers=headers, json={"amount":nominal}) if topup else order(client, plan="ping", period="1m")
    assert started.status_code == (200 if topup else 201) and started.json()["amount"] == nominal
    assert len(app.state.platega.created) == 1
    sent = app.state.platega.created[0]
    oid = sent["order_id"]
    assert sent["amount"] == nominal
    quote = payments.quote_for(con, oid)
    assert quote["principal_rub"] == nominal and quote["charge_minor"] == nominal*101
    assert quote["quoted_provider_id"] == "tx-1"
    # Config changes only affect future checkouts. Webhook amount/fee data never drives credit.
    app.state.settings.platega_sbp_buyer_fee_percent = "0"
    tx = app.state.platega.states["tx-1"]
    tx.update(status="CONFIRMED", comission="0.8", comissionType=0)
    tx["paymentDetails"]["amount"] = Decimal(str(nominal*101/100) + "00000000000000")
    def callback():
        assert client.post(HOOK, json={"id":"tx-1","payload":oid,"status":"CONFIRMED","amount":98765,"currency":"EUR"}).status_code == 200
    def poll():
        asyncio.run(check_order(app.state, payments.get(con, oid)))
    for f in ([poll,callback]*2 if first=="poll" else [callback,poll]*2):
        f()
    assert payments.get(con, oid).status == "paid"
    if topup:
        assert client.get(PATH, headers=headers).json()["amount"] == nominal
        assert payments.balance(con, uid) == nominal and subs.effective(con, uid) is None
        assert [r[0] for r in con.execute("SELECT delta FROM balance_ledger WHERE payment_id=?", (oid,))] == [nominal]
        tx["status"] = "CHARGEBACKED"
        poll(); poll()
        assert payments.balance(con, uid) == 0
    else:
        assert payments.balance(con, uid) == 0 and subs.effective(con, uid).plan == "ping"
        assert con.execute("SELECT amount FROM subscriptions WHERE id=?", (payments.get(con,oid).sub_id,)).fetchone()[0] == nominal
        assert con.execute("SELECT count(*) FROM subscriptions WHERE user_id=?", (uid,)).fetchone()[0] == 1


@pytest.mark.parametrize("field,bad", [("id","foreign"),("payload","foreign"),("paymentMethod","CARD"),
                                        ("merchantId","another-merchant"),("mechantId","another-merchant"),
                                        ("amount","151.499999999999999999999999999999999999999999"),
                                        ("amount","151.51"),("currency","USD"),("currency",None)])
@pytest.mark.parametrize("stage",["quote","settle"])
def test_invalid_quote_never_issued_invalid_confirmed_never_grants(client, app, con, monkeypatch, field,bad,stage):
    uid, _ = setup(app, con, monkeypatch)
    original = app.state.platega.status
    async def status(tid):
        receipt = await original(tid)
        if stage == "quote" or receipt["status"]=="CONFIRMED":
            if field in ("currency","amount"):
                receipt["paymentDetails"][field] = bad
            else:
                receipt[field] = bad
        return receipt
    monkeypatch.setattr(app.state.platega, "status", status)
    started = order(client, plan="ping", period="1m")
    oid = app.state.platega.created[0]["order_id"]
    if stage == "quote":
        assert started.status_code == 502 and "url" not in started.json()
    else:
        assert started.status_code == 201
    app.state.platega.states["tx-1"]["status"] = "CONFIRMED"
    for _ in range(2):
        asyncio.run(check_order(app.state, payments.get(con, oid)))
    assert not subs.effective(con, uid) and payments.balance(con,uid)==0


@pytest.mark.parametrize("amount",[True,9,1001,10.01,"10",None])
def test_bad_variable_nominal_never_calls_cashier(app, client, con, monkeypatch, amount):
    _, headers = setup(app, con, monkeypatch)
    assert client.post(PATH, headers=headers, json={"amount":amount}).status_code==400
    assert not app.state.platega.created


def test_subscription_missing_verified_amount_never_uses_callback(client, app, con):
    uid = add_user(con, "bob")
    started = order(client, plan="ping", period="1m")
    oid = started.json()["order_id"]
    app.state.platega.states['tx-1'].update(status="CONFIRMED",paymentDetails={})
    assert client.post(HOOK,json={"id":"tx-1","status":"CONFIRMED","amount":150,"currency":"RUB","payload":oid}).status_code==200
    assert not subs.effective(con, uid)


@pytest.mark.parametrize("amount,currency", [("149.99","RUB"), ("150.0000000000000001","RUB"), (150,None)])
def test_subscription_without_fee_is_still_cent_exact(client,app,con,amount,currency):
    uid = add_user(con,"bob")
    oid = order(client,plan="ping",period="1m").json()["order_id"]
    app.state.platega.states["tx-1"].update(status="CONFIRMED",paymentDetails={"amount":amount,"currency":currency})
    asyncio.run(check_order(app.state,payments.get(con,oid)))
    assert not subs.effective(con, uid)


def test_quote_preflight_transient_retries_only_get(app, client, con, monkeypatch):
    _, headers = setup(app, con, monkeypatch)
    original = app.state.platega.status
    gets = []
    async def delayed(tid):
        gets.append(tid)
        return None if len(gets) == 1 else await original(tid)
    monkeypatch.setattr(app.state.platega, 'status', delayed)
    assert client.post(PATH, headers=headers).status_code == 200
    assert gets == ["tx-1","tx-1"] and len(app.state.platega.created)==1


def test_rejected_quote_supports_explicit_review_without_credit(app, client, con, monkeypatch):
    uid, headers = setup(app, con, monkeypatch, quoted=Decimal("10.00"))
    failed = client.post(PATH, headers=headers)
    assert failed.status_code == 502 and "url" not in failed.json()
    oid = app.state.platega.created[0]["order_id"]
    assert payments.can_close_test_topup(con, payments.get(con, oid))
    assert client.post(PATH, headers=headers).status_code == 409
    assert len(app.state.platega.created)==1 and payments.balance(con, uid)==0


@pytest.mark.parametrize("event", ["CHARGEBACKED", "PARTIALLY_REFUNDED", "DISPUTED"])
@pytest.mark.parametrize("prior_cancel", [False, True])
def test_split_terminal_before_first_confirm_never_grants(client, app, con, monkeypatch, event, prior_cancel):
    from test_payments import HOOK as auth
    uid, _ = setup(app, con, monkeypatch)
    oid = order(client,plan="ping",period="1m").json()["order_id"]
    receipt = app.state.platega.states["tx-1"]
    if prior_cancel:
        receipt["status"] = "CANCELED"
        asyncio.run(check_order(app.state, payments.get(con, oid)))
    receipt["status"] = "CHARGEBACKED" if event == "CHARGEBACKED" else "CONFIRMED"
    if event=="PARTIALLY_REFUNDED":
        receipt["refundStatus"]="succeeded"
    assert client.post(HOOK,headers=auth,json={"id":"tx-1","payload":oid,"status":event}).status_code==200
    receipt["status"]="CONFIRMED"
    receipt.pop("refundStatus", None)
    asyncio.run(check_order(app.state, payments.get(con, oid)))
    assert not subs.effective(con, uid) and payments.get(con,oid).status == "mismatch"


def test_quoted_subscription_late_confirmation_and_dispute_are_not_silent(client, app, con, monkeypatch, caplog):
    from test_payments import HOOK as auth
    uid, _ = setup(app, con, monkeypatch)
    oid = order(client,plan="ping",period="1m").json()["order_id"]
    receipt = app.state.platega.states["tx-1"]
    def poll():
        return asyncio.run(check_order(app.state,payments.get(con,oid)))
    receipt["status"]="CANCELED"
    assert poll()=="canceled"
    receipt["status"]="CONFIRMED"
    assert poll()=="paid" and poll()=="noop" and subs.effective(con,uid)
    assert client.post(HOOK,headers=auth,json={"id":"tx-1","status":"DISPUTED","payload":oid}).status_code==200
    assert poll()=="dispute_needs_review" and payments.get(con,oid).status=="disputed"
    assert "dispute_needs_review" in caplog.text
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id=?", (uid,)).fetchone()[0]==1
    receipt["refundStatus"]="succeeded"
    assert poll()=="refunded"


@pytest.mark.parametrize("bound", [False,True])
def test_unissued_crashed_test_can_be_reviewed_with_no_credit(client,app,con,monkeypatch,bound):
    from sonar.db import now_ms
    uid,headers=setup(app, con, monkeypatch)
    o=payments.create_test_topup(con,uid,sbp_fee='1')
    if bound:
        payments.attach(con,o.id,"lost-quote")
    # Simulate crash before or after create POST, before the quote was committed/URL issued.
    con.execute("UPDATE payments SET created_at=? WHERE id=?", (now_ms()-310_000,o.id))
    assert client.get(PATH,headers=headers).json()["status"]=="mismatch"
    assert payments.can_close_test_topup(con,payments.get(con,o.id))
    assert payments.balance(con,uid)==0 and not app.state.platega.created


def test_quote_bound_to_issuer_even_if_get_omits_merchant(client, app, con, monkeypatch):
    uid, _ = setup(app, con, monkeypatch)
    oid=order(client,plan="ping",period="1m").json()["order_id"]
    app.state.platega.merchant_id="replacement-cashier"
    app.state.platega.states["tx-1"]["status"]="CONFIRMED"
    assert asyncio.run(check_order(app.state,payments.get(con,oid)))=="noop"
    assert not subs.effective(con,uid)


@pytest.mark.parametrize("event", ["CANCELED","CONFIRMED","CHARGEBACKED"])
def test_concurrent_terminal_get_invalidates_preflight(client,app,con,monkeypatch,event):
    from copy import deepcopy
    uid,_=setup(app,con,monkeypatch)
    original=app.state.platega.status
    first=True
    async def status(tid):
        nonlocal first
        if not first:
            return await original(tid)
        first=False
        snapshot=deepcopy(await original(tid))
        app.state.platega.states[tid]["status"]=event
        o=payments.get(con,snapshot["payload"])
        assert await check_order(app.state,o)=="quote_unverified"
        return snapshot
    monkeypatch.setattr(app.state.platega, 'status', status)
    started=order(client,plan="ping",period="1m")
    assert started.status_code==502 and "url" not in started.json()
    assert not subs.effective(con,uid)


def test_unpaid_canceled_quote_owner_can_review_but_never_retry_silently(client,app,con,monkeypatch):
    uid,headers=setup(app,con,monkeypatch)
    assert client.post(PATH,headers=headers).status_code==200
    o=payments.get(con,app.state.platega.created[0]["order_id"])
    app.state.platega.states[o.provider_id]["status"]="CANCELED"
    assert asyncio.run(check_order(app.state,o))=="canceled"
    assert payments.can_close_test_topup(con,payments.get(con,o.id))
    assert client.post(PATH,headers=headers).status_code==409 and payments.balance(con,uid)==0


@pytest.mark.parametrize("nominal, charged, seller_fee, net", [
    (10, "10.10", "0.70", "9.30"),
    (37, "37.37", "2.59", "34.41"),
    (150, "151.50", "10.50", "139.50"),
    (1000, "1010.00", "70.00", "930.00"),
])
def test_seller_fee_does_not_reduce_topup(app, client, con, monkeypatch, nominal, charged, seller_fee, net):
    from test_payments import HOOK as auth

    # В этой фикстуре обе комиссии рассчитаны от номинала. Выплату продавцу Sonar не проводит.
    assert Decimal(seller_fee) == nominal * Decimal("0.07")
    assert Decimal(net) == nominal - Decimal(seller_fee)
    uid, headers = setup(app, con, monkeypatch, quoted=Decimal(charged))
    response = client.post(PATH, headers=headers, json={"amount": nominal})
    assert response.status_code == 200 and response.json()["amount"] == nominal
    sent, = app.state.platega.created
    assert sent["amount"] == nominal
    oid = sent["order_id"]
    assert payments.quote_for(con, oid)["charge_minor"] == Decimal(charged) * 100
    receipt = app.state.platega.states["tx-1"]
    receipt.update(status="CONFIRMED", comission=seller_fee)
    event = {"id": "tx-1", "payload": oid, "status": "CONFIRMED"}
    for _ in range(3):
        assert client.post(HOOK, headers=auth, json=event).status_code == 200
        assert payments.balance(con, uid) == nominal
    asyncio.run(check_order(app.state, payments.get(con, oid)))
    rows = con.execute("SELECT delta FROM balance_ledger WHERE payment_id=?", (oid,))
    assert [r[0] for r in rows] == [nominal]


@pytest.mark.parametrize("first", ["callback", "poll"])
@pytest.mark.parametrize("event", ["CHARGEBACKED", "REFUNDED", "PARTIALLY_REFUNDED", "DISPUTED", "CONFIRMED"])
def test_subscription_reversal_before_first_confirmation_is_not_lost(app, client, con, first, event):
    from test_payments import HOOK as auth

    referrer = add_user(con, "alice")
    uid = add_user(con, "bob", referred_by=referrer)
    oid = order(client, plan="ping", period="1m").json()["order_id"]
    assert payments.quote_for(con, oid) is None
    receipt = app.state.platega.states["tx-1"]
    receipt.update(status=event, paymentMethod="SBPQR")
    if event == "CONFIRMED":
        receipt["refundStatus"] = "Succeeded"
    body = {"id": "tx-1", "payload": oid, "status": event}
    if first == "callback":
        assert client.post(HOOK, headers=auth, json=body).status_code == 200
    else:
        asyncio.run(check_order(app.state, payments.get(con, oid)))

    receipt.update(status="CONFIRMED")
    receipt.pop("refundStatus", None)
    body["status"] = "CONFIRMED"
    for _ in range(2):
        assert client.post(HOOK, headers=auth, json=body).status_code == 200
        asyncio.run(check_order(app.state, payments.get(con, oid)))
    assert payments.get(con, oid).status == "mismatch"
    assert subs.effective(con, uid) is None
    assert payments.balance(con, referrer) == 0
    assert not con.execute("SELECT id FROM subscriptions WHERE user_id=?", (uid,)).fetchone()


def test_subscription_poll_observes_completed_refund_exactly_once(app, client, con):
    referrer = add_user(con, "alice")
    uid = add_user(con, "bob", referred_by=referrer)
    oid = order(client, plan="ping", period="1m").json()["order_id"]
    receipt = app.state.platega.states["tx-1"]
    receipt.update(status="CONFIRMED", paymentMethod=2)

    def poll():
        return asyncio.run(check_order(app.state, payments.get(con, oid)))

    assert poll() == "paid" and payments.balance(con, referrer) == 30
    receipt["refundStatus"] = "Succeeded"
    assert poll() == "refunded"
    assert poll() == "noop"
    receipt.pop("refundStatus")
    assert poll() == "noop"
    assert payments.get(con, oid).status == "refunded"
    assert subs.effective(con, uid) is None and payments.balance(con, referrer) == 0
    assert [r[0] for r in con.execute("SELECT delta FROM balance_ledger WHERE payment_id=? ORDER BY id", (oid,))] == [30, -30]


@pytest.mark.parametrize("method,bad", [(2, None), (2, "CARD"), (2, 11), (11, 2), (11, "SBPQR"), (11, "unknown")])
def test_late_paid_subscription_requires_order_method_from_get(app, client, con, method, bad):
    from test_payments import HOOK as auth

    uid = add_user(con, "bob")
    oid = order(client, plan="ping", period="1m", method=method).json()["order_id"]
    receipt = app.state.platega.states["tx-1"]
    receipt.update(status="CANCELED")
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "canceled"
    receipt.update(status="CONFIRMED", paymentMethod=bad)
    body = {"id": "tx-1", "payload": oid, "status": "CONFIRMED", "paymentMethod": method}
    for _ in range(2):
        assert client.post(HOOK, headers=auth, json=body).status_code == 503
        asyncio.run(check_order(app.state, payments.get(con, oid)))
    assert payments.get(con, oid).status == "canceled"
    assert subs.effective(con, uid) is None
    receipt["paymentMethod"] = method
    assert client.post(HOOK, headers=auth, json=body).status_code == 200
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    assert payments.get(con, oid).status == "paid"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id=?", (uid,)).fetchone()[0] == 1


@pytest.mark.parametrize("bad", ["unknown", "ERIP", "CRYPTO"])
def test_pending_order_requires_explicit_method_code(app, client, con, bad):
    from test_payments import HOOK as auth

    uid = add_user(con, "bob")
    oid = order(client, plan="ping", period="1m", method=11).json()["order_id"]
    receipt = app.state.platega.states["tx-1"]
    receipt.update(status="CONFIRMED", paymentMethod=bad)
    body = {"id": "tx-1", "payload": oid, "status": "CONFIRMED", "paymentMethod": 11}
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "method_unverified"
    assert client.post(HOOK, headers=auth, json=body).status_code == 503
    assert payments.get(con, oid).status == "pending" and subs.effective(con, uid) is None
    receipt["paymentMethod"] = 11
    assert client.post(HOOK, headers=auth, json=body).status_code == 200
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "noop"
    assert payments.get(con, oid).status == "paid"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id=?", (uid,)).fetchone()[0] == 1


@pytest.mark.parametrize("nominal", [10, 37])
def test_topup_get_fractional_method_code_is_retryable(app, client, con, monkeypatch, nominal):
    from sonar.platega import _STATUS_JSON
    from test_payments import HOOK as auth

    uid, headers = setup(app, con, monkeypatch, quoted=nominal)
    app.state.settings.platega_sbp_buyer_fee_percent = "0"
    assert client.post(PATH, headers=headers, json={"amount": nominal}).status_code == 200
    oid = app.state.platega.created[0]["order_id"]
    receipt = app.state.platega.states["tx-1"]
    receipt.update(_STATUS_JSON('{"status":"CONFIRMED","paymentMethod":2.0}'))
    body = {"id": "tx-1", "payload": oid, "status": "CONFIRMED", "paymentMethod": 2}
    assert client.post(HOOK, headers=auth, json=body).status_code == 503
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "method_unverified"
    assert payments.get(con, oid).status == "pending" and payments.balance(con, uid) == 0
    receipt["paymentMethod"] = 2
    assert asyncio.run(check_order(app.state, payments.get(con, oid))) == "paid"
    assert client.post(HOOK, headers=auth, json=body).status_code == 200
    assert payments.balance(con, uid) == nominal


@pytest.mark.parametrize("method", sorted(payments.METHODS))
def test_documented_method_codes_are_integers(con, method):
    uid = add_user(con, "bob")
    created = payments.create(con, uid, "ping", "1m", method, (method,))
    assert payments.receipt_method_matches(created, {"paymentMethod": method})
    assert payments.receipt_method_matches(created, {"paymentMethod": "SBPQR"}) == (method == 2)
    for bad in (str(method), Decimal(f"{method}.0"), True, None, "unknown"):
        assert not payments.receipt_method_matches(created, {"paymentMethod": bad})
