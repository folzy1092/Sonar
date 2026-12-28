"""Друзья (API.md «Друзья», sonar/friends.py): заявки, отношение, антиспам, блокировка и каждое правило приватности
профиля и «Схожести» глазами гостя, не-друга, друга и хозяина."""
import json

import pytest
from fastapi.testclient import TestClient

from sonar import friends as F
from sonar import taste_match as TM
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}


@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    TM._cache.clear()


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


@pytest.fixture
def users(client):
    """Четыре пользователя: name → (токен, id)."""
    out = {}
    for name in ("mira", "kostya", "lev", "dasha"):
        tok = client.post("/api/auth/register", json={"login": name, "password": "secret-pass", "device": {**DEV, "id": name}}).json()["session"]
        me = client.get("/api/me", headers=h(tok)).json()
        out[name] = (tok, me.get("id") or me["user"]["id"] if isinstance(me.get("user"), dict) else me.get("id"))
    return out


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


def uid(con, name):
    return con.execute("SELECT id FROM users WHERE username = ?", (name,)).fetchone()["id"]


def put(con, user_id, kind, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                (user_id, kind, key, json.dumps(value)))


def befriend(client, users, a, b):
    rid = client.post("/api/friends/requests", headers=h(users[a][0]), json={"username": b}).json()["request_id"]
    assert client.post(f"/api/friends/requests/{rid}/accept", headers=h(users[b][0])).json() == {"relation": "friend"}


def rel(client, users, a, b):
    return client.get(f"/api/users/{b}/relation", headers=h(users[a][0])).json()


# ——— заявки и отношение ———

def test_request_accept_both_sides_see_friend(client, users):
    r = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "@Kostya"})
    assert r.status_code == 201 and r.json()["relation"] == "pending_out"
    assert rel(client, users, "mira", "kostya")["relation"] == "pending_out"
    incoming = client.get("/api/friends/requests", headers=h(users["kostya"][0])).json()["incoming"]
    assert [x["user"]["username"] for x in incoming] == ["mira"]
    assert rel(client, users, "kostya", "mira") == {"relation": "pending_in", "request_id": incoming[0]["id"], "mutual": 0}
    client.post(f"/api/friends/requests/{incoming[0]['id']}/accept", headers=h(users["kostya"][0]))
    for a, b in (("mira", "kostya"), ("kostya", "mira")):
        assert rel(client, users, a, b)["relation"] == "friend"
        assert [f["username"] for f in client.get("/api/friends", headers=h(users[a][0])).json()["friends"]] == [b]
    assert rel(client, users, "mira", "mira")["relation"] == "self"


def test_counter_request_makes_friends_at_once(client, users):
    client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"})
    r = client.post("/api/friends/requests", headers=h(users["kostya"][0]), json={"username": "mira"})
    assert r.status_code == 200 and r.json()["relation"] == "friend"


def test_request_errors(client, users):
    m = h(users["mira"][0])
    assert client.post("/api/friends/requests", headers=m, json={"username": "mira"}).json()["error"]["code"] == "self"
    assert client.post("/api/friends/requests", headers=m, json={"username": "nobody_here"}).status_code == 404
    client.post("/api/friends/requests", headers=m, json={"username": "lev"})
    assert client.post("/api/friends/requests", headers=m, json={"username": "lev"}).json()["error"]["code"] == "already_sent"
    befriend(client, users, "mira", "kostya")
    assert client.post("/api/friends/requests", headers=m, json={"username": "kostya"}).json()["error"]["code"] == "already_friends"
    assert client.post("/api/friends/requests", json={"username": "lev"}).status_code == 401


def test_privacy_friend_requests_nobody_and_fof(client, con, users):
    put(con, uid(con, "lev"), "setting", "privacy.friend_requests", "nobody")
    r = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "lev"})
    assert r.status_code == 403 and r.json()["error"]["code"] == "requests_closed"
    assert rel(client, users, "mira", "lev")["can_request"] is False
    put(con, uid(con, "lev"), "setting", "privacy.friend_requests", "fof")
    assert client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "lev"}).status_code == 403
    # общий друг появился — можно
    befriend(client, users, "mira", "dasha")
    befriend(client, users, "lev", "dasha")   # сам lev может звать кого угодно
    assert client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "lev"}).status_code == 201


