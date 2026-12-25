"""Owner-only promotion management; all fixtures are synthetic and use in-memory SQLite."""
from datetime import datetime, timezone
import re

import pytest
from fastapi.testclient import TestClient

from sonar import promotions, staff
from sonar.admin.auth import AdminAuth
from sonar.config import Settings
from sonar.db import now_ms, tx
from sonar.web import create_app

PASS = "fixture-password-117"
ORIGIN = {"Origin": "http://testserver"}
BASE = "/admin/promotions"


def csrf(page):
    return re.search(r'name="csrf" value="([^"]+)"', page.text).group(1)


@pytest.fixture
def owner(con, tmp_path):
    auth = AdminAuth(con)
    auth.ensure_factory()
    auth.set_password("folzy", PASS)
    app = create_app(con, Settings(data_dir=tmp_path, promo_method_minimums={2: 5}))
    client = TestClient(app)
    sign_in(client)
    return client


def sign_in(client, login="folzy"):
    page = client.get("/admin/login")
    assert client.post("/admin/login", data={"login": login, "password": PASS, "csrf": csrf(page)},
                       follow_redirects=False).status_code == 303


def form(**overrides):
    # Fixed dates make test independent of local timezone. The fixture is never sent to real payment providers.
    return dict(code="TESTONLY42", label="Synthetic campaign", kind="percent", value="10", min_total="1",
                min_payable="1", total_limit="5", per_user_limit="1", starts_at="2026-01-01T00:00",
                ends_at="2030-01-01T00:00", plans="ping", periods="1m", methods="2", users="", **overrides)


def submit(client, path, data, *, origin=ORIGIN, token=None):
    token = token if token is not None else csrf(client.get(BASE))
    return client.post(path, data={**data, "csrf": token}, headers=origin, follow_redirects=False)


def create(client, **overrides):
    r = submit(client, BASE + "/new", {**form(), **overrides})
    assert r.status_code == 303, r.text
    return r.headers["location"].split("?")[0]


def test_create_draft_list_preview_and_copy(owner, con):
    assert "Выключен" in owner.get(BASE).text
    assert owner.get(BASE).headers["referrer-policy"] == "same-origin"
    assert "Новый черновик" in owner.get(BASE + "/new").text
    path = create(owner, status="active")  # unknown HTTP key cannot activate
    c = promotions.list_campaigns(con)[0]
    assert c["status"] == "draft"
    assert c["starts_at"] == int(datetime(2026, 1, 1, tzinfo=timezone.utc).timestamp() * 1000)
    assert "TESTONLY42" in owner.get(BASE).text
    assert "TESTONLY42" in owner.get(path).text
    found = submit(owner, BASE + "/search", {"q": "TESTONLY42", "status": "draft"})
    assert found.status_code == 200 and "Synthetic campaign" in found.text
    missing = submit(owner, BASE + "/search", {"q": "nonexistent", "status": "draft"})
    assert "Кампаний не найдено" in missing.text
    count = len(promotions.history(con, c["id"]))
    preview = submit(owner, path + "/preview", {"plan": "ping", "period": "1m", "method": "2"})
    assert preview.status_code == 200 and "135 ₽" in preview.text and "150 ₽" in preview.text
    assert len(promotions.history(con, c["id"])) == count
    assert promotions.get_campaign(con, c["id"])["status"] == "draft"
    clone = owner.get(path + "/copy")
    assert clone.status_code == 200 and 'name="code" type="text" autocomplete="off" required minlength="2" maxlength="40" pattern="[A-Za-z0-9_\\-]+" value=""' in clone.text
    assert "Synthetic campaign" in clone.text
    assert "TESTONLY42" not in clone.text


