"""Реакции на «сейчас играет» и «Предложить в очередь» (PACK_2 §12–§13, API.md «Реакции и предложения»)."""
import json

import pytest
from fastapi.testclient import TestClient

from sonar import inbox
from sonar.api import auth as api_auth
from sonar.api import inbox as api_inbox
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}
TRACK = {"ref": "ym:1", "title": "Трек", "artist": "Артист", "cover_url": "https://x/c.jpg"}


@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))
    monkeypatch.setattr(api_inbox, "_pushed", {})
    monkeypatch.setattr(api_inbox, "_polled", {})


@pytest.fixture
def client(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver") as c:
        yield c


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


@pytest.fixture
def tok(client):
    out = {}
    for name in ("mira", "kostya", "lev"):
        out[name] = client.post("/api/auth/register", json={"login": name, "password": "secret-pass",
                                                            "device": {**DEV, "id": name}}).json()["session"]
    rid = client.post("/api/friends/requests", headers=h(out["mira"]), json={"username": "kostya"}).json()["request_id"]
    client.post(f"/api/friends/requests/{rid}/accept", headers=h(out["kostya"]))
    return out


def uid(con, name):
    return con.execute("SELECT id FROM users WHERE username = ?", (name,)).fetchone()["id"]


def setting(con, name, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts)"
                " VALUES (?, 'setting', ?, ?, 1, 0)", (uid(con, name), key, json.dumps(value)))


def play(con, name, ref="ym:1", playing=True, at=None):
    state = {"ref": ref, "is_playing": playing, "position_ms": 1000,
             "track": {"title": "Трек", "artist": "Артист", "duration_ms": 200_000}}
    con.execute("INSERT OR REPLACE INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?,?,?,?)",
                (uid(con, name), int(playing), at or now_ms(), json.dumps(state)))


def react(client, tok, who="mira", to="kostya", ref="ym:1", emoji="🔥"):
    return client.post("/api/reactions", headers=h(tok[who]), json={"to": to, "ref": ref, "emoji": emoji})


def suggest(client, tok, who="mira", to="kostya", track=TRACK):
    return client.post("/api/suggestions", headers=h(tok[who]), json={"to": to, "track": track})


def settle(done, tries=50):
    import time
    for _ in range(tries):
        if done():
            return
        time.sleep(0.02)


# --- реакции ---

def test_reaction_to_playing_track_reaches_inbox(client, con, tok):
    play(con, "kostya")
    r = react(client, tok)
    assert r.status_code == 201
    it = r.json()
    assert it["kind"] == "reaction" and it["emoji"] == "🔥" and it["from"]["username"] == "mira"
    assert it["track"] == {"ref": "ym:1", "title": "Трек", "artist": "Артист", "cover_url": None}
    got = client.get("/api/inbox", headers=h(tok["kostya"])).json()
    assert [i["id"] for i in got["items"]] == [it["id"]] and got["now"] > 0
    assert client.get("/api/inbox", headers=h(tok["mira"])).json()["items"] == []   # не отправителю


def test_reaction_only_to_friend(client, con, tok):
    play(con, "lev")
    assert react(client, tok, to="lev").json()["error"]["code"] == "not_friends"
    assert react(client, tok, to="mira").json()["error"]["code"] == "not_friends"          # себе нельзя
    assert react(client, tok, to="nobody_here").status_code == 404


def test_reaction_only_known_emoji(client, con, tok):
    play(con, "kostya")
    assert react(client, tok, emoji="💩").json()["error"]["code"] == "bad_emoji"
    assert react(client, tok, emoji="❤").json()["emoji"] == "❤️"   # сердце без VS16 — то же сердце


def test_reaction_only_to_current_or_recent_track(client, con, tok):
    play(con, "kostya", ref="ym:2")
    assert react(client, tok, ref="ym:1").json()["error"]["code"] == "not_playing"     # играет другой
    play(con, "kostya", playing=False, at=now_ms() - 11 * 60_000)
    assert react(client, tok).json()["error"]["code"] == "not_playing"                  # играл 11 минут назад
    play(con, "kostya", playing=False, at=now_ms() - 5 * 60_000)
    assert react(client, tok).status_code == 201                                        # 5 минут назад — можно