def test_daily_limit(client, con, users, monkeypatch):
    monkeypatch.setattr(F, "DAILY_MAX", 2)
    m = h(users["mira"][0])
    assert client.post("/api/friends/requests", headers=m, json={"username": "kostya"}).status_code == 201
    assert client.post("/api/friends/requests", headers=m, json={"username": "lev"}).status_code == 201
    r = client.post("/api/friends/requests", headers=m, json={"username": "dasha"})
    assert r.status_code == 429 and r.json()["error"]["code"] == "too_many"


def test_decline_then_retry_only_after_a_week(client, con, users):
    rid = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"}).json()["request_id"]
    assert client.post(f"/api/friends/requests/{rid}/decline", headers=h(users["kostya"][0])).status_code == 204
    assert rel(client, users, "mira", "kostya")["relation"] == "none"
    again = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"})
    assert again.status_code == 429 and again.json()["error"]["code"] == "too_soon"
    # отсчёт — от отказа, а не от создания заявки
    con.execute("UPDATE friend_requests SET answered_at = ?", (now_ms() - F.RETRY_AFTER_MS - 1,))
    assert client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"}).status_code == 201


def test_sender_cancels_and_stranger_cannot_touch(client, users):
    rid = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"}).json()["request_id"]
    assert client.post(f"/api/friends/requests/{rid}/accept", headers=h(users["lev"][0])).status_code == 404
    assert client.post(f"/api/friends/requests/{rid}/accept", headers=h(users["mira"][0])).status_code == 404
    assert client.post(f"/api/friends/requests/{rid}/decline", headers=h(users["mira"][0])).status_code == 204
    assert client.get("/api/friends/requests", headers=h(users["kostya"][0])).json()["incoming"] == []


def test_unfriend(client, users):
    befriend(client, users, "mira", "kostya")
    assert client.delete("/api/friends/kostya", headers=h(users["mira"][0])).status_code == 204
    assert rel(client, users, "kostya", "mira")["relation"] == "none"
    assert client.delete("/api/friends/kostya", headers=h(users["mira"][0])).status_code == 404


def test_block_drops_friendship_requests_and_hides_profile(client, con, users):
    befriend(client, users, "mira", "kostya")
    client.post("/api/friends/requests", headers=h(users["lev"][0]), json={"username": "mira"})
    assert client.post("/api/users/kostya/block", headers=h(users["mira"][0])).status_code == 204
    assert client.post("/api/users/lev/block", headers=h(users["mira"][0])).status_code == 204
    assert client.get("/api/friends", headers=h(users["mira"][0])).json()["friends"] == []
    assert client.get("/api/friends/requests", headers=h(users["mira"][0])).json()["incoming"] == []
    assert rel(client, users, "mira", "kostya")["relation"] == "blocked"
    own = client.get("/api/users/search?q=kos", headers=h(users["mira"][0])).json()["users"]
    assert len(own) == 1 and own[0]["blocked"] is True
    # заблокированный не может просить и не видит профиль; гость видит
    r = client.post("/api/friends/requests", headers=h(users["kostya"][0]), json={"username": "mira"})
    assert r.json()["error"]["code"] == "requests_closed"
    assert client.get("/api/users/mira/relation", headers=h(users["kostya"][0])).status_code == 404
    assert client.get("/api/public/users/mira", headers=h(users["kostya"][0])).status_code == 404
    assert client.get("/api/public/users/mira").status_code == 200
    assert client.get("/api/users/search?q=mi", headers=h(users["kostya"][0])).json()["users"] == []
    assert [u["username"] for u in client.get("/api/blocks", headers=h(users["mira"][0])).json()["users"]] == ["lev", "kostya"]
    client.delete("/api/users/kostya/block", headers=h(users["mira"][0]))
    assert rel(client, users, "mira", "kostya")["relation"] == "none"


def test_search_by_username(client, users):
    got = client.get("/api/users/search?q=@ko", headers=h(users["mira"][0])).json()["users"]
    assert [u["username"] for u in got] == ["kostya"]
    assert client.get("/api/users/search?q=m", headers=h(users["lev"][0])).json()["users"] == []
    assert client.get("/api/users/search?q=%25", headers=h(users["lev"][0])).json()["users"] == []


