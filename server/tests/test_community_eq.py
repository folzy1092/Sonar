"""Публикации EQ через реальный HTTP-контракт на изолированной тестовой базе."""
import json

import pytest
from fastapi.testclient import TestClient

from sonar import community_eq
from sonar.api import auth as api_auth
from sonar.api import community as api_community
from sonar.config import Settings
from sonar.web import create_app

PATH = "/api/community/eq-presets"
GAINS = [-12, 12, 2.5] + [0] * 9


@pytest.fixture
def app(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    return create_app(con, Settings(data_dir=tmp_path))


@pytest.fixture
def client(app):
    return TestClient(app, base_url="http://testserver")


def account(client, name):
    response = client.post("/api/auth/register", json={"login": name, "password": "secret-pass",
                                                        "device": {"id": name, "name": name, "platform": "windows"}})
    assert response.status_code in (200, 201), response.text
    return {"Authorization": f"Bearer {response.json()['session']}"}


def uid(con, login):
    return con.execute("SELECT id FROM users WHERE login = ?", (login,)).fetchone()[0]


def create(client, headers, name):
    r = client.post(PATH, headers=headers, json={"name": name, "gains": GAINS})
    assert r.status_code == 201, r.text
    return r.json()


def test_two_free_accounts_publish_read_and_unpublish(client, con):
    a, b = account(client, "first"), account(client, "second")
    con.execute("UPDATE users SET display_name = 'Автор' WHERE login = 'first'")
    assert client.get(PATH).status_code == 401
    assert client.post(PATH, json={"name": "Тепло", "gains": GAINS}).status_code == 401
    assert client.get(PATH, headers=a).json() == {"items": [], "next_before": None}
    first = create(client, a, "  Тепло  ")
    second = create(client, b, "Тепло")
    assert first["id"] != second["id"]
    assert first == {"id": first["id"], "version": 1, "name": "Тепло", "gains": GAINS,
                     "author_display_name": "Автор", "is_mine": True, "created_at": first["created_at"]}
    detail = f"{PATH}/{first['id']}"
    assert client.get(detail).status_code == 401
    assert client.delete(detail).status_code == 401
    response = client.get(detail, headers=b)
    assert response.headers["Cache-Control"] == "no-store"
    assert response.json() == {**first, "is_mine": False}
    assert client.delete(detail, headers=b).status_code == 404
    assert client.get(detail, headers=a).status_code == 200
    removed = client.delete(detail, headers=a)
    assert removed.status_code == 204 and not removed.content
    assert client.get(detail, headers=b).status_code == 404
    assert client.delete(detail, headers=a).status_code == 404
    assert client.get(PATH, headers=b).json()["items"] == [second]
    assert con.execute("SELECT COUNT(*) FROM sync_rows WHERE key LIKE 'audio.eq%'").fetchone()[0] == 0


@pytest.mark.parametrize("data", [
    {"name": " ", "gains": GAINS}, {"name": "а" * 25, "gains": GAINS}, {"name": 42, "gains": GAINS},
    {"name": "  До\nпосле", "gains": GAINS}, {"name": "a\u202eb", "gains": GAINS},
    {"name": "a\u2028b", "gains": GAINS}, {"name": "\ud800", "gains": GAINS},
    {"name": "Тепло", "gains": GAINS[1:]}, {"name": "Тепло", "gains": GAINS + [0]},
    {"name": "Тепло", "gains": [True] + GAINS[1:]}, {"name": "Тепло", "gains": ["0"] + GAINS[1:]},
    {"name": "Тепло", "gains": [12.1] + GAINS[1:]}, {"name": "Тепло", "gains": [float("nan")] + GAINS[1:]},
    {"name": "Тепло", "gains": [float("inf")] + GAINS[1:]}, {"name": "Тепло", "gains": [10**400] + GAINS[1:]},
    {"name": "Тепло", "gains": GAINS, "username": "second"}, {"name": "Тепло"},
])
def test_invalid_preset_keeps_feed_empty(client, data):
    a = account(client, "first")
    r = client.post(PATH, headers={**a, "Content-Type": "application/json"}, content=json.dumps(data))
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_eq_preset"
    assert client.get(PATH, headers=a).json()["items"] == []


def test_malformed_and_oversize_body(client):
    a = account(client, "first")
    for content in ("[", "[]", '{"name":"x","gains":}'):
        r = client.post(PATH, headers=a, content=content)
        assert r.status_code == 400 and r.json()["error"]["code"] == "bad_json"
    assert client.post(PATH, headers=a, json={"name": "a" * 1024, "gains": GAINS}).status_code == 413
    assert client.get(PATH, headers=a).json()["items"] == []


def test_unicode_name(client):
    a = account(client, "first")
    assert create(client, a, "e\u0301")["name"] == "é"
    assert create(client, a, "🌊" * 24)["name"] == "🌊" * 24


def test_keyset_is_stable_across_unpublish_and_tied_timestamps(client, monkeypatch):
    a = account(client, "first")
    monkeypatch.setattr(community_eq, "now_ms", lambda: 1700000000000)
    for name in ("first", "second", "third"):
        create(client, a, name)
    full = client.get(PATH, headers=a).json()["items"]
    assert [i["id"] for i in full] == sorted((i["id"] for i in full), reverse=True)
    f = client.get(PATH, headers=a, params={"limit": 1}).json()
    assert f["items"] == [full[0]]
    assert client.delete(f"{PATH}/{full[0]['id']}", headers=a).status_code == 204
    rest = client.get(PATH, headers=a, params={"before": f["next_before"], "limit": 2}).json()
    assert rest == {"items": full[1:], "next_before": None}
    for q in ({"limit": 0}, {"limit": 51}, {"before": "broken"}, {"before": "9" * 19 + "." + "a" * 32}):
        r = client.get(PATH, headers=a, params=q)
        assert r.status_code == 400, r.text


def test_block_ban_and_account_deletion_hide_publication(client, con):
    a, b = account(client, "first"), account(client, "second")
    owner, viewer = uid(con, "first"), uid(con, "second")
    detail = f"{PATH}/{create(client, a, 'first')['id']}"
    for left, right in ((owner, viewer), (viewer, owner)):
        con.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES (?, ?, 0)", (left, right))
        assert client.get(PATH, headers=b).json()["items"] == []
        assert client.get(detail, headers=b).status_code == 404
        assert client.get(detail, headers=a).status_code == 200
        con.execute("DELETE FROM user_blocks")
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (owner,))
    for attempt in (client.get(PATH, headers=a), client.post(PATH, headers=a, json={"name": "x", "gains": GAINS}),
                    client.delete(detail, headers=a)):
        assert attempt.status_code == 403 and attempt.json()["error"]["code"] == "account_banned"
    assert client.get(detail, headers=b).status_code == 404
    assert client.get(PATH, headers=b).json()["items"] == []
    con.execute("DELETE FROM users WHERE id = ?", (owner,))
    assert con.execute("SELECT COUNT(*) FROM community_eq_presets").fetchone()[0] == 0