def test_reaction_to_track_just_switched_uses_plays(client, con, tok):
    play(con, "kostya", ref="ym:2")
    con.execute("INSERT INTO plays (user_id, ref, artist, context, played_at, listened_ms, scrobbled)"
                " VALUES (?, 'ym:1', 'Артист', NULL, ?, 1000, 0)", (uid(con, "kostya"), now_ms() - 60_000))
    r = client.post("/api/reactions", headers=h(tok["mira"]), json={"to": "kostya", "ref": "ym:1", "emoji": "👀",
                                                                    "track": TRACK})
    assert r.status_code == 201 and r.json()["track"] == TRACK
    setting(con, "kostya", "privacy.now_playing", "nobody")
    con.execute("DELETE FROM inbox")
    assert react(client, tok, emoji="👀").json()["error"]["code"] == "not_playing"


def test_reaction_respects_now_playing_privacy(client, con, tok):
    play(con, "kostya")
    setting(con, "kostya", "privacy.now_playing", "nobody")
    assert react(client, tok).json()["error"]["code"] == "not_playing"   # не видно — как будто не играет
    setting(con, "kostya", "privacy.now_playing", "friends")
    assert react(client, tok).status_code == 201


def test_reaction_not_more_often_than_30s(client, con, tok):
    play(con, "kostya")
    assert react(client, tok).status_code == 201
    r = react(client, tok, emoji="😂")
    assert r.status_code == 429 and r.json()["error"]["code"] == "too_often"


def test_blocked_friend_cannot_react(client, con, tok):
    play(con, "kostya")
    client.post("/api/users/mira/block", headers=h(tok["kostya"]))
    assert react(client, tok).status_code in (403, 404)


def test_reaction_bot_push_only_when_offline_and_enabled(client, con, tok):
    calls = []

    async def hook(tg_id, item):
        calls.append((tg_id, item["emoji"]))

    client.app.state.on_reaction = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    play(con, "kostya")
    react(client, tok)
    settle(lambda: calls)
    assert calls == [(77, "🔥")]
    con.execute("DELETE FROM inbox")
    api_inbox._pushed.clear()
    setting(con, "kostya", "notify.reactions", False)
    react(client, tok)
    settle(lambda: len(calls) > 1, tries=10)
    assert len(calls) == 1


def test_reaction_live_event_instead_of_push(client, con, tok):
    calls = []

    async def hook(tg_id, item):
        calls.append(tg_id)

    client.app.state.on_reaction = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    play(con, "kostya")
    with client.websocket_connect("/api/live", headers=h(tok["kostya"])) as ws:
        assert ws.receive_json()["type"] == "hello"
        react(client, tok)
        ev = ws.receive_json()
        assert ev["type"] == "inbox.item" and ev["item"]["emoji"] == "🔥"
    assert calls == []   # в сети — бот молчит


def test_reaction_no_push_while_recipient_polls(client, con, tok):
    calls = []

    async def hook(tg_id, item):
        calls.append(tg_id)

    client.app.state.on_reaction = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    play(con, "kostya")
    assert client.get("/api/inbox", headers=h(tok["kostya"])).status_code == 200   # Sonar открыт, опрашивает
    react(client, tok)
    settle(lambda: calls, tries=10)
    assert calls == []


def test_inbox_since_out_of_range_is_400(client, tok):
    r = client.get("/api/inbox?since=99999999999999999999", headers=h(tok["kostya"]))
    assert r.status_code == 400


# --- предложения ---

