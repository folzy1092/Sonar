"""Owner-only gift actions; no Telegram or payment-provider traffic."""
from datetime import datetime, timezone
import re

import pytest
from fastapi.testclient import TestClient

from sonar import gift_campaigns, staff
from sonar.admin.auth import AdminAuth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

BASE = "/admin/gift-campaigns"
PASS = "fixture-password-117"
ORIGIN = {"Origin": "http://testserver"}


def csrf(page):
    return re.search(r'name="csrf" value="([^"]+)"', page.text).group(1)


def sign_in(client, login="folzy"):
    page = client.get("/admin/login")
    assert client.post("/admin/login", data={"login": login, "password": PASS, "csrf": csrf(page)},
                       follow_redirects=False).status_code == 303


@pytest.fixture
def owner(con, tmp_path):
    auth = AdminAuth(con)
    auth.ensure_factory()
    auth.set_password("folzy", PASS)
    client = TestClient(create_app(con, Settings(data_dir=tmp_path)))
    sign_in(client)
    return client


def form(**override):
    return {**dict(title="Synthetic campaign", days="30", starts_at="2026-01-01T10:00",
                   ends_at="2030-01-01T00:00", audience="all"), **override}


def submit(client, path, data, *, origin=ORIGIN, token=None):
    if token is None:
        token = csrf(client.get(BASE))
    return client.post(path, data={**data, "csrf": token}, headers=origin, follow_redirects=False)


def create(client, **override):
    r = submit(client, BASE + "/new", form(**override))
    assert r.status_code == 303, r.text
    return r.headers["location"].split("?")[0]


def create_user(con, number):
    user_id = f"u_giftfixture_{number}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (user_id, number, f"fixture{number}", f"fixture{number}", "Synthetic User", now_ms()))
    return user_id


def test_new_year_preset_read_only_moscow(owner, con):
    page = owner.get(BASE)
    assert page.status_code == 200 and "Подарочные акции" in page.text
    assert page.headers["referrer-policy"] == "same-origin"
    preset = owner.get(BASE + "/new?preset=new-year-2027")
    assert preset.status_code == 200
    assert 'name="preset" value="new-year-2027"' in preset.text
    assert 'value="Sonar New Year 2027"' in preset.text
    assert 'value="2027-01-11T00:00"' in preset.text
    assert not gift_campaigns.list_campaigns(con)
    path = create(owner, title="Sonar New Year 2027", preset="new-year-2027", status="active")
    c = gift_campaigns.list_campaigns(con)[0]
    assert c["status"] == "draft"
    assert c["starts_at"] == int(datetime(2026, 1, 1, 7, tzinfo=timezone.utc).timestamp() * 1000)
    assert "Подтверждаю выдачу" in owner.get(path).text
    assert submit(owner, BASE + "/new", form(preset="new-year-2027", title="Renamed preset")).status_code == 400
    assert len(gift_campaigns.list_campaigns(con)) == 1


def test_activation_requires_confirmation_count_and_post(owner, con):
    path = create(owner)
    ident = gift_campaigns.list_campaigns(con)[0]["id"]
    create_user(con, 100)
    assert owner.get(path + "/activate", follow_redirects=False).status_code == 405
    assert gift_campaigns.get_campaign(con, ident)["status"] == "draft"
    for payload in ({}, {"confirm": "1"}, {"confirm": "1", "eligible_count": "0"}):
        assert submit(owner, path + "/activate", payload).status_code == 400
        assert gift_campaigns.get_campaign(con, ident)["status"] == "draft"
    count = gift_campaigns.preview(con, ident)["eligible_count"]
    assert submit(owner, path + "/activate", {"confirm": "1", "eligible_count": str(count)}).status_code == 303
    assert gift_campaigns.get_campaign(con, ident)["status"] == "active"
    assert submit(owner, path + "/stop", {}).status_code == 400
    assert gift_campaigns.get_campaign(con, ident)["status"] == "active"
    assert submit(owner, path + "/stop", {"confirm": "1"}).status_code == 303
    assert gift_campaigns.get_campaign(con, ident)["status"] == "stopped"
    assert submit(owner, path + "/activate", {"confirm": "1", "eligible_count": str(count)}).status_code == 400


