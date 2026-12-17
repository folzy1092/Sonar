"""Админка «Оплаты» (admin/payments.py): список с фильтрами, карточка, «Требует внимания», действия владельца."""
import itertools
import re
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from sonar import payments, subs
from sonar.admin.auth import AdminAuth
from sonar.api import pay
from sonar.config import Settings
from sonar.db import kv_get, kv_set, now_ms
from sonar.platega import PlategaError
from sonar.web import create_app

NEW_PASSWORD = "river-sonar-42"
HELPER_PASSWORD = "helper-pass-777"
HOUR = 3600_000
_n = itertools.count(1)


class FakePlatega:
    """Вместо HTTP: статус отдаёт из словаря, как в test_payments."""

    def __init__(self):
        self.states, self.fail, self.asked = {}, False, []

    def authentic(self, headers):
        return False

    async def status(self, tid):
        self.asked.append(tid)
        if self.fail:
            raise PlategaError("нет связи")
        return self.states.get(tid)


def csrf(html: str) -> str:
    return re.search(r'name="csrf" value="([^"]+)"', html).group(1)


def sign_in(client, login, password, new):
    client.post("/admin/login", data={"login": login, "password": password, "csrf": csrf(client.get("/admin/login").text)})
    r = client.post("/admin/password", data={"csrf": csrf(client.get("/admin/password").text), "old": password,
                                             "new": new, "again": new}, follow_redirects=False)
    assert r.headers["location"] == "/admin/?m=password_changed"


def add_user(con, login, tg_id=None):
    uid = f"u_{login}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id) VALUES (?,?,?,?,?,?,?)",
                (uid, next(_n) + 100, login, login, login, now_ms(), tg_id))
    return uid


def add_order(con, uid, status="pending", provider="auto", created=None, method=2, amount=765, months=3, plan="echo"):
    n = next(_n)
    oid = f"p_order{n:04d}"
    provider = f"tx-{n}" if provider == "auto" else provider
    created = created or now_ms()
    con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, provider_id, status, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?,?,?)", (oid, uid, plan, months, amount, method, provider, status, created, created))
    return oid


@pytest.fixture
def site(con, tmp_path):
    factory = AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path))
    app.state.platega = FakePlatega()
    app.state.notices = []

    async def on_payment(order_id, outcome):
        app.state.notices.append((order_id, outcome))
    app.state.on_payment = on_payment
    owner = TestClient(app, base_url="http://testserver")
    sign_in(owner, "folzy", factory, NEW_PASSWORD)
    return SimpleNamespace(app=app, owner=owner, con=con, platega=app.state.platega)


def act(client, order_id, action, **data):
    token = csrf(client.get(f"/admin/payments/{order_id}").text)
    return client.post(f"/admin/payments/{order_id}/{action}", data={"csrf": token, **data}, follow_redirects=False)


def sub_count(con, uid):
    return con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = ?", (uid,)).fetchone()[0]


def audit_rows(con, action):
    return con.execute("SELECT * FROM admin_audit WHERE action = ? ORDER BY id", (action,)).fetchall()


# ---- список, фильтры, поиск ----

def test_list_shows_orders_and_filters(site, con):
    bob, amy = add_user(con, "bob"), add_user(con, "amy")
    paid = add_order(con, bob, "paid", method=2)
    canceled = add_order(con, amy, "canceled", method=13, amount=300)
    form = add_order(con, amy, "paid", method=None)
    page = site.owner.get("/admin/payments").text
    assert paid in page and canceled in page and form in page and "765 ₽" in page
    only_paid = site.owner.get("/admin/payments?s=paid").text
    assert paid in only_paid and form in only_paid and canceled not in only_paid
    crypto = site.owner.get("/admin/payments?method=13").text
    assert canceled in crypto and paid not in crypto
    no_method = site.owner.get(f"/admin/payments?method={'none'}").text
    assert form in no_method and paid not in no_method
    # мусор в фильтрах не роняет страницу и не фильтрует
    assert paid in site.owner.get("/admin/payments?s=zzz&method=99&since=вчера&page=abc").text