def test_bot_notified_on_request_and_accept(client, con, users):
    calls = []

    async def hook(kind, tg_id, username, display, rid):
        calls.append((kind, tg_id, username, bool(rid)))

    client.app.state.on_friend = hook
    con.execute("UPDATE users SET tg_id = 111 WHERE username = 'kostya'")
    con.execute("UPDATE users SET tg_id = 222 WHERE username = 'mira'")
    befriend(client, users, "mira", "kostya")
    assert calls == [("request", 111, "mira", True), ("accepted", 222, "kostya", False)]


# ——— приватность профиля по-настоящему ———

def _profile_setup(con, owner):
    put(con, owner, "like", "sc:1", {"kind": "track", "added_at": 1, "track": {"ref": "sc:1", "title": "zombie", "artist": "A"}})
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, 'sc:1', 'A', ?, 1000)",
                (owner, now_ms()))


def test_audience_rules_guest_stranger_friend_self(client, con, users):
    owner = uid(con, "mira")
    _profile_setup(con, owner)
    put(con, owner, "setting", "privacy.likes", "friends")
    put(con, owner, "setting", "privacy.stats", "nobody")
    befriend(client, users, "mira", "kostya")

    def get(who=None):
        return client.get("/api/public/users/mira", headers=h(users[who][0]) if who else {})

    guest = get()
    assert guest.headers["cache-control"].startswith("public")
    assert guest.json()["likes"] is None and set(guest.json()["private"]) >= {"likes", "stats"}
    stranger = get("lev").json()
    assert stranger["likes"] is None and "likes" in stranger["private"]
    friend = get("kostya")
    assert "no-store" in friend.headers["cache-control"]
    assert friend.json()["likes"]["count"] == 1 and "likes" not in friend.json()["private"]
    assert friend.json()["stats"] is None and "stats" in friend.json()["private"]   # «никто» — и от друга
    me = get("mira").json()
    assert me["stats"] is not None and me["private"] == []


def test_friends_block_and_mutual_in_profile(client, con, users):
    befriend(client, users, "mira", "kostya")
    befriend(client, users, "mira", "lev")
    befriend(client, users, "dasha", "kostya")
    p = client.get("/api/public/users/mira", headers=h(users["dasha"][0])).json()
    assert p["friends"]["count"] == 2 and {u["username"] for u in p["friends"]["users"]} == {"kostya", "lev"}
    assert p["mutual"] == 1
    assert client.get("/api/public/users/mira").json()["mutual"] is None
    put(con, uid(con, "mira"), "setting", "privacy.friends", "friends")
    assert client.get("/api/public/users/mira").json()["friends"] is None
    assert client.get("/api/public/users/mira", headers=h(users["kostya"][0])).json()["friends"]["count"] == 2


def test_old_bool_privacy_values():
    assert F.audience(True) == "everyone" and F.audience(False) == "nobody" and F.audience("visible") == "everyone"
    assert F.audience("weird") == "everyone"


# ——— «Схожесть» ———

def test_taste_only_for_friends_and_respects_privacy(client, con, users):
    m, k = uid(con, "mira"), uid(con, "kostya")
    for user in (m, k):
        _profile_setup(con, user)
    assert client.get("/api/users/kostya/taste", headers=h(users["mira"][0])).json()["error"]["code"] == "not_friends"
    assert client.get("/api/users/mira/taste", headers=h(users["mira"][0])).json()["error"]["code"] == "self"
    befriend(client, users, "mira", "kostya")
    got = client.get("/api/users/kostya/taste", headers=h(users["mira"][0])).json()
    # исполнители совпали (0.7), один общий лайк из 20 (0.015) → √0.715 ≈ 85
    assert got["percent"] == 85 and got["level"] == "very" and got["user"]["username"] == "kostya"
    assert [t["ref"] for t in got["tracks"]] == ["sc:1"]
    put(con, k, "setting", "privacy.likes", "nobody")
    # кэш помнит, что было открыто: закрыл Любимые — общих лайков в ответе больше нет (без ручной чистки кэша)
    closed = client.get("/api/users/kostya/taste", headers=h(users["mira"][0])).json()
    assert closed["tracks"] == [] and closed["percent"] == 100
    put(con, k, "setting", "privacy.stats", "nobody")
    put(con, k, "setting", "privacy.likes", "nobody")
    assert client.get("/api/users/kostya/taste", headers=h(users["mira"][0])).json()["error"]["code"] == "private"


