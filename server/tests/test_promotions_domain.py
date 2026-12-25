from concurrent.futures import ThreadPoolExecutor
from threading import Barrier

import pytest

from sonar import payments, promotions as p, subs
from sonar.db import connect, tx


def user(con, uid):
    con.execute("INSERT INTO users(id,number,login,username,display_name,created_at)"
                " VALUES(?,(SELECT count(*)+1 FROM users),?,?,?,0)", (uid, uid, uid, uid))


def campaign(con, **changes):
    fields = dict(code="december", label="Winter", kind="percent", value=15,
                  min_total=1, min_payable=1, total_limit=2, per_user_limit=1,
                  starts_at=100, ends_at=10000, first_paid=False,
                  plans=["ping"], periods=["1m"], methods=[2], users=[])
    fields.update(changes)
    return p.create_campaign(con, fields, "owner")


def quote(con, uid, code="december", now=101, provider_min=1):
    return p.quote(con, code, uid, "ping", "1m", 2, 150, provider_min, now)


def order(con, uid, oid, q, now=101):
    with tx(con):
        con.execute("INSERT INTO payments(id,user_id,plan,months,amount,method,status,created_at,updated_at)"
                    " VALUES(?,?,'ping',1,?,2,'created',?,?)", (oid, uid, q["amount"], now, now))
        p.reserve(con, oid, "r_" + oid, q, uid, now)


def test_quote_is_readonly_and_admin_history(con):
    user(con, "u1")
    cid = campaign(con)
    assert p.get_campaign(con, cid)["status"] == "draft"
    with pytest.raises(p.PromoError, match="promo_unavailable"):
        quote(con, "u1")
    p.set_status(con, cid, "active", "owner")
    q = quote(con, "u1", " DECEMBER ")
    assert (q["list_amount"], q["discount"], q["amount"]) == (150, 22, 128)
    assert con.execute("SELECT count(*) FROM promo_reservations").fetchone()[0] == 0
    assert [r["action"] for r in p.history(con, cid)] == ["active", "create"]
    assert p.list_campaigns(con, "decem", "active")[0]["id"] == cid
    for now in (99, 10000):
        with pytest.raises(p.PromoError, match="promo_unavailable"):
            quote(con, "u1", now=now)
    for minimum in (None, 129):
        with pytest.raises(p.PromoError, match="promo_unavailable"):
            quote(con, "u1", provider_min=minimum)
    p.set_status(con, cid, "archived", "owner")
    with pytest.raises(p.PromoError):
        p.set_status(con, cid, "active", "owner")


@pytest.mark.parametrize("changes", [
    {"value": True}, {"value": 100}, {"value": -1}, {"total_limit": 0},
    {"per_user_limit": 3}, {"starts_at": 20000}, {"methods": [99]}, {"plans": ["gift"]},
    {"periods": ["2m"]}, {"first_paid": 1}, {"users": ["unknown"]}, {"code": "bad code"},
])
def test_invalid_fields(con, changes):
    with pytest.raises(p.PromoError):
        campaign(con, **changes)


def test_reservations_refund_limit_and_late_review(con):
    user(con, "u1")
    user(con, "u2")
    cid = campaign(con, total_limit=1)
    p.set_status(con, cid, "active", "owner")
    q = quote(con, "u1")
    order(con, "u1", "p1", q)
    assert p.attach_url(con, "p1", "https://provider.invalid/invoice", now=101)
    assert not p.attach_url(con, "p1", "https://provider.invalid/other", now=101)
    r = p.by_request(con, "u1", "r_p1")
    assert r["checkout_url"] == "https://provider.invalid/invoice"
    assert (r["code"], r["period"], r["method"]) == ("DECEMBER", "1m", 2)
    assert "checkout_url" not in str(p.history(con, cid))
    with pytest.raises(p.PromoError):
        quote(con, "u2")
    assert p.set_reservation(con, "p1", "released", 102)
    assert p.set_reservation(con, "p1", "review", 103)
    assert not p.set_reservation(con, "p1", "used", 104)
    order(con, "u2", "p2", quote(con, "u2", now=104), 104)
    p.set_status(con, cid, "paused", "owner")
    assert p.set_reservation(con, "p2", "used", 105)
    assert p.set_reservation(con, "p2", "refunded", 106)
    p.set_status(con, cid, "active", "owner")
    with pytest.raises(p.PromoError):
        quote(con, "u1", now=107)