def test_account_cap_and_write_rate_limit(client, app, monkeypatch):
    a, b = account(client, "first"), account(client, "second")
    monkeypatch.setattr(community_eq, "USER_CAP", 1)
    item = create(client, a, "first")
    body = {"name": "second", "gains": GAINS}
    assert client.post(PATH, headers=a, json=body).status_code == 409
    assert client.delete(f"{PATH}/{item['id']}", headers=a).status_code == 204
    assert client.post(PATH, headers=a, json=body).status_code == 201
    limiter = app.state.eq_preset_publish_limit
    limiter.limit = 3
    r = client.post(PATH, headers=a, json=body)
    assert r.status_code == 429 and r.headers["Retry-After"] == "60"
    assert client.post(PATH, headers=b, json=body).status_code == 201


def test_session_revoked_while_reading_body_cannot_publish(client, con, monkeypatch):
    a = account(client, "first")
    owner = uid(con, "first")
    read_body = api_community.body

    async def read_then_logout(request):
        data = await read_body(request)
        con.execute("DELETE FROM sessions WHERE user_id = ?", (owner,))
        return data

    monkeypatch.setattr(api_community, "body", read_then_logout)
    r = client.post(PATH, headers=a, json={"name": "first", "gains": GAINS})
    assert r.status_code == 401 and r.json()["error"]["code"] == "unauthorized"
    assert con.execute("SELECT COUNT(*) FROM community_eq_presets").fetchone()[0] == 0