def test_suggestion_cleans_card_and_answer_once(client, con, tok):
    r = suggest(client, tok, track={**TRACK, "evil": 1, "kind": "playlist"})
    assert r.status_code == 201
    it = r.json()
    assert it["kind"] == "suggestion" and it["track"] == TRACK and it["answer"] is None
    a = client.post(f"/api/suggestions/{it['id']}/answer", headers=h(tok["kostya"]), json={"action": "next"})
    assert a.status_code == 200 and a.json()["answer"] == "next" and a.json()["updated_at"] > it["updated_at"]
    again = client.post(f"/api/suggestions/{it['id']}/answer", headers=h(tok["kostya"]), json={"action": "next"})
    assert again.status_code == 200 and again.json()["repeat"] is True                  # повтор — то же
    other = client.post(f"/api/suggestions/{it['id']}/answer", headers=h(tok["kostya"]), json={"action": "no"})
    assert other.status_code == 409 and other.json()["error"]["code"] == "answered"
    bad = client.post(f"/api/suggestions/{it['id']}/answer", headers=h(tok["kostya"]), json={"action": "later"})
    assert bad.json()["error"]["code"] == "bad_action"


def test_only_recipient_answers(client, tok):
    it = suggest(client, tok).json()
    r = client.post(f"/api/suggestions/{it['id']}/answer", headers=h(tok["mira"]), json={"action": "next"})
    assert r.status_code == 404


def test_suggestion_bad_track_and_not_friend(client, tok):
    assert suggest(client, tok, track={"ref": "ym:1"}).json()["error"]["code"] == "bad_track"
    assert suggest(client, tok, track="ym:1").json()["error"]["code"] == "bad_track"
    assert suggest(client, tok, to="lev").json()["error"]["code"] == "not_friends"


def test_suggestion_closed_by_privacy(client, con, tok):
    setting(con, "kostya", "privacy.queue_add", "nobody")
    r = suggest(client, tok)
    assert r.status_code == 403 and r.json()["error"]["code"] == "closed"
    setting(con, "kostya", "privacy.queue_add", False)          # старое булево — тоже «никто»
    assert suggest(client, tok).status_code == 403


def test_suggestions_daily_limit(client, con, tok):
    for _ in range(inbox.SUGGEST_DAILY):
        assert suggest(client, tok).status_code == 201
    assert suggest(client, tok).json()["error"]["code"] == "daily_limit"


# --- входящие ---

def test_inbox_since_and_retention_and_blocks(client, con, tok):
    a = suggest(client, tok).json()
    got = client.get(f"/api/inbox?since={a['updated_at']}", headers=h(tok["kostya"])).json()["items"]
    assert got == []                                                   # ничего нового после
    client.post(f"/api/suggestions/{a['id']}/answer", headers=h(tok["kostya"]), json={"action": "queue"})
    got = client.get(f"/api/inbox?since={a['updated_at']}", headers=h(tok["kostya"])).json()["items"]
    assert [i["answer"] for i in got] == ["queue"]                     # ответ пришёл как изменение
    con.execute("UPDATE inbox SET created_at = ?", (now_ms() - inbox.RETENTION_MS - 1,))
    assert client.get("/api/inbox", headers=h(tok["kostya"])).json()["items"] == []
    assert inbox.prune(con) == 1
    suggest(client, tok)
    client.post("/api/users/mira/block", headers=h(tok["kostya"]))
    assert client.get("/api/inbox", headers=h(tok["kostya"])).json()["items"] == []   # от заблокированных — нет


def test_old_suggestions_are_unavailable_in_both_directions_after_block(client, tok):
    to_kostya = suggest(client, tok).json()
    to_mira = suggest(client, tok, "kostya", "mira").json()
    assert client.post("/api/users/mira/block", headers=h(tok["kostya"])).status_code == 204
    for recipient, item in (("kostya", to_kostya), ("mira", to_mira)):
        auth = h(tok[recipient])
        assert client.get("/api/inbox", headers=auth).json()["items"] == []
        assert client.post(f"/api/suggestions/{item['id']}/answer", headers=auth, json={"action": "next"}).status_code == 404
        assert client.post(f"/api/inbox/{item['id']}/read", headers=auth).status_code == 404


def test_inbox_needs_session(client):
    assert client.get("/api/inbox").status_code == 401
    assert client.post("/api/reactions", json={}).status_code == 401
    assert client.post("/api/suggestions", json={}).status_code == 401


def test_reaction_screen_escapes_html():
    from sonar.bot import screens
    s = screens.reaction({"emoji": "🔥", "from": {"username": "mira", "display_name": "<b>M</b>"},
                          "track": {"title": "<i>T</i>", "artist": "A"}})
    assert "&lt;b&gt;M&lt;/b&gt;" in s.html and "&lt;i&gt;T&lt;/i&gt; — A" in s.html


