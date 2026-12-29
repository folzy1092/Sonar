"""Кабинет сайта, вкладка «Профиль» (WEB_ACCOUNT Э2, API.md «Сайт: веб-сессии»): профиль и ключ API по cookie `sonar_web`."""
import base64
import json
import re

import pytest
from fastapi.testclient import TestClient

from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 40


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


@pytest.fixture
def cookie(client):
    """Аккаунт `mira` и заголовок с cookie веб-сессии (TestClient по http Secure-cookie обратно не шлёт)."""
    r = client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PHONE})
    assert r.status_code == 200, r.text
    r = client.post("/api/web/login", json={"login": "mira", "password": "secret-pass"}, headers=ORIGIN)
    assert r.status_code == 200, r.text
    return {"Cookie": f"sonar_web={_cookie_value(r)}"}


def _cookie_value(response) -> str:
    return response.headers["set-cookie"].split("sonar_web=", 1)[1].split(";", 1)[0]


def put_setting(con, key, value):
    uid = con.execute("SELECT id FROM users").fetchone()[0]
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                (uid, "setting", key, json.dumps(value)))


def png_url() -> str:
    return "data:image/png;base64," + base64.b64encode(PNG).decode()


def oauth_now(client, key):
    return client.get("/api/oauth/now", headers={"Authorization": f"Bearer {key}"}).status_code


def test_profile_without_key_or_images(client, cookie):
    r = client.get("/api/web/profile", headers=cookie)
    assert r.status_code == 200
    data = r.json()
    assert set(data) == {"user", "banner_url", "api_key", "seats"}
    assert data["user"]["login"] == "mira" and data["user"]["avatar_url"] is None
    assert data["banner_url"] is None and data["api_key"] is None and data["seats"] is None


def test_profile_shows_real_avatar_and_banner_urls(client, con, cookie):
    put_setting(con, "profile.avatar", png_url())
    put_setting(con, "profile.banner", png_url())
    data = client.get("/api/web/profile", headers=cookie).json()
    username = data["user"]["username"]
    assert re.fullmatch(r"https://try-sonar\.ru/api/public/avatars/[A-Za-z0-9_-]{32}", data["user"]["avatar_url"])
    assert data["banner_url"].startswith(f"https://try-sonar.ru/api/public/users/{username}/banner?v=")


def test_header_avatar_uses_only_authenticated_web_session(client, con, cookie):
    put_setting(con, "profile.avatar", png_url())
    assert client.get("/api/web/avatar", headers={"Cookie": "sonar_who=mira"}).status_code == 401
    # Нет доверия к cookie с ником или query: сессия выбирает только собственную картинку.
    headers = {"Cookie": cookie["Cookie"] + "; sonar_who=other"}
    response = client.get("/api/web/avatar?username=other", headers=headers)
    assert response.status_code == 200 and response.content == PNG
    assert response.headers["Cache-Control"] == "no-store"
    assert "Cookie" in response.headers["Vary"].split(", ")
    put_setting(con, "profile.avatar", None)
    assert client.get("/api/web/avatar", headers=cookie).status_code == 404


def _mira_id(con):
    return con.execute("SELECT id FROM users WHERE username = 'mira'").fetchone()["id"]


def test_profile_seats_only_for_own_plan_with_seats(client, con, cookie):
    from sonar import subs
    uid = _mira_id(con)
    subs.grant(con, uid, "ping", 30)                 # Ping мест не раздаёт
    assert client.get("/api/web/profile", headers=cookie).json()["seats"] is None
    subs.grant(con, uid, "pod", 30)
    assert client.get("/api/web/profile", headers=cookie).json()["seats"] == {"used": 0, "total": 2}


def test_profile_seats_count_given_places(client, con, cookie):
    from sonar import subs
    uid = _mira_id(con)
    other = con.execute("SELECT id FROM users WHERE username != 'mira'").fetchone()
    if other is None:
        r = client.post("/api/auth/register", json={"login": "kolya", "password": "secret-pass", "device": {**PHONE, "id": "uuid-2"}})
        assert r.status_code == 200, r.text
        other = con.execute("SELECT id FROM users WHERE username != 'mira'").fetchone()
    subs.grant(con, uid, "echo", 30)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (other["id"], uid, 1))
    assert client.get("/api/web/profile", headers=cookie).json()["seats"] == {"used": 1, "total": 1}


def test_api_key_issue_replace_revoke(client, cookie):
    first = client.post("/api/web/api-key", headers={**ORIGIN, **cookie})
    assert first.status_code == 200
    key = first.json()
    assert set(key) == {"key", "created_at"} and key["created_at"] > 0
    assert client.get("/api/web/profile", headers=cookie).json()["api_key"] == key
    assert oauth_now(client, key["key"]) == 200

    second = client.post("/api/web/api-key", headers={**ORIGIN, **cookie}).json()
    assert second["key"] != key["key"]
    assert oauth_now(client, key["key"]) == 401   # старый ключ не работает
    assert oauth_now(client, second["key"]) == 200
    assert client.get("/api/web/profile", headers=cookie).json()["api_key"] == second

    gone = client.delete("/api/web/api-key", headers={**ORIGIN, **cookie})
    assert gone.status_code == 204 and gone.content == b""
    assert client.get("/api/web/profile", headers=cookie).json()["api_key"] is None
    assert oauth_now(client, second["key"]) == 401
    assert client.delete("/api/web/api-key", headers={**ORIGIN, **cookie}).status_code == 204   # повторный отзыв не ошибка


def test_without_cookie_is_401(client):
    for call in (lambda: client.get("/api/web/profile"),
                 lambda: client.post("/api/web/api-key", headers=ORIGIN),
                 lambda: client.delete("/api/web/api-key", headers=ORIGIN)):
        r = call()
        assert r.status_code == 401 and r.json()["error"]["code"] == "unauthorized"


def test_api_key_needs_site_origin(client, cookie):
    for method in (client.post, client.delete):
        r = method("/api/web/api-key", headers=cookie)
        assert r.status_code == 403 and r.json()["error"]["code"] == "bad_origin"
        r = method("/api/web/api-key", headers={**cookie, "Origin": "https://evil.example"})
        assert r.status_code == 403
    assert client.get("/api/web/profile", headers=cookie).json()["api_key"] is None   # ничего не выпущено


def test_app_token_in_cookie_does_not_open_profile(client):
    token = client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PHONE}).json()["session"]
    r = client.get("/api/web/profile", headers={"Cookie": f"sonar_web={token}"})
    assert r.status_code == 401
