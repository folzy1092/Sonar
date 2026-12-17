"""Ключ API и «сейчас играет» (SERVER_PROMPT этап 5, API.md §7): ключ из приложения = ключ бота, `/oauth/now` — формат для внешних виджетов."""
import pytest
from fastapi.testclient import TestClient

from sonar import db, sync
from sonar.api import auth as api_auth
from sonar.api import integrations
from sonar.api.integrations import STALE_MS, now_json
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows 10 (Folzy)", "platform": "windows"}
STATE = {"device_id": None, "ref": "sc:2296053116", "context": "favorites", "is_playing": True, "position_ms": 1000,
         "queue": ["sc:2296053116"], "queue_index": 0, "shuffle": False, "repeat": "off", "client_ts": 1,
         "track": {"title": "море стало моим домом.", "artist": "одиссея", "duration_ms": 123000,
                   "cover_url": "https://i1.sndcdn.com/a-t500x500.png"}}


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


@pytest.fixture
def sess(client):
    return client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]


def h(token):
    return {"Authorization": f"Bearer {token}"}


def test_key_lifecycle_and_same_key_as_bot(client, sess, con):
    assert client.get("/api/me/integration", headers=h(sess)).json() == {"key": None, "created_at": None}
    made = client.post("/api/integrations/api-key", headers=h(sess)).json()
    assert made["key"].startswith("snr_") and made["created_at"]
    assert client.get("/api/me/integration", headers=h(sess)).json() == made
    # бот читает тот же ключ из той же таблицы
    user = client.app.state.accounts.by_login("mira")
    assert client.app.state.accounts.token(user) == made["key"]
    again = client.post("/api/integrations/api-key", headers=h(sess)).json()
    assert again["key"] != made["key"]
    assert client.get(f"/api/oauth/profile?token={made['key']}").status_code == 401, "перевыпуск — старый ключ мёртв"
    assert client.delete("/api/integrations/api-key", headers=h(sess)).status_code == 204
    assert client.get(f"/api/oauth/profile?token={again['key']}").status_code == 401


def test_key_methods_need_session(client):
    assert client.post("/api/integrations/api-key").status_code == 401
    assert client.get("/api/me/integration", headers=h("snr_nope")).status_code == 401


def test_oauth_accepts_bearer_or_query_and_rejects_session_token(client, sess):
    key = client.post("/api/integrations/api-key", headers=h(sess)).json()["key"]
    prof = client.get("/api/oauth/profile", headers=h(key)).json()
    assert prof == {"username": "mira", "display_name": prof["display_name"], "avatar_url": None}
    assert client.get(f"/api/oauth/now?token={key}").status_code == 200
    assert client.get("/api/oauth/now").status_code == 401
    assert client.get("/api/oauth/now", headers=h(sess)).status_code == 401, "сессия приложения — не ключ API"


def test_now_from_player_state(client, sess):
    key = client.post("/api/integrations/api-key", headers=h(sess)).json()["key"]
    assert client.get("/api/oauth/now", headers=h(key)).json()["state"] == "stopped"
    assert client.put("/api/player/state", headers=h(sess), json=STATE).status_code == 204
    now = client.get("/api/oauth/now", headers=h(key)).json()
    assert now["state"] == "playing" and now["is_playing"] is True
    t = now["track"]
    assert (t["source"], t["id"], t["track_id"], t["title"], t["artist"]) == \
        ("soundcloud", "2296053116", "2296053116", "море стало моим домом.", "одиссея")
    assert (t["duration"], t["duration_ms"], t["context"]) == (123, 123000, "favorites")
    assert t["cover_art"].endswith("t500x500.png")
    assert 1000 <= now["position_ms"] <= 123000