def test_actions_require_confirmation_and_archive_irreversible(owner, con):
    path = create(owner)
    ident = promotions.list_campaigns(con)[0]["id"]
    for action, expected in (("active", "active"), ("paused", "paused"), ("active", "active"), ("archived", "archived")):
        previous = promotions.get_campaign(con, ident)["status"]
        r = submit(owner, path + "/" + action, {})
        assert r.status_code == 400
        assert promotions.get_campaign(con, ident)["status"] == previous
        assert submit(owner, path + "/" + action, {"confirm": "1"}).status_code == 303
        assert promotions.get_campaign(con, ident)["status"] == expected
    assert submit(owner, path + "/active", {"confirm": "1"}).status_code == 400
    assert promotions.get_campaign(con, ident)["status"] == "archived"
    assert len(promotions.history(con, ident)) >= 5
    assert owner.get(path).status_code == 200
    assert not owner.get(path).text.count("Активировать</button>")


def test_bad_origin_and_csrf_no_write(owner, con):
    assert submit(owner, BASE + "/new", form(), origin={"Origin": "https://elsewhere.invalid"}).status_code == 403
    assert submit(owner, BASE + "/new", form(), origin={}).status_code == 403
    assert submit(owner, BASE + "/new", form(), token="bad").status_code == 403
    assert not promotions.list_campaigns(con)
    path = create(owner)
    assert submit(owner, path + "/active", {"confirm": "1"}, origin={"Origin": "null"}).status_code == 403
    assert promotions.list_campaigns(con)[0]["status"] == "draft"


def test_staff_and_unsigned_cannot_view_or_change(owner, con):
    path = create(owner)
    app = owner.app
    uid = "u_promoadmin_staff"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, 100, "promohelper", "promohelper", "Promo helper", now_ms()))
    auth = AdminAuth(con)
    user = con.execute("SELECT * FROM users WHERE id = ?", (uid,)).fetchone()
    staff.grant(con, auth, "folzy", user, staff.PERMS, None)
    auth.set_password("promohelper", PASS)
    helper = TestClient(app)
    sign_in(helper, "promohelper")
    assert "Промокоды</a>" not in helper.get("/admin/").text
    for p in (BASE, BASE + "/new", path, path + "/copy"):
        assert helper.get(p, follow_redirects=False).status_code == 403
        assert TestClient(app).get(p, follow_redirects=False).status_code == 303
    token = csrf(helper.get("/admin/"))
    for p in (BASE + "/new", BASE + "/search", path + "/active", path + "/preview"):
        assert submit(helper, p, {**form(), "confirm": "1"}, token=token).status_code == 403
    assert promotions.list_campaigns(con)[0]["status"] == "draft"


def test_invalid_form_rejected_and_escaped(owner, con):
    payload = {**form(), "label": "<script>alert(1)</script>", "value": "NaN"}
    r = submit(owner, BASE + "/new", payload)
    assert r.status_code == 400 and "<script>alert(1)</script>" not in r.text and "&lt;script&gt;" in r.text
    assert not promotions.list_campaigns(con)


def test_usage_and_audit_render_without_full_order_id(owner, con):
    path = create(owner)
    ident = promotions.list_campaigns(con)[0]["id"]
    promotions.set_status(con, ident, "active", "folzy")
    user_id = "u_promoadmin_usage"
    order_id = "p_synthetic_example_private_12345678"
    now = now_ms()
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (user_id, 101, "promobuyer", "promobuyer", "Synthetic buyer", now))
    q = promotions.quote(con, "TESTONLY42", user_id, "ping", "1m", 2, 150, 5, now)
    with tx(con):
        con.execute("INSERT INTO payments (id,user_id,plan,months,amount,method,status,created_at,updated_at)"
                    " VALUES (?,?,'ping',1,135,2,'created',?,?)", (order_id, user_id, now, now))
        promotions.reserve(con, order_id, "synthetic-request", q, user_id, now)
    assert promotions.set_reservation(con, order_id, "used", now)
    assert promotions.set_reservation(con, order_id, "refunded", now)
    page = owner.get(path).text
    assert "4 из 5" in page and "Возврат" in page and "Код использован" in page
    assert "…12345678" in page and order_id not in page