def test_inbox_pair_cursor_keeps_equal_timestamps_at_page_boundary(client, con, tok):
    first = suggest(client, tok).json()
    con.execute("""
        INSERT INTO inbox (id, kind, from_id, to_id, body_json, answer, created_at, updated_at)
        SELECT ?, kind, from_id, to_id, body_json, answer, created_at, updated_at FROM inbox WHERE id = ?
        """, ("bulk-000", first["id"]))
    con.executemany("""
        INSERT INTO inbox (id, kind, from_id, to_id, body_json, answer, created_at, updated_at)
        SELECT ?, kind, from_id, to_id, body_json, answer, created_at, updated_at FROM inbox WHERE id = 'bulk-000'
        """, [(f"bulk-{i:03d}",) for i in range(1, 200)])
    headers = h(tok["kostya"])
    page = client.get("/api/inbox", headers=headers).json()["items"]
    assert len(page) == 200
    last = page[-1]
    params = {"since": last["updated_at"], "since_id": last["id"]}
    tail = client.get("/api/inbox", headers=headers, params=params).json()["items"]
    assert len(tail) == 1
    assert len({item["id"] for item in page + tail}) == 201
    assert not client.get("/api/inbox", headers=headers, params={"since": last["updated_at"]}).json()["items"]


@pytest.mark.parametrize("event", ["arrival", "answer"])
def test_poll_cursor_catches_later_event_in_same_millisecond(client, con, tok, monkeypatch, event):
    from types import SimpleNamespace

    # The next event's ID sorts behind the cursor. The recipient was disconnected, so only HTTP can recover it.
    ids = iter(["aaa_old", "zzz_seen", "bbb_late"])
    monkeypatch.setattr(inbox, "secrets", SimpleNamespace(token_urlsafe=lambda _: next(ids)))
    tick = now_ms()
    sender, recipient = uid(con, "mira"), uid(con, "kostya")
    body = {"to": "kostya", "track": TRACK}
    old, _ = inbox.suggest(con, sender, body, now=tick - 10)
    current, _ = inbox.suggest(con, sender, body, now=tick)
    headers = h(tok["kostya"])
    items = client.get("/api/inbox", headers=headers).json()["items"]
    assert items[-1]["id"] == current["id"]
    cursor = {"since": items[-1]["updated_at"], "since_id": items[-1]["id"]}
    if event == "arrival":
        expected, _ = inbox.suggest(con, sender, body, now=tick)
    else:
        expected, _ = inbox.answer(con, recipient, old["id"], "queue", now=tick)
    assert expected["id"] < cursor["since_id"]
    for params in [cursor, {"since": cursor["since"]}]:
        newer = client.get("/api/inbox", headers=headers, params=params).json()["items"]
        assert newer == [expected]


def test_read_is_independent_idempotent_and_only_for_recipient(client, con, tok):
    first = suggest(client, tok).json()
    play(con, "kostya")
    second = react(client, tok).json()
    assert first["read_at"] is None and second["read_at"] is None
    path = "/api/inbox/" + first["id"] + "/read"
    assert client.post(path, headers=h(tok["mira"])).status_code == 404
    assert client.post(path, headers=h(tok["lev"])).status_code == 404
    recipient = h(tok["kostya"])
    seen = client.post(path, headers=recipient).json()
    assert seen["read_at"] and seen["answer"] is None and seen["updated_at"] > second["updated_at"]
    assert client.post(path, headers=recipient).json() == seen
    assert client.get("/api/inbox", headers=recipient, params={"since": second["updated_at"]}).json()["items"] == [seen]
    answer = client.post("/api/suggestions/" + first["id"] + "/answer", headers=recipient, json={"action": "next"}).json()
    assert answer["read_at"] == seen["read_at"] and answer["answer"] == "next"
    assert client.get("/api/inbox", headers=recipient).json()["items"][0]["read_at"] is None
    con.execute("DELETE FROM inbox WHERE id = ?", (first["id"],))
    assert client.post(path, headers=recipient).status_code == 404