def test_list_period_filter(site, con):
    bob = add_user(con, "bob")
    old = add_order(con, bob, "paid", created=1_700_049_600_000)   # 2023-11-15 12:00 UTC
    new = add_order(con, bob, "paid")
    page = site.owner.get("/admin/payments?since=2023-11-15&until=2023-11-15").text
    assert old in page and new not in page
    page = site.owner.get("/admin/payments?since=2023-11-16").text
    assert new in page and old not in page
    assert old in site.owner.get("/admin/payments?until=2023-11-20").text


def test_list_search_by_order_transaction_and_user(site, con):
    bob, amy = add_user(con, "bob"), add_user(con, "amy")
    a = add_order(con, bob, "paid", provider="tx-alpha-111")
    b = add_order(con, amy, "paid", provider="tx-beta-222")
    for q, hit, miss in (("alpha-111", a, b), (b, b, a), ("@amy", b, a), ("bob", a, b), (amy, b, a),
                         ("#" + str(con.execute("SELECT number FROM users WHERE id = ?", (bob,)).fetchone()[0]), a, b)):
        page = site.owner.get("/admin/payments", params={"q": q}).text
        assert hit in page and miss not in page, q
    assert "Под этот фильтр заказов нет" in site.owner.get("/admin/payments?q=nobody").text
    # % и _ в поиске — просто знаки, а не шаблон
    assert "Под этот фильтр заказов нет" in site.owner.get("/admin/payments", params={"q": "%"}).text


def test_list_paginates_by_100(site, con):
    bob = add_user(con, "bob")
    base = now_ms() - 10 * HOUR
    ids = [add_order(con, bob, "paid", created=base + i) for i in range(105)]
    first = site.owner.get("/admin/payments").text
    second = site.owner.get("/admin/payments?page=2").text
    assert len(set(re.findall(r"p_order\d{4}", first))) == 100 and ids[-1] in first and ids[0] not in first
    assert len(set(re.findall(r"p_order\d{4}", second))) == 5 and ids[0] in second
    assert "1 из 2" in first and "2 из 2" in second
    assert "page=2" in first and "s=paid" in site.owner.get("/admin/payments?s=paid").text


def test_buyer_email_is_not_shown(site, con):
    bob = add_user(con, "bob", tg_id=5512345678)
    oid = add_order(con, bob, "paid")
    for path in ("/admin/payments", f"/admin/payments/{oid}"):
        html = site.owner.get(path).text
        assert "@telegram.org" not in html and "@mail.ru" not in html


# ---- права ----

def test_requires_login(site):
    anon = TestClient(site.app, base_url="http://testserver")
    for path in ("/admin/payments", "/admin/payments/p_x"):
        assert anon.get(path, follow_redirects=False).headers["location"].startswith("/admin/login")
    assert anon.post("/admin/payments/p_x/check", data={}, follow_redirects=False).headers["location"].startswith("/admin/login")


def _panel_helper(site):
    """Помощник с одним правом panel, вошёл в админку."""
    con = site.con
    uid = add_user(con, "mira", tg_id=300)
    owner_csrf = csrf(site.owner.get("/admin/access").text)
    r = site.owner.post("/admin/access", data={"csrf": owner_csrf, "user": "#" + str(
        con.execute("SELECT number FROM users WHERE id = ?", (uid,)).fetchone()[0]), "perm_panel": "1"})
    password = re.search(r'одноразовый пароль <span class="mono">([^<]+)</span>', r.text).group(1)
    client = TestClient(site.app, base_url="http://testserver")
    sign_in(client, "mira", password, HELPER_PASSWORD)
    return client


