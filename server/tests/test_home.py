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


def test_elsewhere_sends_queue_cards_from_track_cache(client, con):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    # «sc:2» играл раньше — его карточка уже в кэше; «sc:3» сервер не видел
    client.put("/api/player/state", headers=h(phone), json={**STATE, "ref": "sc:2", "track": {
        "ref": "sc:2", "title": "second", "artist": "B", "duration_ms": 1000, "cover_url": "https://i/2.jpg",
        "album": {"ref": "scalb:1", "title": "LP"}}})
    client.put("/api/player/state", headers=h(phone), json={**STATE, "queue": ["sc:1", "sc:2", "sc:3", "sc:2", 5], "queue_index": 0,
                                                             "queue_total": 340})
    got = client.get("/api/player/elsewhere", headers=h(pc)).json()
    cards = {c["ref"]: c for c in got["tracks"]}
    assert set(cards) == {"sc:1", "sc:2"}
    assert cards["sc:2"] == {"ref": "sc:2", "title": "second", "artist": "B", "duration_ms": 1000,
                             "cover_url": "https://i/2.jpg", "album": {"ref": "scalb:1", "title": "LP"}}
    assert got["state"]["queue_total"] == 340


def test_elsewhere_without_queue_has_no_cards(client):
    pc = reg(client, "mira", "pc")
    phone = reg(client, "mira", "phone")
    client.put("/api/player/state", headers=h(phone), json={**STATE, "queue": "nope"})
    assert client.get("/api/player/elsewhere", headers=h(pc)).json()["tracks"] == []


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


def _play_by(con, uid, ref, artist, at):
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, ?, ?, ?, 1)", (uid, ref, artist, at))


def test_charts_artists_with_top_track_cover(con):
    a, b = _users(con, 2)
    con.execute("INSERT INTO tracks (ref, title, artist, artwork_url) VALUES ('sc:1', 'x', 'A', NULL),"
                " ('sc:2', 'y', 'A', 'https://a2'), ('sc:3', 'z', 'B', 'https://b3')")
    now = now_ms()
    for uid in (a, b):
        _play_by(con, uid, "sc:1", "A", now)          # самый слушаемый трек A без обложки — берётся следующий
    _play_by(con, a, "sc:2", "A", now)
    for i in range(5):
        _play_by(con, a, "sc:3", "B", now - i)
    _play_by(con, a, "sc:9", "", now)                 # без имени — не исполнитель
    _play_by(con, a, "local:1", "L", now)             # локальные файлы — мимо
    got = charts.build(con)["artists"]
    assert [x["name"] for x in got] == ["A", "B"]     # по слушателям, потом по прослушиваниям
    assert (got[0]["listeners"], got[0]["plays"], got[0]["cover_url"], got[0]["track_ref"]) == (2, 3, "https://a2", "sc:2")
    assert got[1]["cover_url"] == "https://b3"


def test_charts_albums_from_player_state_card(client, con):
    pc = reg(client, "mira", "pc")
    card = {"ref": "ym:5", "title": "song", "artist": "Z", "cover_url": "https://z", "album": {"ref": "ymalb:9", "title": "Come Over"}}
    client.put("/api/player/state", headers=h(pc), json={"ref": "ym:5", "is_playing": True, "position_ms": 0, "track": card})
    # мусорный альбом не пишется
    client.put("/api/player/state", headers=h(pc), json={"ref": "sc:6", "is_playing": True, "position_ms": 0,
                                                         "track": {"title": "t", "artist": "q", "album": {"ref": "http://x", "title": "x"}}})
    assert con.execute("SELECT album_ref FROM tracks WHERE ref = 'sc:6'").fetchone()["album_ref"] is None
    uid = con.execute("SELECT id FROM users").fetchone()["id"]
    now = now_ms()
    _play_by(con, uid, "ym:5", "Z", now)
    _play_by(con, uid, "ym:5", "Z", now - 1)
    _play_by(con, uid, "sc:6", "q", now)
    got = client.get("/api/charts", headers=h(pc)).json()["albums"]
    assert got == [{"ref": "ymalb:9", "title": "Come Over", "artist": "Z", "cover_url": "https://z", "plays": 2, "listeners": 1}]


def test_album_fills_old_track_card_at_once(con):
    from sonar import sync
    con.execute("INSERT INTO tracks (ref, title, artist, updated_at) VALUES ('ym:5', 'song', 'Z', ?)", (now_ms(),))
    sync._remember_track(con, {"title": "song", "artist": "Z", "album": {"ref": "ymalb:9", "title": "Come Over"}}, "ym:5", now_ms())
    assert con.execute("SELECT album_title FROM tracks WHERE ref = 'ym:5'").fetchone()["album_title"] == "Come Over"


def test_charts_artist_without_any_track_card_is_skipped(con):
    a, b = _users(con, 2)
    now = now_ms()
    for uid in (a, b):
        _play_by(con, uid, "ym:77", "Ghost", now)     # прослушивания есть, карточки трека нет нигде
    assert charts.build(con)["artists"] == []


def test_album_does_not_rewrite_fresh_card(con):
    from sonar import sync
    con.execute("INSERT INTO tracks (ref, title, artist, updated_at) VALUES ('sc:5', 'Real', 'Real Artist', ?)", (now_ms(),))
    sync._remember_track(con, {"title": "HACKED", "artist": "x", "album": {"ref": "ymalb:1", "title": "whatever"}}, "sc:5", now_ms())
    r = con.execute("SELECT title, artist, album_title FROM tracks WHERE ref = 'sc:5'").fetchone()
    assert (r["title"], r["artist"], r["album_title"]) == ("Real", "Real Artist", "whatever")