def test_first_paid_and_stale_price(con):
    user(con, "u1")
    a = campaign(con, first_paid=True)
    b = campaign(con, first_paid=True, code="other")
    p.set_status(con, a, "active", "owner")
    p.set_status(con, b, "active", "owner")
    q = quote(con, "u1")
    order(con, "u1", "p1", q)
    with pytest.raises(p.PromoError):
        quote(con, "u1", "other")
    assert p.set_reservation(con, "p1", "released", 102)
    con.execute("UPDATE payments SET status='refunded',paid_at=102 WHERE id='p1'")
    with pytest.raises(p.PromoError):
        quote(con, "u1", "other", now=103)


def test_expiry_and_concurrent_last_slot(tmp_path):
    path = tmp_path / "test.sqlite"
    con = connect(path)
    user(con, "u1")
    user(con, "u2")
    cid = campaign(con, total_limit=1, ends_at=10_000_000_000)
    p.set_status(con, cid, "active", "owner")
    barrier = Barrier(2, timeout=10)

    def try_order(uid):
        db = connect(path)
        q = quote(db, uid)
        barrier.wait()
        try:
            order(db, uid, uid, q)
        except p.PromoError:
            return False
        finally:
            db.close()
        return True

    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(try_order, ("u1", "u2")))
    assert sum(results) == 1
    row = con.execute("SELECT order_id,state,expires_at FROM promo_reservations").fetchone()
    first, expiry = row["order_id"], row["expires_at"]
    other = "u2" if first == "u1" else "u1"
    assert row["state"] == "reserved" and expiry == 101 + 48 * 3600_000
    assert con.execute("SELECT count(*) FROM payments").fetchone()[0] == 1
    assert payments.attach(con, first, "bank-" + first, now=102)
    with pytest.raises(p.PromoError, match="promo_unavailable"):
        quote(con, other, now=expiry - 1)
    assert not p.set_reservation(con, first, "used", expiry)
    q = quote(con, other, now=expiry)
    order(con, other, other, q, expiry)
    assert p.reservation(con, first)["state"] == "released"
    assert payments.attach(con, other, "bank-" + other, now=expiry)

    def settle(oid, status, now):
        receipt = {"id": "bank-" + oid, "payload": oid, "status": status, "paymentMethod": 2,
                   "paymentDetails": {"currency": "RUB", "amount": q["amount"]}}
        return payments.apply(con, oid, status, None, None, now=now,
                              verified_provider=True, promo_receipt=receipt)

    # Опоздавшее подтверждение и повтор не забирают место у следующего заказа.
    assert settle(first, "CONFIRMED", expiry + 1) == "mismatch"
    assert settle(first, "CONFIRMED", expiry + 2) == "noop"
    assert p.reservation(con, first)["state"] == "review"
    assert p.reservation(con, first)["consumes"] == 0
    assert not subs.effective(con, first, now=expiry + 2)
    assert settle(other, "CONFIRMED", expiry + 3) == "paid"
    assert settle(other, "CONFIRMED", expiry + 4) == "noop"
    assert subs.effective(con, other, now=expiry + 4)
    assert con.execute("SELECT count(*) FROM subscriptions").fetchone()[0] == 1
    assert settle(other, "REFUNDED", expiry + 5) == "refunded"
    assert settle(other, "REFUNDED", expiry + 6) == "noop"
    assert not subs.effective(con, other, now=expiry + 6)
    assert p.reservation(con, other)["state"] == "refunded"
    assert p.reservation(con, other)["consumes"] == 1
    with pytest.raises(p.PromoError, match="promo_unavailable"):
        quote(con, first, now=expiry + 7)
    con.close()


def test_fixed_private_campaign_and_price_input(con):
    user(con, "u1")
    user(con, "u2")
    cid = campaign(con, kind="fixed", value=100, users=["u1"], min_payable=50)
    p.set_status(con, cid, "active", "owner")
    assert quote(con, "u1")["amount"] == 50
    for uid, plan, period, method, amount in [
        ("u2", "ping", "1m", 2, 150),
        ("u1", "echo", "1m", 2, 285),
        ("u1", "ping", "3m", 2, 405),
        ("u1", "ping", "1m", 11, 150),
        ("u1", "ping", "1m", 2, 151),
    ]:
        with pytest.raises(p.PromoError, match="promo_unavailable"):
            p.quote(con, "december", uid, plan, period, method, amount, 1, 101)
    with pytest.raises(p.PromoError, match="duplicate_code"):
        campaign(con, code="DECEMBER")


