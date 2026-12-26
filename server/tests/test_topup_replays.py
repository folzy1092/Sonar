"""SVC-03. Пополнение через приложение с синтетической кассой и SQLite :memory:."""
import asyncio
from decimal import Decimal

import pytest

from sonar import payments
from sonar.api.pay import check_order
from test_payments import HOOK, app, client  # noqa: F401
from test_sbp_quote import HOOK as CALLBACK, PATH, setup as setup_topup


@pytest.fixture(params=[(37, 3737), (150, 15150), (1000, 101000)], ids=["37rub", "150rub", "1000rub"])
def topup(request, con, app, client, monkeypatch):
    nominal, minor = request.param
    uid, headers = setup_topup(app, con, monkeypatch)
    response = client.post(PATH, headers=headers, json={"amount": nominal})
    assert response.status_code == 200
    bank = app.state.platega
    issued, = bank.created
    oid = issued["order_id"]
    quote = payments.quote_for(con, oid)
    assert (quote["principal_rub"], quote["charge_minor"], quote["buyer_percent"]) == (nominal, minor, 1)
    tid = quote["quoted_provider_id"]
    tx = bank.states[tid]
    assert tx["paymentDetails"] == {"currency": "RUB", "amount": Decimal(minor).scaleb(-2)}

    def notify(status, expected=200):
        # Сумма для проводки берётся из независимо проверенного ответа кассы.
        event = {"id": tid, "payload": oid, "status": status, "amount": 1}
        assert client.post(CALLBACK, json=event, headers=HOOK).status_code == expected

    def poll():
        asyncio.run(check_order(app.state, payments.get(con, oid)))

    def verify(status, *, credited=False, reversed_once=False):
        current, paid_at = con.execute("SELECT status, paid_at FROM payments WHERE id=?", (oid,)).fetchone()
        assert current == status
        assert (paid_at is not None) == credited
        rows = con.execute("SELECT payment_id, user_id, reason, delta FROM balance_ledger ORDER BY id")
        expected = [(oid, uid, "topup_test", nominal)] if credited else []
        if reversed_once:
            expected.append((oid, uid, "topup_test_back", -nominal))
        assert [tuple(row) for row in rows] == expected
        assert payments.wallet_parts(con, uid) == (0, nominal if status == "paid" else 0)
        assert not con.execute("SELECT 1 FROM subscriptions").fetchone()

    verify("pending")
    return tx, minor, notify, poll, verify


@pytest.mark.parametrize("event,final", [
    ("REFUNDED", "refunded"), ("CHARGEBACKED", "chargeback"),
    ("DISPUTED", "disputed"), ("PARTIALLY_REFUNDED", "partial_review"),
])
def test_duplicate_confirm_and_reversal_do_not_repeat_ledger_entries(topup, event, final):
    tx, _, notify, poll, verify = topup
    tx["status"] = "CONFIRMED"
    notify("CONFIRMED")
    poll()
    notify("CONFIRMED")
    verify("paid", credited=True)
    if event == "PARTIALLY_REFUNDED":
        tx["refundStatus"] = "succeeded"
    elif event != "DISPUTED":
        tx["status"] = event
    notify(event)
    notify(event)
    # Повтор исходного подтверждения не возобновляет замороженный или возвращённый остаток.
    tx.pop("refundStatus", None)
    tx["status"] = "CONFIRMED"
    notify("CONFIRMED")
    poll()
    verify(final, credited=True, reversed_once=event in ("REFUNDED", "CHARGEBACKED"))
    if event in ("DISPUTED", "PARTIALLY_REFUNDED"):
        tx["status"] = "REFUNDED"
        poll()
        notify("REFUNDED")
        verify("refunded", credited=True, reversed_once=True)


def test_canceled_then_late_confirmation_never_credits_topup(topup):
    tx, _, notify, poll, verify = topup
    tx["status"] = "CANCELED"
    notify("CANCELED")
    notify("CANCELED")
    verify("canceled")
    tx["status"] = "CONFIRMED"
    poll()
    notify("CONFIRMED")
    verify("canceled")


@pytest.mark.parametrize("field,value,expected,status", [
    ("currency", "USD", 200, "mismatch"),
    ("amount", -1, 200, "mismatch"),
    ("amount", 1, 200, "mismatch"),
    ("paymentMethod", "CARD", 503, "pending"),
    ("payload", "unrelated-order", 200, "pending"),
    ("id", "unrelated-receipt", 503, "pending"),
])
def test_invalid_provider_data_cannot_credit_on_replay(topup, field, value, expected, status):
    tx, minor, notify, poll, verify = topup
    tx["status"] = "CONFIRMED"
    if field == "amount":
        tx["paymentDetails"][field] = Decimal(minor + value).scaleb(-2)
    elif field == "currency":
        tx["paymentDetails"][field] = value
    else:
        tx[field] = value
    notify("CONFIRMED", expected)
    poll()
    notify("CONFIRMED", expected)
    verify(status)
    if status == "mismatch":
        # Поздняя правильная сумма не должна молча переоткрывать заказ после расхождения.
        tx["paymentDetails"] = {"amount": Decimal(minor).scaleb(-2), "currency": "RUB"}
        notify("CONFIRMED")
        verify("mismatch")