def _ordered_fixture(client, sess, monkeypatch):
    # Настоящий API, две auth-сессии и SQLite; подменены только часы и доставка событий.
    phone = {"id": "phone-qa-2", "name": "Synthetic iPhone", "platform": "ios"}
    second = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass", "device": phone}).json()["session"]
    key = client.post("/api/integrations/api-key", headers=h(sess)).json()["key"]
    events = []
    monkeypatch.setattr(client.app.state.webhooks, "emit", lambda uid, ev, card: events.append((ev, card["ref"])))
    server_ms = [1_800_000_000_000]
    for module in (db, sync, integrations):
        monkeypatch.setattr(module, "now_ms", lambda: server_ms[0])
    return second, key, events, server_ms


@pytest.mark.parametrize("same_device", [True, False])
def test_legacy_first_seen_late_pause_characterizes_current_routing(client, sess, monkeypatch, same_device):
    """Диагностический baseline, не требование к будущему упорядоченному протоколу."""
    second, key, events, t = _ordered_fixture(client, sess, monkeypatch)
    b = {**STATE, "ref": "sc:B", "position_ms": 45000, "client_ts": 10400}
    a = {**STATE, "ref": "sc:A", "is_playing": False, "position_ms": 9000, "client_ts": 10000}
    # A ещё не был принят. Ни одно поле тела не подтверждает, кто отправитель и какой запрос старее.
    assert client.put("/api/player/state", headers=h(sess), json=b).status_code == 204
    b_at = t[0]
    before = client.get("/api/oauth/now", headers=h(key)).json()
    assert (before["track"]["id"], before["state"], before["position_ms"], before["updated_at"]) == (
        "B", "playing", 45000, b_at)

    t[0] += 5000
    sender = sess if same_device else second
    assert client.put("/api/player/state", headers=h(sender), json=a).status_code == 204
    after = client.get("/api/oauth/now", headers=h(key)).json()
    assert (after["track"]["id"], after["state"], after["position_ms"], after["updated_at"]) == (
        "A", "paused", 9000, t[0])
    assert events == [("track.started", "sc:B")]

    # «Продолжить» смотрит play_json, а не state_json. Пауза того же отправителя
    # пишет A; пауза чужого устройства сохраняет B, хотя виджет уже показывал A.
    elsewhere = client.get("/api/player/elsewhere", headers=h(second)).json()
    assert (elsewhere["state"]["ref"], elsewhere["updated_at"]) == (
        ("sc:A", t[0]) if same_device else ("sc:B", b_at))


def test_legacy_clock_reset_and_real_backward_seek_are_valid(client, sess, monkeypatch):
    _, key, events, t = _ordered_fixture(client, sess, monkeypatch)
    a = {**STATE, "ref": "sc:A", "position_ms": 0, "client_ts": 10000}
    b = {**STATE, "ref": "sc:B", "position_ms": 45000, "client_ts": 10400}
    seek = {**b, "position_ms": 9000, "client_ts": 9900}

    for body, expected in ((a, ("A", 0)), (b, ("B", 45000)), (seek, ("B", 9000)), (a, ("A", 0))):
        t[0] += 1000
        assert client.put("/api/player/state", headers=h(sess), json=body).status_code == 204
        now = client.get("/api/oauth/now", headers=h(key)).json()
        assert (now["track"]["id"], now["position_ms"]) == expected
        assert now["updated_at"] == t[0]

    # Последнее A может быть как повтором сети, так и намеренным выбором с тем же client_ts;
    # по legacy JSON и auth-сессии эти варианты не различить.
    assert events == [("track.started", "sc:A"), ("track.started", "sc:B"), ("track.started", "sc:A")]