def _a(name, plays, ref=None):
    return {"name": name, "ref": ref, "avatar_url": None, "plays": plays}


def _t(ref, artist="A", title=None):
    return {"ref": ref, "artist": artist, "title": title or ref}


def test_formula_same_examples_as_pc():
    likes = [_t(f"sc:{i}") for i in range(20)]
    side = {"artists": [_a("A", 10), _a("B", 5)], "likes": likes}
    assert TM.match(side, side)["percent"] == 100
    none = TM.match({"artists": [_a("A", 10)], "likes": [_t("sc:1")]}, {"artists": [_a("B", 10)], "likes": [_t("sc:2", "B")]})
    assert none["percent"] == 0 and none["level"] == "different"
    half = TM.match({"artists": [_a("A", 30), _a("B", 10)], "likes": []}, {"artists": [_a("A", 10), _a("B", 30)], "likes": []})
    assert half["percent"] == 71 and half["level"] == "similar"
    mine = [_t(f"sc:{i}") for i in range(40)]
    assert TM.match({"artists": [_a("A", 1)], "likes": mine}, {"artists": [_a("A", 1)], "likes": mine[:2]})["percent"] == 85
    assert TM.match({"artists": [], "likes": []}, {"artists": [_a("A", 1)], "likes": []}) is None
    same = TM.match({"artists": [_a("Шипы ", 5, "sca:1")], "likes": []},
                    {"artists": [{**_a("шипы", 5, "yma:9"), "avatar_url": "https://img/a.jpg"}], "likes": []})
    assert same["artists"] == [{"name": "Шипы ", "ref": "sca:1", "avatar_url": "https://img/a.jpg", "plays": 5}]
    assert TM.key("  Ёлка  Ёж ") == "елка еж"


def test_send_cancel_cycle_does_not_spam(client, con, users):
    """Отправил → отозвал по кругу: второй раз тому же — только через сутки, бот пишет один раз."""
    calls = []

    async def hook(*a):
        calls.append(a)

    client.app.state.on_friend = hook
    con.execute("UPDATE users SET tg_id = 111 WHERE username = 'kostya'")
    m = h(users["mira"][0])
    rid = client.post("/api/friends/requests", headers=m, json={"username": "kostya"}).json()["request_id"]
    client.post(f"/api/friends/requests/{rid}/decline", headers=m)
    again = client.post("/api/friends/requests", headers=m, json={"username": "kostya"})
    assert again.status_code == 429 and again.json()["error"]["code"] == "too_soon"
    assert len(calls) == 1
    con.execute("UPDATE friend_requests SET answered_at = ?", (now_ms() - F.CANCEL_AFTER_MS - 1,))
    assert client.post("/api/friends/requests", headers=m, json={"username": "kostya"}).status_code == 201


def test_cancelled_requests_count_toward_daily_limit(client, con, users, monkeypatch):
    monkeypatch.setattr(F, "DAILY_MAX", 2)
    m = h(users["mira"][0])
    for name in ("kostya", "lev"):
        rid = client.post("/api/friends/requests", headers=m, json={"username": name}).json()["request_id"]
        client.post(f"/api/friends/requests/{rid}/decline", headers=m)
    assert client.post("/api/friends/requests", headers=m, json={"username": "dasha"}).json()["error"]["code"] == "too_many"


def test_mutual_hidden_when_friends_list_closed(client, con, users):
    befriend(client, users, "mira", "kostya")
    befriend(client, users, "dasha", "kostya")
    put(con, uid(con, "mira"), "setting", "privacy.friends", "nobody")
    assert client.get("/api/public/users/mira", headers=h(users["dasha"][0])).json()["mutual"] is None
    assert rel(client, users, "dasha", "mira")["mutual"] is None
    assert "Authorization" in client.get("/api/public/users/mira").headers["vary"]


def test_friends_limit_checked_on_accept(client, con, users, monkeypatch):
    befriend(client, users, "kostya", "lev")
    rid = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"}).json()["request_id"]
    monkeypatch.setattr(F, "FRIENDS_MAX", 1)
    r = client.post(f"/api/friends/requests/{rid}/accept", headers=h(users["kostya"][0]))
    assert r.status_code == 409 and r.json()["error"]["code"] == "too_many_friends"