def unknown_order(con, campaign, code, number, *, review=False):
    from sonar.admin.promo_admin import _selector
    uid, oid = f"u_review_fixture_{number}", f"p_private_review_{number:08d}"
    now = now_ms()
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, number, uid, uid, uid, now))
    q = promotions.quote(con, code, uid, "ping", "1m", 2, 150, 5, now)
    with tx(con):
        con.execute("INSERT INTO payments (id,user_id,plan,months,amount,method,status,created_at,updated_at)"
                    " VALUES (?,?,'ping',1,135,2,'created',?,?)", (oid, uid, now, now))
        promotions.reserve(con, oid, f"synthetic_{number}", q, uid, now)
    if review:
        promotions.set_reservation(con, oid, "review", now)
        con.execute("UPDATE payments SET status='mismatch',provider_id=? WHERE id=?", (f"mock-provider-{number}", oid))
    return oid, _selector(oid)


def test_manual_review_closure_is_owner_confirmed_scoped_and_terminal(owner, con):
    path = create(owner)
    ident = promotions.list_campaigns(con)[0]["id"]
    promotions.set_status(con, ident, "active", "folzy")
    oid, selector = unknown_order(con, ident, "TESTONLY42", 200)
    other, other_selector = unknown_order(con, ident, "TESTONLY42", 201, review=True)
    second_path = create(owner, code="TESTOTHER42")
    page = owner.get(path).text
    assert oid not in page and other not in page
    assert f"…{oid[-8:]}" in page and f"…{other[-8:]}" in page
    assert f"/review/{selector}/link" in page and f"/review/{other_selector}/link" not in page
    action = path + f"/review/{selector}/close"
    for data in ({"confirm": "1"}, {"reason": "checked"}, {"confirm": "1", "reason": "a" * 201}):
        assert submit(owner, action, data).status_code == 400
    checked = {"confirm": "1", "reason": "synthetic bank outcome checked"}
    assert submit(owner, action, checked, origin={"Origin": "null"}).status_code == 403
    assert submit(owner, action, checked, token="invalid").status_code == 403
    assert submit(owner, second_path + f"/review/{selector}/close", checked).status_code == 400
    payment_before = tuple(con.execute("SELECT * FROM payments WHERE id=?", (oid,)).fetchone())
    counts_before = [con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                     for table in ("subscriptions", "balance_ledger", "payments")]
    assert submit(owner, action, checked).status_code == 303
    assert promotions.reservation(con, oid)["state"] == "review_closed"
    assert promotions.reservation(con, other)["state"] == "review"
    assert tuple(con.execute("SELECT * FROM payments WHERE id=?", (oid,)).fetchone()) == payment_before
    assert [con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            for table in ("subscriptions", "balance_ledger", "payments")] == counts_before
    assert submit(owner, action, checked).status_code == 400
    history = promotions.history(con, ident)
    assert sum(h["action"] == "review_closed" for h in history) == 1
    assert "synthetic bank outcome checked" in owner.get(path).text
    assert f"/review/{selector}/close" not in owner.get(path).text
    auth = AdminAuth(con)
    uid = "u_review_helper_fixture"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, 202, "reviewhelper", "reviewhelper", "Review helper", now_ms()))
    staff.grant(con, auth, "folzy", con.execute("SELECT * FROM users WHERE id=?", (uid,)).fetchone(), staff.PERMS, None)
    auth.set_password("reviewhelper", PASS)
    helper = TestClient(owner.app)
    sign_in(helper, "reviewhelper")
    helper_token = csrf(helper.get("/admin/"))
    assert submit(helper, path + f"/review/{other_selector}/close", checked, token=helper_token).status_code == 403
    assert submit(helper, path + f"/review/{other_selector}/link", checked, token=helper_token).status_code == 403
    assert promotions.reservation(con, other)["state"] == "review"


