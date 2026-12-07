"""Заказ на тариф с меньшим числом мест при живой своей подписке — 409 plan_lower (WEB_ACCOUNT Э3)."""
from test_payments import FakePlatega, add_user, app, client, order  # noqa: F401  (фикстуры и хелперы оплаты)

from sonar import subs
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