def test_banned_not_counted_and_can_be_unfriended(client, con, users):
    befriend(client, users, "mira", "kostya")
    befriend(client, users, "dasha", "kostya")
    con.execute("UPDATE users SET banned = 1 WHERE username = 'kostya'")
    assert F.mutual_count(con, uid(con, "mira"), uid(con, "dasha")) == 0
    assert client.get("/api/friends", headers=h(users["mira"][0])).json()["friends"] == []
    assert client.delete("/api/friends/kostya", headers=h(users["mira"][0])).status_code == 204


def test_friends_list_hides_who_blocked_viewer(client, con, users):
    befriend(client, users, "mira", "kostya")
    befriend(client, users, "mira", "lev")
    client.post("/api/users/dasha/block", headers=h(users["kostya"][0]))
    p = client.get("/api/public/users/mira", headers=h(users["dasha"][0])).json()
    assert p["friends"]["count"] == 1 and [u["username"] for u in p["friends"]["users"]] == ["lev"]


# ——— кнопки в боте ———

class _Shower:
    def __init__(self):
        self.edits, self.sent = [], []

    async def edit(self, msg, screen):
        self.edits.append(screen.html)

    async def send(self, chat, screen):
        self.sent.append((chat, screen.html))


class _Q:
    def __init__(self, data, tg):
        from types import SimpleNamespace
        self.data, self.from_user, self.message = data, SimpleNamespace(id=tg), object()

    async def answer(self, *a, **k):
        pass


def test_bot_buttons_accept_and_stranger(client, con, users):
    import asyncio
    from types import SimpleNamespace

    from sonar.bot.handlers import friend_button
    con.execute("UPDATE users SET tg_id = 111 WHERE username = 'kostya'")
    con.execute("UPDATE users SET tg_id = 222 WHERE username = 'mira'")
    con.execute("UPDATE users SET tg_id = 333 WHERE username = 'lev'")
    rid = client.post("/api/friends/requests", headers=h(users["mira"][0]), json={"username": "kostya"}).json()["request_id"]
    shower = _Shower()
    ctx = SimpleNamespace(accounts=client.app.state.accounts, shower=shower)
    # чужой (переслали сообщение) — заявка не тронута
    asyncio.run(friend_button(_Q(f"fr:acc:{rid}", 333), ctx))
    assert "уже нет" in shower.edits[-1] and rel(client, users, "kostya", "mira")["relation"] == "pending_in"
    # получатель принимает — отправителю «теперь у тебя в друзьях»
    asyncio.run(friend_button(_Q(f"fr:acc:{rid}", 111), ctx))
    assert rel(client, users, "kostya", "mira")["relation"] == "friend"
    assert shower.sent and shower.sent[0][0] == 222


@pytest.mark.parametrize("platform", ["windows", "macos"])
def test_friends_now_respects_each_privacy(client, con, users, platform):
    befriend(client, users, "mira", "kostya")
    if platform == "macos":
        mac = {"id": "kostya", "name": "Mac", "platform": platform, "os": "macOS 15"}
        assert client.put("/api/me/device", headers=h(users["kostya"][0]), json={"device": mac}).status_code == 200
    k = uid(con, "kostya")
    state = {"ref": "sc:1", "is_playing": True, "position_ms": 1000, "track": {"ref": "sc:1", "title": "zombie", "artist": "A"}}
    client.put("/api/player/state", headers=h(users["kostya"][0]), json=state)
    got = client.get("/api/friends/now", headers=h(users["mira"][0])).json()
    f = got["friends"][0]
    assert f["user"]["username"] == "kostya" and f["now_playing"]["title"] == "zombie"
    assert f["presence"]["online"] is True and f["device"] == platform
    put(con, k, "setting", "privacy.now_playing", "nobody")
    put(con, k, "setting", "privacy.online", "nobody")
    put(con, k, "setting", "privacy.device", "nobody")
    f = client.get("/api/friends/now", headers=h(users["mira"][0])).json()["friends"][0]
    assert f["now_playing"] is None and f["presence"] is None and f["device"] is None
    # не друг — не видит вовсе
    assert client.get("/api/friends/now", headers=h(users["lev"][0])).json()["friends"] == []


