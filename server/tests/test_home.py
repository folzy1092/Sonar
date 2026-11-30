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


STATE = {"ref": "sc:1", "is_playing": False, "position_ms": 83000, "track": {"ref": "sc:1", "title": "zombie", "artist": "A"}}


def test_elsewhere_only_from_other_device(client, con):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    client.put("/api/player/state", headers=h(phone), json=STATE)
    assert client.get("/api/player/elsewhere", headers=h(phone)).status_code == 204   # своё не предлагаем
    got = client.get("/api/player/elsewhere", headers=h(pc)).json()
    assert got["state"]["position_ms"] == 83000 and got["device"]["platform"] == "ios" and got["device"]["name"] == "PHONE"
    # карточка трека попала в общий кэш — для чартов
    assert con.execute("SELECT title FROM tracks WHERE ref = 'sc:1'").fetchone()["title"] == "zombie"


def test_paused_restore_on_other_device_does_not_steal_elsewhere(client):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    client.put("/api/player/state", headers=h(phone), json={**STATE, "is_playing": True})
    client.put("/api/player/state", headers=h(phone), json=STATE)   # пауза на iPhone — позиция обновилась
    # ПК запустился и прислал восстановленный трек на паузе — «где играло» остаётся iPhone
    client.put("/api/player/state", headers=h(pc), json={**STATE, "ref": "sc:9", "track": {"ref": "sc:9", "title": "old"}})
    got = client.get("/api/player/elsewhere", headers=h(pc)).json()
    assert got["state"]["ref"] == "sc:1" and got["device"]["platform"] == "ios"
    assert client.get("/api/player/elsewhere", headers=h(phone)).status_code == 204


def test_elsewhere_not_offered_while_playing_there_or_too_old(client, con):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    client.put("/api/player/state", headers=h(phone), json={**STATE, "is_playing": True})
    assert client.get("/api/player/elsewhere", headers=h(pc)).status_code == 204       # играет там прямо сейчас
    client.put("/api/player/state", headers=h(phone), json=STATE)
    con.execute("UPDATE player_state SET play_at = ?", (now_ms() - 8 * 86_400_000,))
    assert client.get("/api/player/elsewhere", headers=h(pc)).status_code == 204       # старше 7 дней


def _users(con, n):
    for i in range(n):
        con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,0)",
                    (f"u{i}", 100 + i, f"user{i}", f"user{i}", f"user{i}"))
    return [f"u{i}" for i in range(n)]


def _play(con, uid, ref, at):
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, ?, 'A', ?, 1)", (uid, ref, at))


def test_charts_columns_one_listener_is_enough(client, con):
    pc = reg(client, "mira", "pc")
    a, b, c = _users(con, 3)
    con.execute("INSERT INTO tracks (ref, title, artist) VALUES ('sc:1', 'zombie', 'A'), ('sc:2', 'old', 'B'), ('sc:3', 'solo', 'C')")
    now = now_ms()
    for i, uid in enumerate((a, b, a, b)):
        _play(con, uid, "sc:1", now - i * 1000)
    _play(con, a, "sc:2", now - 10 * 86_400_000)
    _play(con, a, "sc:2", now)
    _play(con, b, "sc:2", now - 5)
    for i in range(5):
        _play(con, c, "sc:3", now - i)          # один слушатель — порог 1, в чарты попадает
    _play(con, a, "ext:aa", now)
    got = client.get("/api/charts", headers=h(pc)).json()
    assert [t["ref"] for t in got["week"]] == ["sc:1", "sc:2", "sc:3"]
    assert got["week"][0]["listeners"] == 2 and got["week"][0]["plays"] == 4
    assert got["week"][2]["listeners"] == 1
    assert [t["ref"] for t in got["rising"]] == ["sc:3", "sc:1"]            # sc:2 — всего 2 прослушивания за неделю
    assert [t["ref"] for t in got["fresh"]] == ["sc:1", "sc:3"]             # sc:2 играл и 10 дней назад
    assert client.get("/api/charts").status_code == 401


def test_charts_skip_closed_stats_and_banned(con):
    a, b, c = _users(con, 3)
    con.execute("INSERT INTO tracks (ref, title, artist) VALUES ('sc:1', 'zombie', 'A')")
    now = now_ms()
    for uid in (a, b, c):
        _play(con, uid, "sc:1", now)
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'privacy.stats', '\"nobody\"', 1, 0)", (b,))
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (c,))
    only = charts.build(con)["week"]                                         # остался один открытый слушатель — порог 1
    assert len(only) == 1 and only[0]["listeners"] == 1
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (a,))
    assert charts.build(con)["week"] == []                                   # забанены / закрыты все
    con.execute("UPDATE users SET banned = 0 WHERE id = ?", (a,))
    con.execute("DELETE FROM sync_rows")
    assert charts.build(con)["week"][0]["listeners"] == 2


def test_chart_card_from_like_by_key(con):
    a, b = _users(con, 2)
    now = now_ms()
    for uid in (a, b):
        _play(con, uid, "ym:7", now)
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'like', 'ym:7', ?, 1, 0)",
                (a, json.dumps({"track": {"ref": "ym:7", "title": "t", "artist": "x", "cover_url": "https://c"}})))
    card = charts.build(con)["week"][0]
    assert (card["title"], card["cover_url"]) == ("t", "https://c")