def test_same_account_single_open_reservation(con):
    user(con, "u1")
    cid = campaign(con, per_user_limit=2)
    p.set_status(con, cid, "active", "owner")
    q = quote(con, "u1")
    order(con, "u1", "p1", q)
    with pytest.raises(p.PromoError):
        quote(con, "u1")
    with tx(con):
        p.reserve(con, "p1", "r_p1", q, "u1", 102)
    assert p.set_reservation(con, "p1", "used", 103)
    q2 = quote(con, "u1", now=104)
    order(con, "u1", "p2", q2, now=104)


def test_close_review_releases_capacity_and_audits_without_grant(con):
    user(con, "u1")
    user(con, "u2")
    cid = campaign(con, total_limit=1)
    p.set_status(con, cid, "active", "owner")
    order(con, "u1", "p1", quote(con, "u1"))
    p.attach_url(con, "p1", "https://provider.invalid/invoice", now=101)
    rows = p.needs_review(con, cid)
    assert rows == [{"order_id": "p1", "state": "reserved", "order_status": "created",
                     "amount": 128, "created_at": 101, "has_provider": False}]
    with pytest.raises(p.PromoError):
        p.close_review(con, "p1", "owner", "  ")
    with pytest.raises(p.PromoError):
        p.close_review(con, "p1", "owner", "A"*201)
    assert p.close_review(con, "p1", "owner", "  verified\nno payment\u0000  ", 105)
    assert not p.close_review(con, "p1", "owner", "duplicate", 106)
    assert p.needs_review(con, cid) == []
    r = p.reservation(con, "p1")
    assert (r["state"], r["consumes"], r["checkout_url"]) == ("review_closed", 0, None)
    for state in ("used", "review", "released", "refunded"):
        assert not p.set_reservation(con, "p1", state, 106)
    assert not p.attach_url(con, "p1", "https://provider.invalid/late")
    entry = p.history(con, cid)[0]
    assert (entry["actor"], entry["action"], entry["ts"]) == ("owner", "review_closed", 105)
    assert "verified no payment" in entry["detail"]
    assert con.execute("SELECT status FROM payments WHERE id='p1'").fetchone()[0] == "created"
    assert con.execute("SELECT count(*) FROM subscriptions").fetchone()[0] == 0
    assert con.execute("SELECT count(*) FROM balance_ledger").fetchone()[0] == 0
    order(con, "u2", "p2", quote(con, "u2", now=106), 106)


def test_close_review_only_exceptional_ungranted(con):
    user(con, "u1")
    cid = campaign(con)
    p.set_status(con, cid, "active", "owner")
    order(con, "u1", "p1", quote(con, "u1"))
    con.execute("UPDATE payments SET status='pending',provider_id='provider' WHERE id='p1'")
    assert p.needs_review(con, cid) == []
    assert not p.close_review(con, "p1", "owner", "pending")
    assert p.set_reservation(con, "p1", "review", 103)
    assert p.needs_review(con, cid)[0]["has_provider"] is True
    con.execute("UPDATE payments SET paid_at=104 WHERE id='p1'")
    assert not p.close_review(con, "p1", "owner", "already granted")
    assert p.needs_review(con, cid) == []
    con.execute("UPDATE payments SET paid_at=NULL,status='mismatch' WHERE id='p1'")
    assert p.close_review(con, "p1", "owner", "reconciled", 105)
    assert [r["action"] for r in p.history(con, cid)][:2] == ["review_closed", "review"]


def test_expired_unknown_invoice_remains_owner_visible_after_next_slot(con):
    user(con, "u1")
    user(con, "u2")
    cid = campaign(con, total_limit=1, ends_at=10_000_000_000)
    p.set_status(con, cid, "active", "owner")
    quote1 = quote(con, "u1")
    order(con, "u1", "p1", quote1)
    expiry = p.reservation(con, "p1")["expires_at"]
    assert p.expire_reserved(con, expiry) == 1
    assert p.reservation(con, "p1")["consumes"] == 0
    assert not p.attach_url(con, "p1", "https://provider.invalid/late")
    assert not p.set_reservation(con, "p1", "used", expiry)
    q2 = quote(con, "u2", now=expiry)
    order(con, "u2", "p2", q2, expiry)
    rows = {r["order_id"]: r for r in p.needs_review(con, cid)}
    assert rows["p1"]["state"] == "released"
    assert not rows["p1"]["has_provider"]
    assert p.close_review(con, "p1", "owner", "verified absence of invoice", expiry)
    assert p.reservation(con, "p1")["state"] == "review_closed"
    assert p.by_request(con, "u1", "r_p1")["state"] == "review_closed"
    assert not p.set_reservation(con, "p1", "used", expiry)
    assert p.set_reservation(con, "p2", "used", expiry + 1)
    with pytest.raises(p.PromoError):
        quote(con, "u1", now=expiry + 2)