def test_taste_artist_card_does_not_cache_hidden_playlist_metadata(client, con, users):
    for name in ('mira', 'kostya'):
        _profile_setup(con, uid(con, name))
    owner = uid(con, 'kostya')
    befriend(client, users, 'mira', 'kostya')
    put(con, owner, 'playlist', 'pl_visible', {'name': 'Треки'})
    put(con, owner, 'playlist_item', 'entry', {'playlist_id': 'pl_visible', 'track': {'ref': 'sc:10', 'title': 'Трек',
        'artists': [{'ref': 'sca:42', 'name': 'a', 'avatar_url': 'https://i1.sndcdn.com/art.jpg'}]}})
    put(con, owner, 'setting', 'privacy.playlists', 'friends')
    headers = h(users['mira'][0])

    def artist():
        return client.get('/api/users/kostya/taste', headers=headers).json()['artists'][0]

    assert artist() == {'name': 'A', 'ref': 'sca:42', 'avatar_url': 'https://i1.sndcdn.com/art.jpg', 'plays': 1, 'ref_verified': True}
    put(con, owner, 'setting', 'privacy.hidden_playlists', ['pl_visible'])
    assert artist()['ref'] is None and artist()['avatar_url'] is None and 'ref_verified' not in artist(), 'старый кэш процента не раскрывает скрытый плейлист'
    put(con, owner, 'setting', 'privacy.stats', 'nobody')
    assert client.get('/api/users/kostya/taste', headers=headers).json()['artists'] == []


def test_preview_uses_only_the_signed_in_profile_and_omits_closed_sections(client, con, users):
    owner = uid(con, "mira")
    _profile_setup(con, owner)
    for section, audience in {"now_playing": "nobody", "stats": "nobody", "likes": "friends",
                              "playlists": "friends", "friends": "nobody"}.items():
        put(con, owner, "setting", "privacy." + section, audience)
    put(con, owner, "playlist", "hidden", {"name": "NeverShare"})
    put(con, owner, "setting", "privacy.hidden_playlists", ["hidden"])
    put(con, owner, "setting", "profile.showcase", [{"kind": "playlist", "ref": "hidden", "title": "NeverShare"}])
    url = "/api/friends/preview/"
    assert client.get(url+"friend").status_code == 401
    headers = h(users["mira"][0])
    assert client.get(url+"self", headers=headers).status_code == 400
    for mode in ("guest", "friend", "blocked"):
        response = client.get(url+mode+"?username=lev&viewer_id=lev", headers=headers)
        assert response.status_code == 200 and "no-store" in response.headers["cache-control"]
        profile = response.json()
        assert "NeverShare" not in response.text
        if mode == "blocked":
            assert profile == {"visible": False}
            continue
        assert profile["username"] == "mira"
        assert not profile.keys() & {"private", "friends", "mutual", "top_artists", "top_tracks", "stats",
                                     "listening_rhythm", "last_played", "now_playing"}
        if mode == "guest":
            assert not profile.keys() & {"likes", "playlists", "playlist_count"}
            assert "zombie" not in response.text
        else:
            assert profile["likes"]["count"] == 1
            befriend(client, users, "mira", "kostya")
            real = client.get("/api/public/users/mira", headers=h(users["kostya"][0])).json()
            assert profile["likes"] == real["likes"] and profile["playlist_count"] == real["playlist_count"]
    assert client.get(url+"guest/likes", headers=headers).status_code == 404
    assert client.get(url+"blocked/likes", headers=headers).status_code == 400
    more = client.get(url+"friend/likes", headers=headers)
    assert more.json()["tracks"][0]["title"] == "zombie" and "no-store" in more.headers["cache-control"]
    put(con, owner, "setting", "privacy.likes", "nobody")
    assert client.get(url+"friend/likes", headers=headers).status_code == 404
    assert "likes" not in client.get(url+"friend", headers=headers).json()