def test_unauthorized_and_csrf_no_write(owner, con):
    path = create(owner)
    app = owner.app
    uid = create_user(con, 101)
    auth = AdminAuth(con)
    user = con.execute("SELECT * FROM users WHERE id=?", (uid,)).fetchone()
    staff.grant(con, auth, "folzy", user, staff.PERMS, None)
    auth.set_password("fixture101", PASS)
    helper = TestClient(app)
    sign_in(helper, "fixture101")
    for p in (BASE, BASE + "/new", path):
        assert helper.get(p, follow_redirects=False).status_code == 403
        assert TestClient(app).get(p, follow_redirects=False).status_code == 303
    assert "Подарочные акции</a>" not in helper.get("/admin/").text
    helper_token = csrf(helper.get("/admin/"))
    assert submit(helper, BASE + "/new", form(), token=helper_token).status_code == 403
    for target in (BASE + "/new", path + "/activate", path + "/stop"):
        assert submit(owner, target, {**form(), "confirm": "1"}, origin={}).status_code == 403
        assert submit(owner, target, {**form(), "confirm": "1"}, origin={"Origin": "https://evil.invalid"}).status_code == 403
        assert submit(owner, target, {**form(), "confirm": "1"}, token="bad").status_code == 403
    assert len(gift_campaigns.list_campaigns(con)) == 1
    assert gift_campaigns.list_campaigns(con)[0]["status"] == "draft"


@pytest.mark.parametrize("override", [
    {"days": "-1"}, {"days": "0"}, {"days": "1.5"}, {"days": "999999999"},
    {"starts_at": "2026-1-01T00:00"}, {"ends_at": "2025-01-01T00:00"},
    {"audience": "unknown"}, {"title": ""}, {"starts_at": "2031-01-01T00:00"},
])
def test_bad_inputs_do_not_create(owner, con, override):
    r = submit(owner, BASE + "/new", form(**override))
    assert r.status_code == 400, r.text
    assert not gift_campaigns.list_campaigns(con)


def test_invalid_title_escaped(owner, con):
    r = submit(owner, BASE + "/new", form(title="<script>alert(1)</script>", days="0"))
    assert r.status_code == 400
    assert "<script>alert(1)</script>" not in r.text and "&lt;script&gt;" in r.text


def test_journal_paginates_and_user_history_source(owner, con):
    # Synthetic local rows only; no linked Telegram, so no notification is sent.
    users = [create_user(con, n) for n in range(1000, 1052)]
    path = create(owner)
    ident = gift_campaigns.list_campaigns(con)[0]["id"]
    count = gift_campaigns.preview(con, ident)["eligible_count"]
    assert submit(owner, path + "/activate", {"confirm": "1", "eligible_count": str(count)}).status_code == 303
    detail = owner.get(path)
    assert detail.status_code == 200 and "Страница 1 из 2" in detail.text and "Далее" in detail.text
    second = owner.get(path + "?page=2")
    assert second.status_code == 200 and "Страница 2 из 2" in second.text and "Не требуется" in second.text
    assert owner.get(path + "?page=9999999999").status_code == 200
    user = owner.get("/admin/users/" + users[0])
    assert user.status_code == 200 and "подарочная акция" in user.text
    assert submit(owner, path + "/stop", {"confirm": "1"}).status_code == 303
    assert gift_campaigns.get_campaign(con, ident)["grant_count"] == 52
    assert owner.get(path).status_code == 200


def test_new_year_boundary_msk():
    from sonar.admin.gift_admin import parse_date
    assert parse_date("2027-01-11T00:00") == int(datetime(2027, 1, 10, 21, tzinfo=timezone.utc).timestamp() * 1000)
