"""Этап 8: чарты Sonar и «Продолжить с другого устройства»."""
import json

import pytest
from fastapi.testclient import TestClient

from sonar import charts
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app


@pytest.fixture(autouse=True)
def fresh(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    charts._cache = None


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def h(t):
    return {"Authorization": f"Bearer {t}"}


def reg(client, name, dev):
    return client.post("/api/auth/register" if dev == "pc" else "/api/auth/login",
                       json={"login": name, "password": "secret-pass", "device": {"id": dev, "name": dev.upper(), "platform": "windows" if dev == "pc" else "ios"}}).json()["session"]


def test_elsewhere_only_from_other_device(client):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    state = {"ref": "sc:1", "is_playing": False, "position_ms": 83000, "track": {"ref": "sc:1", "title": "zombie", "artist": "A"}}
    client.put("/api/player/state", headers=h(phone), json=state)
    assert client.get("/api/player/elsewhere", headers=h(phone)).status_code == 204   # своё не предлагаем
    got = client.get("/api/player/elsewhere", headers=h(pc)).json()
    assert got["state"]["position_ms"] == 83000 and got["device"]["platform"] == "ios" and got["device"]["name"] == "PHONE"


def test_charts_columns(client, con):
    pc = reg(client, "mira", "pc")
    uid = con.execute("SELECT id FROM users").fetchone()["id"]
    con.execute("INSERT INTO tracks (ref, title, artist) VALUES ('sc:1', 'zombie', 'A'), ('sc:2', 'old', 'B')")
    now = now_ms()
    for i in range(4):
        con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, 'sc:1', 'A', ?, 1)", (uid, now - i * 1000))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, 'sc:2', 'B', ?, 1)", (uid, now - 10 * 86_400_000))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, 'ext:aa', 'B', ?, 1)", (uid, now))
    c = client.get("/api/charts", headers=h(pc)).json()
    assert [t["ref"] for t in c["week"]] == ["sc:1"]
    assert c["week"][0]["listeners"] == 1 and c["week"][0]["plays"] == 4
    assert [t["ref"] for t in c["rising"]] == ["sc:1"]
    assert [t["ref"] for t in c["fresh"]] == ["sc:1"]
    assert client.get("/api/charts").status_code == 401