def test_taste_requires_both_sides_to_share_each_source_even_after_caching(client, con, users):
    m, k = uid(con, "mira"), uid(con, "kostya")
    for user in (m, k):
        _profile_setup(con, user)
    befriend(client, users, "mira", "kostya")
    def pair():
        return [client.get(f"/api/users/{b}/taste", headers=h(users[a][0]))
                for a, b in [("mira", "kostya"), ("kostya", "mira")]]
    assert all(r.json()["percent"] == 85 for r in pair())
    put(con, m, "setting", "privacy.likes", "nobody")
    for r in pair():
        assert r.json()["percent"] == 100 and r.json()["tracks"] == []
        assert "zombie" not in r.text and "count" not in r.json()
        assert "no-store" in r.headers["cache-control"]
    put(con, k, "setting", "privacy.stats", "nobody")
    assert all(r.status_code == 403 for r in pair())
    put(con, m, "setting", "privacy.likes", "friends")
    for r in pair():
        assert r.json()["percent"] == 22 and r.json()["artists"] == []
        assert r.json()["tracks"][0]["title"] == "zombie"


def test_taste_eight_artists_shared_recording_credits_and_hot_revocation(client, con, users):
    """Два фото из коллекции профиля, еще четыре из той же видимой записи друга; не HTTP-замер CDN."""
    owner, viewer = uid(con, "kostya"), uid(con, "mira")
    befriend(client, users, "mira", "kostya")
    for user in [owner, viewer]:
        put(con, user, "playlist", "p", {"name": "Пары"})
        put(con, user, "setting", "privacy.playlists", "friends")
        for i in range(8):
            ref, name = f"sc:{100+i}", f"Artist {i}"
            con.execute("INSERT INTO plays (user_id,ref,artist,played_at,listened_ms) VALUES (?,?,?,?,?)",
                        (user, ref, name, 100+i, 60_000))
            credit = {"name": name, "ref": f"sca:{i+1}", "avatar_url": f"https://img.example/{i}.jpg"}
            card = {"ref": ref, "title": f"T{i}", "artist": name, "cover_url": f"https://img.example/cover{i}.jpg"}
            if user == owner and i < 2 or user == viewer and i < 6:
                card["artists"] = [credit]
            if user == viewer and i == 6:
                card.update(ref="sc:900", artists=[credit])  # одно имя, ДРУГАЯ запись
            put(con, user, "playlist_item", str(i), {"playlist_id":"p", "track":card})
    url, auth = "/api/users/kostya/taste", h(users['mira'][0])
    def fetch():
        r=client.get(url, headers=auth)
        assert r.status_code==200 and "no-store" in r.headers["cache-control"]
        return r.json()
    def photos(r):
        return [a["name"] for a in r["artists"] if a.get("ref_verified") and a.get("avatar_url")]
    initial=fetch()
    assert len(initial["artists"])==8 and set(photos(initial))=={f"Artist {i}" for i in range(6)}
    assert all(a.get("cover_url") for a in initial["artists"])
    # A local ref reused across accounts is not a shared provider recording.
    for u in (owner, viewer):
        card = {"ref": "local:7", "artist": "Artist 7", "title": "Offline", "cover_url":"https://img.example/cover7.jpg"}
        if u == viewer:
            card["artists"] = [{"name":"Artist 7", "ref":"sca:77", "avatar_url":"https://img.example/wrong.jpg"}]
        put(con,u,"playlist_item","local",{"playlist_id":"p", "track":card})
    assert "Artist 7" not in photos(fetch())
    put(con, viewer, "playlist_item","cross",{"playlist_id":"p","track":{"ref":"sc:107", "artist":"Artist 7",
        "artists":[{"name":"Artist 7","ref":"yma:7","avatar_url":"https://img.example/unverified.jpg"}]}})
    assert "Artist 7" not in photos(fetch())
    # Одинаковая запись, два разных ID: при коллизии не брать ни один.
    put(con, viewer, "playlist_item","conflict",{"playlist_id":"p","track":{"ref":"sc:101", "artist":"Artist 1",
        "artists":[{"name":"Artist 1","ref":"sca:999","avatar_url":"https://img.example/wrong.jpg"}]}})
    assert "Artist 1" not in photos(fetch())
    put(con,viewer,"setting","privacy.hidden_playlists",["p"])
    hidden=fetch()
    assert len(photos(hidden))==2 and hidden["percent"]==initial["percent"]
    assert [a["name"] for a in hidden["artists"]]==[a["name"] for a in initial["artists"]]
    put(con,owner,"setting","privacy.hidden_playlists",["p"])
    assert not photos(fetch())
