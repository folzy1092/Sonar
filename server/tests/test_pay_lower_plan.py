"""Заказ на тариф с меньшим числом мест при живой своей подписке — 409 plan_lower (WEB_ACCOUNT Э3)."""
from test_payments import FakePlatega, add_user, app, client, order  # noqa: F401  (фикстуры и хелперы оплаты)

import pytest

from sonar import payments, subs
from sonar.db import now_ms

DAY_MS = 86_400_000


def _count(con) -> int:
    return con.execute("SELECT COUNT(*) FROM payments").fetchone()[0]


def test_lower_plan_while_own_subscription_is_409(client, app, con):
    bob = add_user(con, "bob")
    subs.grant(con, bob, "echo", 30)
    r = order(client, plan="ping")
    assert r.status_code == 409 and r.json()["error"]["code"] == "plan_lower"
    assert _count(con) == 0 and app.state.platega.created == []


def test_same_and_bigger_plan_pass(client, con):
    bob = add_user(con, "bob")
    subs.grant(con, bob, "echo", 30)
    assert order(client, plan="echo").status_code == 201
    assert order(client, plan="fleet").status_code == 201


def test_lower_plan_passes_after_subscription_ended(client, con):
    bob = add_user(con, "bob")
    subs.grant(con, bob, "echo", 30, now=now_ms() - 40 * DAY_MS)
    assert order(client, plan="ping").status_code == 201


def test_seat_in_foreign_subscription_does_not_block(client, con):
    bob = add_user(con, "bob")
    ann = add_user(con, "ann")
    subs.grant(con, ann, "fleet", 30)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (bob, ann, now_ms()))
    assert order(client, plan="ping").status_code == 201


def test_unknown_plan_is_400_before_409(client, con):
    bob = add_user(con, "bob")
    subs.grant(con, bob, "echo", 30)
    r = order(client, plan="gold")
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_plan"


def test_pay_from_balance_with_lower_plan_is_409(client, con):
    ann = add_user(con, "ann", token="t-ann")
    subs.grant(con, ann, "echo", 30)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 1000, 'referral', 1)", (ann,))
    r = client.post("/api/me/subscription/balance", json={"plan": "ping", "period": "1m"},
                    headers={"Authorization": "Bearer t-ann"})
    assert r.status_code == 409 and r.json()["error"]["code"] == "plan_lower"
    assert payments.balance(con, ann) == 1000      # ничего не списано


def test_pay_from_balance_same_or_bigger_plan_passes(con):
    ann = add_user(con, "ann")
    subs.grant(con, ann, "echo", 30)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 5000, 'referral', 1)", (ann,))
    payments.pay_from_balance(con, ann, "echo", "1m")
    payments.pay_from_balance(con, ann, "fleet", "1m")


def test_pay_from_balance_lower_plan_raises_before_balance_check(con):
    ann = add_user(con, "ann")
    subs.grant(con, ann, "echo", 30)
    with pytest.raises(payments.PayError) as e:
        payments.pay_from_balance(con, ann, "ping", "1m")      # баланса нет, но тариф проверяется первым
    assert (e.value.status, e.value.code) == (409, "plan_lower")