def test_now_json_rules():
    base = 1_000_000
    # играет — позиция на момент снимка (updated_at = сердцебиение), досчитывает читатель; не дальше длины трека
    live = now_json(STATE, base, base + 5000)
    assert (live["position_ms"], live["updated_at"], live["track"]["updated_at"]) == (1000, base, base)
    assert now_json(STATE, base, base + 9000)["position_ms"] == 1000
    short = {**STATE, "position_ms": 5000, "track": {**STATE["track"], "duration_ms": 2000}}
    assert now_json(short, base, base + 5000)["position_ms"] == 2000
    bare = {**STATE, "track": {"title": "t", "artist": "a", "cover_url": ""}}
    blank = now_json(bare, base, base + 5000)["track"]
    assert (blank["cover_art"], blank["duration_ms"]) == (None, 0), "пустая обложка — null, а не пустая строка"
    # тишина дольше STALE_MS — пауза на последней известной позиции
    stale = now_json(STATE, base, base + STALE_MS + 1)
    assert (stale["state"], stale["is_playing"], stale["position_ms"], stale["track"]["is_playing"]) == ("paused", False, 1000, False)
    paused = now_json({**STATE, "is_playing": False}, base, base + 5000)
    assert (paused["state"], paused["position_ms"]) == ("paused", 1000)
    # нет трека или мусор — stopped, track null
    for bad in (None, {}, {"ref": None}, {"ref": "nocolon"}):
        assert now_json(bad, base, base)["track"] is None
    # старый клиент без метаданных — пустые строки, а не падение
    bare = now_json({"ref": "ym:42", "is_playing": False, "position_ms": 3}, base, base)
    assert (bare["track"]["source"], bare["track"]["title"], bare["track"]["duration"]) == ("yandex", "", 0)
    junk = now_json({**STATE, "track": {"title": 5, "duration_ms": "x", "cover_url": 1}}, base, base)["track"]
    assert (junk["title"], junk["duration_ms"], junk["cover_art"]) == ("", 0, None)


def test_now_json_canonical_url_and_fallback():
    base = 1_000_000
    sc = "https://soundcloud.com/odissea/more"

    def track(state_over=None, **meta):
        st = {**STATE, **(state_over or {}), "track": {**STATE["track"], **meta}}
        return now_json(st, base, base)["track"]

    t = track(url=sc)
    assert (t["url"], t["played_source"], t["played_url"], t["album"]) == (sc, None, None, None)
    assert (t["id"], t["track_id"], t["source"]) == ("2296053116", "2296053116", "soundcloud")
    # нет полей — null; метаданные старого клиента не ломаются
    assert track()["url"] is None
    assert track(album={"ref": "ymalb:9", "title": "Come Over"})["album"] == {"title": "Come Over"}
    assert track(album={"ref": "ymalb:9"})["album"] is None and track(album="x")["album"] is None
    # url не от своего сервиса, http, логин, порт, мусор, длина — null
    ok_len = "https://soundcloud.com/" + "a" * 377
    assert track(url=ok_len)["url"] == ok_len and track(url=ok_len + "a")["url"] is None
    for bad in ("https://evil.example/x", "https://open.spotify.com/track/1", "http://soundcloud.com/a/b",
                "https://user@soundcloud.com/a/b", "https://user:pw@soundcloud.com/a/b", "https://soundcloud.com:8443/a/b",
                "https://soundcloud.com.evil.example/a", "https://soundcloud.com/a b", "https://soundcloud.com:x/a", 5, "",
                "https://soundcloud.com@evil.com/x", "https://evil.com\\@soundcloud.com/", "https://soundcloud.com.evil.com/",
                "https://s\u043eundcloud.com/x", "https://xn--sundcloud-9ng.com/x", "https://evil.com#@soundcloud.com",
                "https://evil.com?@soundcloud.com/", "https://soundcloud.com/a\"onmouseover=1", "https://soundcloud.com/<b>",
                "https://soundcloud.com/a'b", "https://soundcloud.com/a`b", "https://soundcloud.com/a>b",
                "https://www.music.yandex.ru/x"):
        assert track(url=bad)["url"] is None, bad
    # хосты других сервисов и local
    for prefix, url in (("ym", "https://music.yandex.by/album/1/track/2"), ("yt", "https://youtu.be/abc"),
                        ("yt", "https://m.youtube.com/watch?v=abc"), ("yt", "https://youtube.com/watch?v=abc"),
                        ("sc", "https://on.soundcloud.com/abc"), ("sc", "https://www.soundcloud.com/a/b"),
                        ("sp", "https://open.spotify.com/track/1"), ("vk", "https://vk.com/audio1_2")):
        st = {**STATE, "ref": f"{prefix}:1", "track": {**STATE["track"], "url": url}}
        assert now_json(st, base, base)["track"]["url"] == url, prefix
    local = {**STATE, "ref": "local:1", "track": {**STATE["track"], "url": sc}}
    assert now_json(local, base, base)["track"]["url"] is None
    # фолбэк: выбран Spotify, звук идёт с SoundCloud — source остаётся выбранным
    spot = {**STATE, "ref": "sp:4uLU6hMCjMI75M1A2tKUQC", "track": {**STATE["track"], "url": "https://open.spotify.com/track/4uLU"},
            "played": {"source": "sc", "url": sc}}
    f = now_json(spot, base, base)["track"]
    assert (f["source"], f["id"], f["url"]) == ("spotify", "4uLU6hMCjMI75M1A2tKUQC", "https://open.spotify.com/track/4uLU")
    assert (f["played_source"], f["played_url"]) == ("soundcloud", sc)
    # played.url чужого сервиса — played_url null, played_source остаётся; тот же сервис или мусор — оба null
    wrong = now_json({**spot, "played": {"source": "sc", "url": "https://open.spotify.com/track/1"}}, base, base)["track"]
    assert (wrong["played_source"], wrong["played_url"]) == ("soundcloud", None)
    for played in ({"source": "sp", "url": "https://open.spotify.com/track/1"}, {"source": "zz", "url": sc}, "sc", {}, None):
        t = now_json({**spot, "played": played}, base, base)["track"]
        assert (t["played_source"], t["played_url"]) == (None, None), played