def test_unknown_link_calls_only_verified_helper_and_never_logs_provider_id(owner, con, monkeypatch):
    from sonar import promo_settlement
    path = create(owner)
    ident = promotions.list_campaigns(con)[0]["id"]
    promotions.set_status(con, ident, "active", "folzy")
    oid, selector = unknown_order(con, ident, "TESTONLY42", 300)
    other, other_selector = unknown_order(con, ident, "TESTONLY42", 301, review=True)
    attempts = []
    async def verify(st, order_id, provider_id):
        attempts.append((order_id, provider_id))
        # Fake the domain result without initiating any network request.
        return "noop"
    monkeypatch.setattr(promo_settlement, "reconcile_unknown", verify, raising=False)
    payload = {"confirm": "1", "reason": "fixture exact receipt check", "provider_id": "fixture-provider-hidden-7",
               "amount": "1", "status": "paid"}
    endpoint = path + f"/review/{selector}/link"
    assert submit(owner, endpoint, {**payload, "reason": ""}).status_code == 400
    assert submit(owner, endpoint, {**payload, "provider_id": "https://bad.invalid"}).status_code == 400
    assert submit(owner, path + f"/review/{other_selector}/link", payload).status_code == 400
    assert not attempts
    assert submit(owner, endpoint, payload).status_code == 303
    assert attempts == [(oid, payload["provider_id"])]
    page = owner.get(path).text
    assert "fixture exact receipt check" in page and payload["provider_id"] not in page
    hist = promotions.history(con, ident)
    assert [h["action"] for h in hist[:2]] == ["link_result", "link_check"]
    assert all(payload["provider_id"] not in str(h) for h in hist)
    assert con.execute("SELECT status,amount FROM payments WHERE id=?", (oid,)).fetchone()[:] == ("created", 135)


def test_verified_link_owner_route_with_fake_bank(owner, con):
    path = create(owner)
    ident = promotions.list_campaigns(con)[0]["id"]
    promotions.set_status(con, ident, "active", "folzy")
    oid, selector = unknown_order(con, ident, "TESTONLY42", 400)
    other, _ = unknown_order(con, ident, "TESTONLY42", 401)
    reference = "fixture-provider-verification"
    class Bank:
        calls = []
        reply = None
        async def status(self, value):
            self.calls.append(value)
            return self.reply
    bank = Bank()
    owner.app.state.platega = bank
    payload = {"confirm": "1", "reason": "check receipt against order", "provider_id": reference}
    endpoint = path + f"/review/{selector}/link"
    bank.reply = {"id": reference, "payload": other, "status": "PENDING", "paymentMethod": "SBPQR",
                  "paymentDetails": {"amount": 135, "currency": "RUB"}}
    assert submit(owner, endpoint, payload).headers["location"].endswith("m=promo_link_noop")
    bank.reply = {**bank.reply, "payload": oid, "paymentDetails": {"amount": 134, "currency": "RUB"}}
    assert submit(owner, endpoint, payload).headers["location"].endswith("m=promo_link_noop")
    assert con.execute("SELECT provider_id FROM payments WHERE id=?", (oid,)).fetchone()[0] is None
    bank.reply = {**bank.reply, "paymentMethod": 11, "paymentDetails": {"amount": 135, "currency": "RUB"}}
    assert submit(owner, endpoint, payload).headers["location"].endswith("m=promo_link_noop")
    assert con.execute("SELECT provider_id,status FROM payments WHERE id=?", (oid,)).fetchone()[:] == (None, "created")
    assert promotions.reservation(con, oid)["state"] == "reserved"
    bank.reply["paymentMethod"] = "SBPQR"
    assert submit(owner, endpoint, payload).headers["location"].endswith("m=promo_link_pending")
    assert con.execute("SELECT provider_id,status FROM payments WHERE id=?", (oid,)).fetchone()[:] == (reference, "pending")
    assert con.execute("SELECT provider_id FROM payments WHERE id=?", (other,)).fetchone()[0] is None
    assert submit(owner, endpoint, payload).status_code == 400
    assert bank.calls == [reference] * 4
    assert not con.execute("SELECT 1 FROM subscriptions").fetchone()
    assert not con.execute("SELECT 1 FROM balance_ledger").fetchone()
