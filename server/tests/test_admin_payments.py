"""Админка «Оплаты» (admin/payments.py): список с фильтрами, карточка, «Требует внимания», действия владельца."""
import itertools
import re
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from sonar import payments, subs, web_sessions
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
    site.platega.states["tx-77"] = {"id": "tx-77", "status": "CONFIRMED", "payload": oid, "paymentMethod": 2,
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
    site.platega.states["tx-77"] = {"id": "tx-77", "status": "CONFIRMED", "payload": oid, "paymentMethod": 2,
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
    site.platega.states["tx-9"] = {"id": "tx-9", "status": "CONFIRMED", "payload": oid, "paymentMethod": 2,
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
    site.platega.states["tx-5"] = {"id": "tx-5", "status": "CONFIRMED", "payload": oid, "paymentMethod": 2,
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
    site.platega.states["tx-1"]["paymentMethod"] = 2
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


@pytest.mark.parametrize("confirm_by", ["callback", "reconcile"])
def test_owner_test_topup_verified_once_without_subscription_or_bonus(site, confirm_by):
    from test_payments import FakePlatega as Checkout

    st, client = site.app.state, site.owner
    st.platega = Checkout()
    st.settings.owner_tg_id = 42
    owner = add_user(site.con, "owner_topup", tg_id=42)
    ref = add_user(site.con, "ref_topup")
    site.con.execute("UPDATE users SET referred_by = ? WHERE id = ?", (ref, owner))
    page = client.get("/admin/payments")
    path = "/api/web/profile/test-topup"
    admin_path = "/admin/payments/test-topup"
    assert "Пополнить на 10 ₽" not in page.text
    assert client.post(admin_path, data={"csrf": csrf(page.text)}).status_code == 405
    assert client.get(path).status_code == 401  # staff is not a site account
    cookies = {"Cookie": f"{web_sessions.COOKIE}={web_sessions.create(site.con, owner, None)}"}
    origin = {"Origin": st.settings.site_url}
    outsider = TestClient(site.app)
    outsider_cookies = {"Cookie": f"{web_sessions.COOKIE}={web_sessions.create(site.con, ref, None)}"}
    assert outsider.get(path, headers=cookies).status_code == 404
    assert outsider.post(path, headers={**cookies, **origin}).status_code == 404
    st.settings.test_topup_enabled = True
    assert outsider.get(path, headers=outsider_cookies).status_code == 404
    assert outsider.post(path, headers={**outsider_cookies, **origin}, json={"user_id": owner}).status_code == 404
    assert outsider.post(path, headers=origin).status_code == 401
    assert outsider.post(path, headers=cookies).status_code == 403
    assert outsider.post(path, headers={**cookies, "Origin": "https://other.invalid"}).status_code == 403
    assert "Пополнить на 10 ₽" not in client.get("/admin/payments").text
    helper = _panel_helper(site)
    assert "Пополнить на 10 ₽" not in helper.get("/admin/payments").text
    public = outsider.post("/api/pay/orders", json={"username": "owner_topup", "plan": "test_topup",
                                                    "period": "1m", "method": 2, "agree": True})
    assert public.status_code == 400
    assert st.platega.created == []
    status = outsider.get(path, headers=cookies)
    assert status.json() == {"enabled": True, "balance": 0, "order_id": None, "amount": None, "status": None, "can_start": True}
    assert status.headers["cache-control"] == "no-store"
    r = outsider.post(path, headers={**cookies, **origin}, json={"amount": 999, "method": 13, "user_id": ref})
    assert r.status_code == 400 and not st.platega.created
    r = outsider.post(path, headers={**cookies, **origin})
    assert r.status_code == 200 and r.json() == {"url": "https://pay.example/tx-1", "amount": 10}
    assert r.headers["cache-control"] == "no-store"
    form = st.platega.created[0]
    assert (form["amount"], form["method"], form["payer"].user_id) == (10, 2, owner)
    assert form["return_url"] == form["failed_url"] == st.settings.site_url + "/account/"
    duplicate = outsider.post(path, headers={**cookies, **origin})
    assert duplicate.status_code == 409 and duplicate.json()["error"]["code"] == "pay_test_exists"
    assert len(st.platega.created) == 1
    oid = form["order_id"]
    assert client.get(f"/api/pay/orders/{oid}").status_code == 404
    assert outsider.get(path, headers=cookies).json() == {
        "enabled": True, "balance": 0, "order_id": oid, "amount": 10, "status": "pending", "can_start": False,
    }
    assert payments.get(site.con, oid).status == "pending"
    assert payments.balance(site.con, owner) == 0
    assert "pay_not_creditable" in act(client, oid, "credit", reason="Не подтверждено кассой").headers["location"]

    if confirm_by == "callback":
        st.platega.states["tx-1"]["payload"] = "wrong"
        callback = "/api/pay/platega/callback"
        assert client.post(callback, json={"id": "tx-1", "status": "CONFIRMED"}).status_code == 200
        assert payments.balance(site.con, owner) == 0
        st.platega.states["tx-1"]["payload"] = oid
    st.platega.states["tx-1"]["paymentMethod"] = "CARD"
    st.platega.states["tx-1"]["status"] = "CONFIRMED"
    assert client.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED",
                                                         "paymentMethod": 2}).status_code == 503
    assert payments.balance(site.con, owner) == 0
    st.platega.states["tx-1"]["paymentMethod"] = "SBPQR"
    # Закрытие формы не мешает зачислению созданного заказа.
    st.settings.test_topup_enabled = False
    st.platega.states["tx-1"]["status"] = "CONFIRMED"
    for _ in range(2):
        if confirm_by == "callback":
            assert client.post(callback, json={"id": "tx-1", "status": "CONFIRMED"}).status_code == 200
        else:
            assert act(client, oid, "check").status_code == 303
    assert payments.balance(site.con, owner) == 10
    assert payments.balance(site.con, ref) == 0
    st.settings.test_topup_enabled = True
    assert outsider.get(path, headers=cookies).json() == {
        "enabled": True, "balance": 10, "order_id": oid, "amount": 10, "status": "paid", "can_start": False,
    }
    assert sub_count(site.con, owner) == 0
    assert site.app.state.notices == []
    from sonar.admin.payments import dashboard
    assert dashboard(site.con, 1)["revenue"] == 0
    assert "Тестовое пополнение" in client.get(f"/admin/payments/{oid}").text
    assert [r["delta"] for r in site.con.execute(
        "SELECT delta FROM balance_ledger WHERE payment_id = ?", (oid,))] == [10]
    st.platega.states["tx-1"]["status"] = "CHARGEBACKED"
    for _ in range(2):
        assert client.post("/api/pay/platega/callback",
                           json={"id": "tx-1", "status": "CHARGEBACKED"}).status_code == 200
    assert payments.balance(site.con, owner) == 0
    assert [r["delta"] for r in site.con.execute(
        "SELECT delta FROM balance_ledger WHERE payment_id = ? ORDER BY id", (oid,))] == [10, -10]


def test_owner_profile_topup_poll_is_throttled_and_reconciles_verified_pending(site, monkeypatch):
    from test_payments import FakePlatega as Checkout

    st = site.app.state
    st.platega = Checkout()
    st.settings.owner_tg_id = 42
    st.settings.test_topup_enabled = True
    uid = add_user(site.con, "owner_check", tg_id=42)
    client = TestClient(site.app)
    path = "/api/web/profile/test-topup"
    cookie = {"Cookie": f"{web_sessions.COOKIE}={web_sessions.create(site.con, uid, None)}"}
    headers = {**cookie, "Origin": st.settings.site_url}
    assert client.post(path, headers=headers).status_code == 200
    calls = []
    check = st.platega.status

    async def status(tid):
        calls.append(tid)
        return await check(tid)

    monkeypatch.setattr(st.platega, "status", status)
    oid = st.platega.created[0]["order_id"]
    assert client.get(path, headers=cookie).json()["status"] == "pending"
    assert calls == []
    site.con.execute("UPDATE payments SET checked_at = 0 WHERE id = ?", (oid,))
    for _ in range(2):
        assert client.get(path, headers=cookie).json()["balance"] == 0
    assert calls == ["tx-1"]
    st.platega.states["tx-1"].update(status="CONFIRMED", paymentMethod="SBPQR")
    site.con.execute("UPDATE payments SET checked_at = 0 WHERE id = ?", (oid,))
    for _ in range(2):
        assert client.get(path, headers=cookie).json() == {
            "enabled": True, "balance": 10, "order_id": oid, "amount": 10, "status": "paid", "can_start": False,
        }
    assert calls == ["tx-1", "tx-1"]
    assert site.con.execute("SELECT COUNT(*) FROM balance_ledger WHERE payment_id = ?", (oid,)).fetchone()[0] == 1
    site.con.execute("UPDATE users SET tg_id = NULL WHERE id = ?", (uid,))
    assert client.get(path, headers=cookie).status_code == 404
    assert client.post(path, headers=headers).status_code == 404


@pytest.mark.parametrize(("amount", "currency"), [(9.99, "RUB"), (10.01, "RUB"), (10, None), (10, "USD")])
def test_owner_test_topup_requires_exact_rubles_from_provider(site, amount, currency):
    owner = add_user(site.con, "owner_mismatch")
    order = payments.create_test_topup(site.con, owner)
    payments.attach(site.con, order.id, "topup_tx")
    assert payments.apply(site.con, order.id, "CONFIRMED", amount, currency, verified_provider=True) == "mismatch"
    assert payments.balance(site.con, owner) == 0

def test_topup_money_can_pay_for_deep_without_bonus_reset_or_double_reversal(site):
    from test_payments import add_user as make_user
    from sonar.admin.payments import PayAdminError, adjust_balance

    con, client = site.con, site.owner
    owner = make_user(con, "walletuser", token="wallet-test-session")
    auth = {"Authorization": "Bearer wallet-test-session"}
    order = payments.create_test_topup(con, owner)
    payments.attach(con, order.id, "tx-balance")
    assert payments.apply(con, order.id, "CONFIRMED", 10, "RUB") == "noop"
    assert payments.apply(con, order.id, "CONFIRMED", "10.00", "RUB", verified_provider=True) == "paid"
    assert client.get("/api/me/subscription", headers=auth).json()["balance"] == 10
    def purchase():
        return client.post("/api/me/subscription/balance", headers=auth, json={"plan": "ping", "period": "1m"})
    assert purchase().status_code == 402 and sub_count(con, owner) == 0
    assert adjust_balance(con, "owner", owner, "+5", "Бонус для проверки") == "bal_done"
    with pytest.raises(PayAdminError, match="bal_negative"):
        adjust_balance(con, "owner", owner, "-6", "Попытка списать внесенные деньги")
    assert payments.reset_balance(con, owner) == 5
    assert payments.balance(con, owner) == 10
    adjust_balance(con, "owner", owner, "+140", "Бонусы к покупке")
    r = purchase()
    assert r.status_code == 200 and r.json()["balance"] == 0 and r.json()["deep"]
    assert sub_count(con, owner) == 1
    assert payments.wallet_parts(con, owner) == (0, 0)
    assert purchase().status_code == 402
    for status in ("REFUNDED", "REFUNDED", "CHARGEBACKED", "CONFIRMED"):
        payments.apply(con, order.id, status, 10, "RUB", verified_provider=True)
    assert payments.wallet_parts(con, owner) == (0, -10)
    assert client.get("/api/me/subscription", headers=auth).json()["balance"] == -10
    assert payments.reset_balance(con, owner) == 0
    assert con.execute("SELECT COUNT(*) FROM balance_ledger WHERE payment_id=? AND reason='topup_test_back'", (order.id,)).fetchone()[0] == 1
    adjust_balance(con, "owner", owner, "+5", "Часть долга")
    assert payments.balance(con, owner) == -5
    adjust_balance(con, "owner", owner, "+145", "Недостаточно с учетом возврата")
    assert purchase().status_code == 402
    assert sub_count(con, owner) == 1


@pytest.mark.parametrize("dispute_first", [False, True])
def test_topup_signed_duplicate_cannot_release_dispute_and_partial_is_not_full_debit(site, dispute_first):
    from test_payments import FakePlatega as Checkout, HOOK
    from sonar.admin.payments import attention

    con, client = site.con, site.owner
    site.app.state.platega = Checkout()
    owner = add_user(con, "wallet_dispute")
    order = payments.create_test_topup(con, owner)
    payments.attach(con, order.id, "tx")
    tx = {"id": "tx", "paymentMethod": "SBPQR", "payload": order.id, "status": "CONFIRMED", "paymentDetails": {"amount": 10, "currency": "RUB"}}
    site.app.state.platega.states["tx"] = tx
    def callback(status, signed=True, **extra):
        data = {"id": "tx", "payload": order.id, "amount": 10, "currency": "RUB", "paymentMethod": 2,
                "status": status, **extra}
        r = client.post("/api/pay/platega/callback", json=data, headers=HOOK if signed else {})
        assert r.status_code == 200, r.text
    if not dispute_first:
        callback("CONFIRMED")
        assert payments.balance(con, owner) == 10
    callback("DISPUTED")
    assert payments.balance(con, owner) == 0
    callback("CONFIRMED", signed=False)
    callback("PENDING", signed=True)
    assert payments.get(con, order.id).status == "disputed"
    tx["paymentDetails"]["amount"] = 10.01
    callback("CONFIRMED")
    assert payments.get(con, order.id).status == "disputed" and payments.balance(con, owner) == 0
    tx["paymentDetails"]["amount"] = 10
    callback("CONFIRMED")  # дословная поздняя копия первоначального подписанного callback
    assert payments.get(con, order.id).status == "disputed" and payments.balance(con, owner) == 0
    assert act(client, order.id, "check").status_code == 303
    assert payments.get(con, order.id).status == "disputed" and payments.balance(con, owner) == 0
    # Документированный GET не содержит refundStatus, итог операции приходит подписанным callback.
    for _ in range(2):
        callback("PARTIALLY_REFUNDED", refundStatus="Succeeded", refundId="r1")
    callback("CONFIRMED")  # paymentDetails.amount = 10 — это исходная сумма, не остаток
    assert payments.get(con, order.id).status == "partial_review" and payments.balance(con, owner) == 0
    assert attention(con)["partial_review"] == 1
    assert con.execute("SELECT COUNT(*) FROM balance_ledger WHERE payment_id=?", (order.id,)).fetchone()[0] == int(not dispute_first)
    tx["status"] = "CHARGEBACKED"
    callback("CHARGEBACKED")
    callback("CHARGEBACKED")
    assert payments.get(con, order.id).status == "chargeback" and payments.balance(con, owner) == 0
    assert [r[0] for r in con.execute("SELECT delta FROM balance_ledger WHERE payment_id=? ORDER BY id", (order.id,))] == ([] if dispute_first else [10, -10])


def test_topup_exact_provider_json_not_binary_float(site):
    from sonar.platega import _STATUS_JSON

    owner = add_user(site.con, "precise")
    order = payments.create_test_topup(site.con, owner)
    payments.attach(site.con, order.id, "tx-precise")
    raw = _STATUS_JSON('{"amount": 9.999999999999999999, "currency": "RUB"}')
    assert payments.apply(site.con, order.id, "CONFIRMED", **raw, verified_provider=True) == "mismatch"
    assert payments.balance(site.con, owner) == 0


def test_terminal_topup_mismatch_admin_reconcile_does_not_report_success(site):
    st = site.app.state
    owner = add_user(site.con, "owner_reconcile_terminal")
    order = payments.create_test_topup(site.con, owner)
    payments.attach(site.con, order.id, "topup-real-id")
    assert payments.apply(site.con, order.id, "CONFIRMED", "10.10", "RUB", verified_provider=True) == "mismatch"
    st.platega.states["topup-real-id"] = {"id": "topup-real-id", "payload": order.id, "status": "CONFIRMED",
                                         "paymentDetails": {"amount": "10.10", "currency": "RUB"},
                                         "paymentMethod": "SBPQR"}
    result = act(site.owner, order.id, "check")
    assert result.headers["location"].endswith("?m=pay_out_topup_mismatch")
    assert "деньги не зачислены" in site.owner.get(result.headers["location"]).text
    assert payments.get(site.con, order.id).status == "mismatch" and payments.balance(site.con, owner) == 0

def test_owner_can_close_reviewed_mismatch_and_start_distinct_topup(site):
    from test_payments import FakePlatega as Checkout

    st, client = site.app.state, site.owner
    st.platega = Checkout()
    st.settings.owner_tg_id = 42
    st.settings.test_topup_enabled = True
    owner = add_user(site.con, "owner_review_topup", tg_id=42)
    browser = TestClient(site.app)
    headers = {"Cookie": f"{web_sessions.COOKIE}={web_sessions.create(site.con, owner, None)}",
               "Origin": st.settings.site_url}
    path = "/api/web/profile/test-topup"
    assert browser.post(path, headers=headers).status_code == 200
    old = st.platega.created[0]["order_id"]
    assert payments.apply(site.con, old, "CONFIRMED", "10.10", "RUB", verified_provider=True) == "mismatch"
    assert browser.get(path, headers=headers).json()["can_start"] is False
    assert browser.post(path, headers=headers).status_code == 409
    card = f"/admin/payments/{old}"
    action = card + "/close-test-review"
    assert "Закрыть сверку без зачисления" in client.get(card).text
    helper = _panel_helper(site)
    assert "Закрыть сверку без зачисления" not in helper.get(card).text
    form = {"csrf": csrf(client.get(card).text), "reason": "Сверено в кассе", "confirm": "1"}
    assert helper.post(action, data=form, follow_redirects=False).status_code in (303, 403)
    assert "csrf" in client.post(action, data={**form, "csrf": ""}, follow_redirects=False).headers["location"]
    assert "pay_no_confirm" in client.post(action, data={**form, "confirm": ""}, follow_redirects=False).headers["location"]
    assert "pay_test_need_reason" in client.post(action, data={**form, "reason": ""}, follow_redirects=False).headers["location"]
    assert "pay_test_reviewed" in client.post(action, data=form, follow_redirects=False).headers["location"]
    assert "pay_test_not_reviewable" in client.post(action, data=form, follow_redirects=False).headers["location"]
    rows = site.con.execute("SELECT admin, detail FROM admin_audit WHERE action = 'pay_test_review' AND target = ?",
                            (old,)).fetchall()
    assert len(rows) == 1 and rows[0]["admin"] and "Сверено в кассе" in rows[0]["detail"]
    assert len(st.platega.created) == 1
    from sonar.admin import payments as admin_pay
    assert admin_pay.attention(site.con)["mismatch"] == 0
    assert "Сверено без зачисления" in client.get(card).text
    assert browser.get(path, headers=headers).json() == {
        "enabled": True, "balance": 0, "order_id": old, "amount": 10, "status": "test_reviewed", "can_start": True,
    }
    st.platega.states["tx-1"].update(status="CONFIRMED", paymentMethod="SBPQR")
    late = browser.post("/api/pay/platega/callback", json={"id": "tx-1", "status": "CONFIRMED"})
    assert late.status_code == 200 and late.json() == {"ok": True}
    assert browser.get(path, headers=headers).json()["status"] == "test_reviewed"
    assert browser.post(path, headers=headers).status_code == 200
    new = st.platega.created[1]["order_id"]
    assert new != old and browser.get(path, headers=headers).json()["order_id"] == new
    assert browser.post(path, headers=headers).status_code == 409
    for status in ("CONFIRMED", "PARTIALLY_REFUNDED", "REFUNDED", "CHARGEBACKED"):
        assert payments.apply(site.con, old, status, "10.00", "RUB", verified_provider=True) == "noop"
    assert payments.get(site.con, old).status == "mismatch"
    assert payments.balance(site.con, owner) == 0
    assert payments.apply(site.con, new, "CONFIRMED", "10.00", "RUB", verified_provider=True) == "paid"
    assert payments.apply(site.con, new, "REFUNDED", "10.00", "RUB", verified_provider=True) == "refunded"
    assert browser.post(path, headers=headers).status_code == 409

def test_test_topup_concurrent_creators_leave_one_order(tmp_path):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier
    from sonar.db import connect

    db_file = tmp_path / "topup.sqlite"
    con = connect(db_file)
    owner = add_user(con, "owner_parallel_topup")
    gate = Barrier(2)

    def start():
        db = connect(db_file)
        try:
            gate.wait(timeout=5)
            try:
                return payments.create_test_topup(db, owner).status
            except payments.PayError as exc:
                return exc.code
        finally:
            db.close()

    with ThreadPoolExecutor(2) as pool:
        assert sorted(f.result(timeout=10) for f in [pool.submit(start), pool.submit(start)]) == [
            "created", "pay_test_exists",
        ]
    assert con.execute("SELECT COUNT(*) FROM payments WHERE user_id = ?", (owner,)).fetchone()[0] == 1
    con.close()


def test_late_confirmed_and_attach_do_not_revive_closed_test_order(con):
    uid = add_user(con, "closed_wallet")
    order = payments.create_test_topup(con, uid)
    payments.attach(con, order.id, "tx-a")
    assert payments.apply(con, order.id, "CANCELED", 10, "RUB", verified_provider=True) == "canceled"
    assert payments.apply(con, order.id, "CONFIRMED", 10, "RUB", verified_provider=True) == "noop"
    payments.attach(con, order.id, "tx-b")
    stored = payments.get(con, order.id)
    assert (stored.status, stored.provider_id) == ("canceled", "tx-a")
    assert payments.balance(con, uid) == 0


def test_duplicate_attach_does_not_replace_pending_test_transaction(con):
    uid = add_user(con, "bound_wallet")
    order = payments.create_test_topup(con, uid)
    payments.attach(con, order.id, "first")
    payments.attach(con, order.id, "replacement")
    assert payments.get(con, order.id).provider_id == "first"


@pytest.mark.parametrize(("field", "value"), [("amount", 9), ("currency", "USD"), ("method", 13)])
def test_wrong_local_topup_contract_never_credits(con, field, value):
    uid = add_user(con, "wrong_wallet_contract")
    order = payments.create_test_topup(con, uid)
    payments.attach(con, order.id, "tx")
    con.execute(f"UPDATE payments SET {field}=? WHERE id=?", (value, order.id))
    assert payments.apply(con, order.id, "CONFIRMED", 10, "RUB", verified_provider=True) == "mismatch"
    assert payments.balance(con, uid) == 0
    assert con.execute("SELECT COUNT(*) FROM balance_ledger WHERE payment_id=?", (order.id,)).fetchone()[0] == 0


def test_stale_create_response_never_hands_out_checkout_link(site, monkeypatch):
    from test_payments import FakePlatega as Checkout

    st = site.app.state
    st.platega = Checkout()
    st.settings.owner_tg_id, st.settings.test_topup_enabled = 42, True
    uid = add_user(site.con, "stale_create", tg_id=42)
    original_create = st.platega.create

    async def delayed_create(**fields):
        result = await original_create(**fields)
        payments.fail(site.con, fields["order_id"])  # заказ закрыт во время ожидания Platega
        return result

    monkeypatch.setattr(st.platega, "create", delayed_create)
    session = web_sessions.create(site.con, uid, None)
    headers = {"Cookie": f"{web_sessions.COOKIE}={session}", "Origin": st.settings.site_url}
    response = TestClient(site.app).post("/api/web/profile/test-topup", headers=headers)
    assert response.status_code == 409 and "url" not in response.json()
    stored = payments.get(site.con, st.platega.created[0]["order_id"])
    assert stored.status == "failed" and stored.provider_id is None and payments.balance(site.con, uid) == 0


def test_owner_create_receipt_is_observed_only_after_attach(site, caplog):
    from sonar.platega import Platega

    st = site.app.state
    st.settings.owner_tg_id, st.settings.test_topup_enabled = 42, True
    owner = add_user(site.con, "receipt_owner", tg_id=42)
    client = TestClient(site.app)
    cookie = {"Cookie": f"{web_sessions.COOKIE}={web_sessions.create(site.con, owner, None)}"}
    create_client = Platega("fixture-merchant", "fixture-key", "https://cashier.invalid")

    async def create_stub(method, path, body, *, observe_json=False):
        assert observe_json is True
        assert body["paymentDetails"] == {"amount": 10, "currency": "RUB"}
        return {"transactionId":"fake-private-id", "redirect":"https://cashier.invalid/private-link",
                "paymentDetails":"10.10 RUB", "comission":"0.80", "comissionType":0,
                "customer":"secret-customer-name"}

    st.platega = create_client
    create_client._call = create_stub
    caplog.set_level("INFO", logger="sonar.pay_notify")
    response = client.post("/api/web/profile/test-topup", headers={**cookie, "Origin": st.settings.site_url})
    assert response.status_code == 200 and response.json() == {"url":"https://cashier.invalid/private-link", "amount":10}
    log = next(r.message for r in caplog.records if "receipt_source=create" in r.message)
    assert "observed_at_ms=" in log and "nominal=10 RUB" in log
    assert "amount=10.10 amount_type=string currency=RUB commission=0.80 commission_type=0" in log
    for private in ("secret-customer-name", "fake-private-id", "private-link", "fixture-key", "fixture-merchant"):
        assert private not in log
    assert payments.balance(site.con, owner) == 0


@pytest.mark.parametrize("data", [
    {"paymentDetails": "10.10 RUB\nprivate", "comission": ["secret"], "comissionType": "ROOM private"},
    {"paymentDetails": {"amount":{"x":"secret"}, "currency":"SECRET"}},
    {"paymentDetails": {"amount": True, "currency":["secret"]}, "comission": float("inf")},
    {"paymentDetails": {"amount":"1e99999", "currency":"RUB"}, "comissionType": True},
])
def test_malformed_receipt_does_not_log_untrusted_strings(data):
    from sonar.platega_observation import ReceiptFields

    receipt = ReceiptFields.from_data(data, "create")
    assert receipt.amount == "—" and receipt.commission == "—" and receipt.commission_type == "—"
    assert "secret" not in repr(receipt).lower() and "private" not in repr(receipt).lower()


def test_receipt_decimal_parser_is_bounded_and_precise():
    from sonar.platega_observation import loads_receipt
    from decimal import Decimal
    observed = loads_receipt('{"amount":10.000000000000000001,"commission":1e999999999999999999999999,"unused":1e' + '9'*200 + '}')
    assert observed == {"amount": Decimal("10.000000000000000001"), "commission": None, "unused": None}


@pytest.mark.parametrize("amount", [10, 37])
def test_reconcile_requires_get_method_for_legacy_and_variable_topups(site, con, amount):
    uid = add_user(con, "bob")
    order = payments.create_test_topup(con, uid, amount)
    assert payments.attach(con, order.id, "tx-method")
    assert (payments.quote_for(con, order.id) is None) == (amount == 10)
    site.platega.states["tx-method"] = {
        "id": "tx-method", "status": "CONFIRMED", "payload": order.id, "paymentMethod": "CARD",
        "paymentDetails": {"amount": amount, "currency": "RUB"},
    }
    response = act(site.owner, order.id, "check")
    assert response.headers["location"].endswith("?m=pay_out_method_unverified")
    assert "Касса не подтвердила способ оплаты заказа" in site.owner.get(response.headers["location"]).text
    assert payments.get(con, order.id).status == "pending" and payments.balance(con, uid) == 0
    site.platega.states["tx-method"]["paymentMethod"] = "SBPQR"
    assert act(site.owner, order.id, "check").headers["location"].endswith("?m=pay_out_topup_paid")
    assert payments.balance(con, uid) == amount


def test_reconcile_does_not_assign_a_method_to_legacy_order(site, con):
    uid = add_user(con, "bob")
    oid = add_order(con, uid, "canceled", provider="tx-old", method=None)
    site.platega.states["tx-old"] = {
        "id": "tx-old", "status": "CONFIRMED", "payload": oid, "paymentMethod": "SBPQR",
        "paymentDetails": {"amount": 765, "currency": "RUB"},
    }
    assert act(site.owner, oid, "check").headers["location"].endswith("?m=pay_out_method_unverified")
    assert payments.get(con, oid).status == "canceled" and sub_count(con, uid) == 0