def test_panel_helper_sees_orders_but_cannot_act(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending")
    client = _panel_helper(site)
    assert oid in client.get("/admin/payments").text
    card = client.get(f"/admin/payments/{oid}")
    assert card.status_code == 200 and "Зачесть вручную" not in card.text and "только владельцу" in card.text
    token = csrf(client.get("/admin/").text)
    for action, data in (("check", {}), ("credit", {"reason": "точно пришло"}), ("close", {})):
        r = client.post(f"/admin/payments/{oid}/{action}", data={"csrf": token, **data}, follow_redirects=False)
        assert r.status_code == 403, action
    assert payments.get(con, oid).status == "pending" and sub_count(con, bob) == 0
    assert not audit_rows(con, "pay_credit") and not audit_rows(con, "pay_reconcile")


def test_action_needs_csrf_and_known_order(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending")
    r = site.owner.post(f"/admin/payments/{oid}/credit", data={"csrf": "bad", "reason": "x"}, follow_redirects=False)
    assert r.headers["location"] == f"/admin/payments/{oid}?e=csrf" and payments.get(con, oid).status == "pending"
    r = site.owner.get("/admin/payments/p_nope", follow_redirects=False)
    assert r.headers["location"] == "/admin/payments?e=pay_no_order"
    assert act(site.owner, oid, "credit", reason="x").headers["location"].endswith("?m=pay_credited")
    r = site.owner.post("/admin/payments/p_nope/check", data={"csrf": csrf(site.owner.get("/admin/payments").text)},
                        follow_redirects=False)
    assert r.headers["location"].endswith("e=pay_no_order")


# ---- «Сверить сейчас» ----

def test_reconcile_applies_platega_status_once(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-77")
    site.platega.states["tx-77"] = {"id": "tx-77", "status": "CONFIRMED", "payload": oid,
                                    "paymentDetails": {"amount": 765, "currency": "RUB"}}
    r = act(site.owner, oid, "check")
    assert r.headers["location"] == f"/admin/payments/{oid}?m=pay_out_paid"
    assert payments.get(con, oid).status == "paid" and sub_count(con, bob) == 1 and subs.effective(con, bob) is not None
    assert site.platega.asked == ["tx-77"] and site.app.state.notices == [(oid, "paid")]
    # повторное нажатие: касса отвечает то же, второй подписки нет
    assert act(site.owner, oid, "check").headers["location"].endswith("?m=pay_out_noop")
    assert sub_count(con, bob) == 1 and site.app.state.notices == [(oid, "paid")]
    rows = audit_rows(con, "pay_reconcile")
    assert [r["target"] for r in rows] == [oid, oid] and '"outcome": "paid"' in rows[0]["detail"]
    assert kv_get(con, pay.LAST_CHECK_KEY)


def test_reconcile_amount_mismatch_is_marked_not_paid(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-77")
    site.platega.states["tx-77"] = {"id": "tx-77", "status": "CONFIRMED", "payload": oid,
                                    "paymentDetails": {"amount": 10, "currency": "RUB"}}
    assert act(site.owner, oid, "check").headers["location"].endswith("?m=pay_out_mismatch")
    assert payments.get(con, oid).status == "mismatch" and sub_count(con, bob) == 0


def test_reconcile_canceled_and_platega_down(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-77")
    site.platega.fail = True
    assert act(site.owner, oid, "check").headers["location"].endswith("e=pay_no_answer")
    assert payments.get(con, oid).status == "pending"
    assert audit_rows(con, "pay_reconcile")[0]["detail"].count("no_answer") == 1
    site.platega.fail = False
    site.platega.states["tx-77"] = {"id": "tx-77", "status": "CANCELED", "payload": oid}
    assert act(site.owner, oid, "check").headers["location"].endswith("?m=pay_out_canceled")
    assert payments.get(con, oid).status == "canceled" and sub_count(con, bob) == 0


def test_reconcile_without_provider_id_or_keys(site, con):
    bob = add_user(con, "bob")
    bare = add_order(con, bob, "created", provider=None)
    assert act(site.owner, bare, "check").headers["location"].endswith("e=pay_no_provider")
    oid = add_order(con, bob, "pending")
    site.app.state.platega = None
    assert act(site.owner, oid, "check").headers["location"].endswith("e=pay_off")


# ---- «Зачесть вручную» ----

def test_credit_needs_reason(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending")
    for reason in ("", "   "):
        assert act(site.owner, oid, "credit", reason=reason).headers["location"].endswith("e=pay_need_reason")
    assert act(site.owner, oid, "credit", reason="я" * 301).headers["location"].endswith("e=pay_reason_long")
    assert payments.get(con, oid).status == "pending" and sub_count(con, bob) == 0 and not audit_rows(con, "pay_credit")


def test_credit_grants_once_and_repeat_does_not(site, con):
    ref = add_user(con, "alice")
    bob = add_user(con, "bob")
    con.execute("UPDATE users SET referred_by = ? WHERE id = ?", (ref, bob))
    oid = add_order(con, bob, "pending")
    r = act(site.owner, oid, "credit", reason="оплатил, вебхук потерялся (ticket 42)")
    assert r.headers["location"] == f"/admin/payments/{oid}?m=pay_credited"
    order = payments.get(con, oid)
    assert order.status == "paid" and order.sub_id and sub_count(con, bob) == 1
    assert payments.balance(con, ref) == 153          # рефералка — одна, как у обычной оплаты
    for _ in range(2):
        assert act(site.owner, oid, "credit", reason="ещё раз").headers["location"].endswith("e=pay_already")
    assert sub_count(con, bob) == 1 and payments.balance(con, ref) == 153
    rows = audit_rows(con, "pay_credit")
    assert len(rows) == 1 and rows[0]["target"] == oid and "ticket 42" in rows[0]["detail"] and rows[0]["admin"] == "folzy"
    assert site.app.state.notices == [(oid, "paid")]


def test_credit_after_cancel_and_for_failed_but_not_for_refund_or_deleted_user(site, con):
    bob = add_user(con, "bob")
    for status in ("canceled", "failed", "created"):
        oid = add_order(con, bob, status)
        assert act(site.owner, oid, "credit", reason="по выписке").headers["location"].endswith("m=pay_credited"), status
    for status in ("refunded", "chargeback", "mismatch"):
        oid = add_order(con, bob, status)
        assert act(site.owner, oid, "credit", reason="x").headers["location"].endswith("e=pay_not_creditable"), status
        assert payments.get(con, oid).status == status
    gone = add_order(con, None, "pending")
    assert act(site.owner, gone, "credit", reason="x").headers["location"].endswith("e=pay_no_user")
    assert payments.get(con, gone).status == "pending" and sub_count(con, bob) == 3


def test_credit_then_reconcile_does_not_double(site, con):
    """Зачли вручную, потом касса всё же прислала подтверждение: подписка одна."""
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-9")
    act(site.owner, oid, "credit", reason="выписка")
    site.platega.states["tx-9"] = {"id": "tx-9", "status": "CONFIRMED", "payload": oid,
                                   "paymentDetails": {"amount": 765, "currency": "RUB"}}
    act(site.owner, oid, "check")
    assert sub_count(con, bob) == 1 and payments.get(con, oid).status == "paid"


# ---- «Закрыть как неудачный» ----

def test_close_as_failed(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-5")
    r = act(site.owner, oid, "close", reason="человек передумал")
    assert r.headers["location"] == f"/admin/payments/{oid}?m=pay_closed"
    assert payments.get(con, oid).status == "canceled" and sub_count(con, bob) == 0
    row = audit_rows(con, "pay_close")[0]
    assert row["target"] == oid and "человек передумал" in row["detail"]
    assert act(site.owner, oid, "close").headers["location"].endswith("e=pay_not_closable")
    assert len(audit_rows(con, "pay_close")) == 1
    # деньги всё же пришли — касса подтвердила: заказ зачтётся, платёж не теряется
    site.platega.states["tx-5"] = {"id": "tx-5", "status": "CONFIRMED", "payload": oid,
                                   "paymentDetails": {"amount": 765, "currency": "RUB"}}
    act(site.owner, oid, "check")
    assert payments.get(con, oid).status == "paid" and sub_count(con, bob) == 1


def test_cannot_close_paid_order(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "paid")
    assert act(site.owner, oid, "close").headers["location"].endswith("e=pay_not_closable")
    assert payments.get(con, oid).status == "paid" and not audit_rows(con, "pay_close")


# ---- карточка ----

def test_card_shows_timeline_user_and_buttons(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-abc", created=now_ms() - 2 * HOUR)
    con.execute("UPDATE payments SET checked_at = ?, paid_at = ? WHERE id = ?", (now_ms() - HOUR, now_ms(), oid))
    html = site.owner.get(f"/admin/payments/{oid}").text
    assert f"/admin/users/{bob}" in html and "tx-abc" in html and "СБП" in html and "765 ₽" in html
    for label in ("Создан", "Последняя сверка с кассой", "Оплачен", "Сверить сейчас", "Зачесть вручную",
                  "Закрыть как неудачный"):
        assert label in html, label
    act(site.owner, oid, "close")
    assert "закрыт как неудачный" in site.owner.get(f"/admin/payments/{oid}").text   # журнал заказа


def test_audit_page_knows_payment_actions(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending")
    act(site.owner, oid, "credit", reason="выписка")
    page = site.owner.get("/admin/audit").text
    assert "Оплата: зачтено вручную" in page


# ---- «Требует внимания» ----

def test_attention_block(site, con):
    bob = add_user(con, "bob")
    now = now_ms()
    stale = add_order(con, bob, "pending", created=now - 2 * HOUR)
    fresh = add_order(con, bob, "pending", created=now - 10 * 60_000)
    mismatch = add_order(con, bob, "mismatch", created=now - 5 * 24 * HOUR)
    disputed = add_order(con, bob, "disputed")
    chargeback = add_order(con, bob, "chargeback")
    quiet = add_order(con, bob, "paid")
    html = site.owner.get("/admin/payments").text
    block = html.split("Все заказы")[0]
    for oid in (stale, mismatch, disputed, chargeback):
        assert oid in block, oid
    assert fresh not in block and quiet not in block
    att = payments_att(con)
    assert (att["stuck"], att["mismatch"], att["disputed"], att["chargeback"], att["total"]) == (1, 1, 1, 1, 4)
    assert "Расхождение суммы" in block and "Споры" in block and "Чарджбеки" in block
    assert "Последняя успешная сверка" in block and "Последний колбэк" in block and "ещё не было" in block


def payments_att(con):
    from sonar.admin import payments as admin_payments
    return admin_payments.attention(con)


def test_attention_empty(site, con):
    add_order(con, add_user(con, "bob"), "paid")
    assert "Всё спокойно" in site.owner.get("/admin/payments").text


def test_attention_shows_last_check_and_callback_marks(site, con):
    kv_set(con, pay.LAST_CHECK_KEY, str(1_700_049_600_000))
    kv_set(con, pay.LAST_CALLBACK_KEY, f"{1_700_049_700_000}:503")
    html = site.owner.get("/admin/payments").text.split("Все заказы")[0]
    assert "15.11.2023" in html and "ответ 503" in html and "ещё не было" not in html


def test_check_order_and_callback_write_marks(site, con):
    """Метки пишет api/pay.py: успешная сверка и каждый колбэк с кодом ответа."""
    client = TestClient(site.app, base_url="http://testserver")
    assert kv_get(con, pay.LAST_CALLBACK_KEY) is None
    assert client.post("/api/pay/platega/callback").status_code == 200
    at, code = kv_get(con, pay.LAST_CALLBACK_KEY).split(":")
    assert abs(int(at) - now_ms()) < 60_000 and code == "200"
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending", provider="tx-1")
    site.platega.states["tx-1"] = {"id": "tx-1", "status": "PENDING", "payload": oid}
    hook = {"id": "tx-1", "status": "CONFIRMED", "payload": oid}
    assert client.post("/api/pay/platega/callback", json=hook).status_code == 503   # касса ещё не подтвердила
    assert kv_get(con, pay.LAST_CALLBACK_KEY).endswith(":503")
    assert kv_get(con, pay.LAST_CHECK_KEY) is None
    site.platega.states["tx-1"]["status"] = "CONFIRMED"
    site.platega.states["tx-1"]["paymentDetails"] = {"amount": 765, "currency": "RUB"}
    assert client.post("/api/pay/platega/callback", json=hook).status_code == 200
    assert kv_get(con, pay.LAST_CALLBACK_KEY).endswith(":200") and payments.get(con, oid).status == "paid"
    kv_set(con, pay.LAST_CHECK_KEY, "0")
    import asyncio
    other = add_order(con, bob, "pending", provider="tx-2")
    site.platega.states["tx-2"] = {"id": "tx-2", "status": "PENDING", "payload": other}
    asyncio.run(pay.check_order(site.app.state, payments.get(con, other)))
    assert int(kv_get(con, pay.LAST_CHECK_KEY)) > 0
    site.platega.fail = True
    kv_set(con, pay.LAST_CHECK_KEY, "0")
    asyncio.run(pay.check_order(site.app.state, payments.get(con, other)))
    assert kv_get(con, pay.LAST_CHECK_KEY) == "0"   # касса не ответила — метка не двигается