def test_now_is_never_cached(client, sess):
    """IOS_COMPACT Б2: прокси хостинга не должен отдавать старое «сейчас играет»."""
    key = client.post("/api/integrations/api-key", headers=h(sess)).json()["key"]
    assert client.get("/api/oauth/now", headers=h(key)).headers["cache-control"] == "no-store"


def test_access_log_names_device_of_player_state(client, sess, caplog):
    """IOS_COMPACT Б2: в access-логе видно, от какого устройства дошёл `PUT /player/state`."""
    import logging
    from sonar import web
    web._state_seen.clear()
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        for _ in range(3):
            client.put("/api/player/state", headers=h(sess), json=STATE)
    lines = [r.getMessage() for r in caplog.records if "PUT /api/player/state" in r.getMessage()]
    assert len(lines) == 1, "первый — сразу, остальные копятся до минуты"
    assert " dev=" in lines[0] and "дошло 1" in lines[0]


def test_oauth_share_by_key_reuses_code(client, sess):
    key = client.post("/api/integrations/api-key", headers=h(sess)).json()["key"]
    body = {"v": 1, "t": "море стало моим домом.", "a": "одиссея", "src": "sc", "ids": {"sc": "2296053116"}, "d": 123}
    assert client.post("/api/oauth/share", json=body).status_code == 401
    assert client.post("/api/oauth/share", json=body, headers=h(sess)).status_code == 401, "сессия — не ключ API"
    first = client.post("/api/oauth/share", json=body, headers=h(key)).json()
    again = client.post("/api/oauth/share", json={**body, "d": 124}, headers=h(key)).json()
    assert first["code"] == again["code"] and first["url"].endswith(f"/t/{first['code']}")
    assert client.get(f"/api/share/{first['code']}").json()["t"] == "море стало моим домом."
    assert client.post("/api/oauth/share", json={"v": 1, "t": "", "src": "sc"}, headers=h(key)).status_code == 400

