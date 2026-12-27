"""Личные сообщения (docs/DM.md, API.md «Личные сообщения»): только друзья, правила ядра, живые события, 30 дней."""
import pytest
from fastapi.testclient import TestClient

from sonar import dm
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}


@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    # один цикл событий на весь тест: без `with` у каждого запроса свой цикл, и фоновые задачи (пуш ботом) пропадают
    with TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver") as c:
        yield c


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


@pytest.fixture
def tok(client):
    out = {}
    for name in ("mira", "kostya", "lev"):
        out[name] = client.post("/api/auth/register", json={"login": name, "password": "secret-pass", "device": {**DEV, "id": name}}).json()["session"]
    rid = client.post("/api/friends/requests", headers=h(out["mira"]), json={"username": "kostya"}).json()["request_id"]
    client.post(f"/api/friends/requests/{rid}/accept", headers=h(out["kostya"]))
    return out


def settle(client, done, tries=50):
    """Пуш ботом и живые события уходят фоновой задачей (api/dm.py `_keep`) — дать циклу TestClient их выполнить."""
    import time
    for _ in range(tries):
        if done():
            return
        time.sleep(0.02)


def thread(client, tok, a="mira", b="kostya"):
    return client.post("/api/dm/threads", headers=h(tok[a]), json={"username": b}).json()["id"]


def send(client, tok, who, tid, **body):
    return client.post(f"/api/dm/threads/{tid}/messages", headers=h(tok[who]), json=body)


def test_only_friends_can_write(client, con, tok):
    r = client.post("/api/dm/threads", headers=h(tok["mira"]), json={"username": "lev"})
    assert r.status_code == 403 and r.json()["error"]["code"] == "not_allowed"
    tid = thread(client, tok)
    assert thread(client, tok, "kostya", "mira") == tid   # тот же тред с обеих сторон
    # друг закрыл сообщения — следующее не уходит
    uid = con.execute("SELECT id FROM users WHERE username = 'kostya'").fetchone()["id"]
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'privacy.messages', '\"nobody\"', 1, 0)", (uid,))
    assert send(client, tok, "mira", tid, text="привет").json()["error"]["code"] == "not_allowed"


def test_text_rules_and_attachments(client, tok):
    tid = thread(client, tok)
    assert send(client, tok, "mira", tid, text="   ").json()["error"]["code"] == "empty"
    assert send(client, tok, "mira", tid, text="я" * 2001).json()["error"]["code"] == "too_long"
    assert send(client, tok, "mira", tid, attachments=[{"kind": "track", "ref": "sc:1", "title": "t"}] * 5).json()["error"]["code"] == "too_many_attachments"
    r = send(client, tok, "mira", tid, text="  лови  ", attachments=[{"kind": "track", "ref": "sc:1", "title": "zombie", "artist": "A", "evil": 1}, {"kind": "junk"}])
    assert r.status_code == 201
    m = r.json()
    assert m["text"] == "лови" and m["attachments"] == [{"kind": "track", "ref": "sc:1", "title": "zombie", "artist": "A", "cover_url": None}]
    assert m["from"] == "mira"


def test_same_client_id_not_duplicated(client, tok):
    tid = thread(client, tok)
    a = send(client, tok, "mira", tid, id="m_abcdef12", text="раз")
    b = send(client, tok, "mira", tid, id="m_abcdef12", text="раз")
    assert a.status_code == 201 and b.status_code == 200 and a.json()["id"] == b.json()["id"] == "m_abcdef12"
    assert len(client.get(f"/api/dm/threads/{tid}/messages", headers=h(tok["mira"])).json()["messages"]) == 1


def test_edit_delete_read_and_list(client, con, tok):
    tid = thread(client, tok)
    m = send(client, tok, "mira", tid, text="раз").json()
    assert client.patch(f"/api/dm/messages/{m['id']}", headers=h(tok["kostya"]), json={"text": "чужое"}).status_code == 404
    e = client.patch(f"/api/dm/messages/{m['id']}", headers=h(tok["mira"]), json={"text": "два"}).json()
    assert e["text"] == "два" and e["edited_at"]
    con.execute("UPDATE dm_messages SET sent_at = ? WHERE id = ?", (now_ms() - dm.EDIT_MS - 1, m["id"]))
    assert client.patch(f"/api/dm/messages/{m['id']}", headers=h(tok["mira"]), json={"text": "три"}).json()["error"]["code"] == "too_old"
    th = client.get("/api/dm/threads", headers=h(tok["kostya"])).json()["threads"][0]
    assert th["peer"]["username"] == "mira" and th["unread"] == 1
    client.post(f"/api/dm/threads/{tid}/read", headers=h(tok["kostya"]), json={"at": now_ms()})
    assert client.get("/api/dm/threads", headers=h(tok["kostya"])).json()["threads"][0]["unread"] == 0
    d = client.delete(f"/api/dm/messages/{m['id']}", headers=h(tok["mira"])).json()
    assert d["deleted"] and d["text"] == "" and d["attachments"] == []
    assert client.get(f"/api/dm/threads/{tid}/messages", headers=h(tok["lev"])).status_code == 404


def test_retention_30_days(con, client, tok):
    tid = thread(client, tok)
    m = send(client, tok, "mira", tid, text="старое").json()
    con.execute("UPDATE dm_messages SET sent_at = ? WHERE id = ?", (now_ms() - dm.RETENTION_MS - 1, m["id"]))
    send(client, tok, "mira", tid, text="новое")
    assert dm.prune(con) == 1
    texts = [x["text"] for x in client.get(f"/api/dm/threads/{tid}/messages", headers=h(tok["mira"])).json()["messages"]]
    assert texts == ["новое"]


def test_live_socket_gets_new_message(client, tok):
    tid = thread(client, tok)
    with client.websocket_connect("/api/live", headers=h(tok["kostya"])) as ws:
        assert ws.receive_json()["type"] == "hello"
        ws.send_json({"type": "ping", "t0": 5})
        pong = ws.receive_json()
        assert pong["type"] == "pong" and pong["t0"] == 5 and pong["server_ts"] > 0
        send(client, tok, "mira", tid, text="живое")
        ev = ws.receive_json()
        assert ev["type"] == "dm.message" and ev["message"]["text"] == "живое"


def test_live_socket_auth_by_first_message_and_reject(client, tok):
    with client.websocket_connect("/api/live") as ws:
        ws.send_json({"type": "auth", "token": tok["mira"]})
        assert ws.receive_json()["type"] == "hello"
    with client.websocket_connect("/api/live") as ws:
        ws.send_json({"type": "auth", "token": "nope"})
        with pytest.raises(Exception):
            ws.receive_json()


def test_push_by_bot_when_offline(client, con, tok):
    calls = []

    async def hook(tg_id, username, display, msg):
        calls.append((tg_id, username, msg["text"]))

    client.app.state.on_dm = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    tid = thread(client, tok)
    send(client, tok, "mira", tid, text="эй")
    send(client, tok, "mira", tid, text="эй2")   # второй — не чаще раза в 10 минут
    settle(client, lambda: calls)
    assert calls == [(77, "mira", "эй")]


def test_block_or_unfriend_closes_writing_and_editing(client, con, tok):
    tid = thread(client, tok)
    mid = send(client, tok, "kostya", tid, text="старое").json()["id"]
    assert client.post("/api/users/kostya/block", headers=h(tok["mira"])).status_code == 204
    assert send(client, tok, "kostya", tid, text="ещё").status_code == 403
    r = client.patch(f"/api/dm/messages/{mid}", headers=h(tok["kostya"]), json={"text": "гадость"})
    assert r.status_code == 403 and r.json()["error"]["code"] == "not_allowed"


def test_block_hides_both_open_threads_but_preserves_history(client, con, tok):
    tid = thread(client, tok)
    mid = send(client, tok, "kostya", tid, text="до").json()["id"]
    url = f"/api/dm/threads/{tid}"
    assert client.post("/api/users/kostya/block", headers=h(tok["mira"])).status_code == 204
    for who in ("mira", "kostya"):
        auth = h(tok[who])
        assert client.get("/api/dm/threads", headers=auth).json() == {"threads": []}
        assert client.get(url + "/messages", headers=auth).status_code == 403
        assert client.post(url + "/read", headers=auth, json={}).status_code == 403
    assert send(client, tok, "kostya", tid, text="до", id=mid).status_code == 403
    assert client.delete("/api/users/kostya/block", headers=h(tok["mira"])).status_code == 204
    assert client.get(url + "/messages", headers=h(tok["mira"])).json()["messages"][0]["id"] == mid
    assert send(client, tok, "kostya", tid, text="после").status_code == 403


def test_unfriended_cannot_write(client, con, tok):
    tid = thread(client, tok)
    client.delete("/api/friends/kostya", headers=h(tok["mira"]))
    assert send(client, tok, "mira", tid, text="эй").status_code == 403


def test_cursor_keeps_messages_with_same_millisecond(client, con, tok):
    tid = thread(client, tok)
    mira = con.execute("SELECT id FROM users WHERE username = 'mira'").fetchone()["id"]
    at = now_ms()
    for i in range(3):
        dm.send(con, mira, tid, {"id": f"m_same{i:04d}", "text": str(i)}, now=at)
    # Старые базы уже могут содержать совпадающие времена (новые отправки монотонны).
    con.execute("UPDATE dm_messages SET sent_at = ? WHERE thread_id = ?", (at, tid))
    first = dm.messages(con, mira, tid, limit=2)
    rest = dm.messages(con, mira, tid, before=first[0]["sent_at"], before_id=first[0]["id"], limit=2)
    assert [m["text"] for m in rest + first] == ["0", "1", "2"]


def test_live_socket_closes_when_session_revoked(client, con, tok):
    with client.websocket_connect("/api/live", headers=h(tok["kostya"])) as ws:
        assert ws.receive_json()["type"] == "hello"
        con.execute("UPDATE users SET banned = 1 WHERE username = 'kostya'")
        ws.send_json({"type": "ping", "t0": 1})
        with pytest.raises(Exception):
            ws.receive_json()


def test_live_socket_limit_per_user(client, tok, monkeypatch):
    from sonar import live
    monkeypatch.setattr(live, "PER_USER", 1)
    with client.websocket_connect("/api/live", headers=h(tok["mira"])) as ws:
        assert ws.receive_json()["type"] == "hello"
        with client.websocket_connect("/api/live", headers=h(tok["mira"])) as ws2:
            with pytest.raises(Exception):
                ws2.receive_json()


def test_live_socket_rejects_binary_frames(client, tok):
    with client.websocket_connect("/api/live", headers=h(tok["mira"])) as ws:
        assert ws.receive_json()["type"] == "hello"
        ws.send_bytes(b"\x00\x01")
        with pytest.raises(Exception):
            ws.receive_json()


def test_first_push_right_after_boot(client, con, tok, monkeypatch):
    """monotonic() от загрузки машины: на свежем раннере / контейнере он меньше PUSH_GAP_S — первый пуш всё равно уходит."""
    from sonar.api import dm as api_dm
    from types import SimpleNamespace
    # подменяем `time` только в модуле api/dm.py: глобальный time.monotonic нужен циклу событий
    monkeypatch.setattr(api_dm, "time", SimpleNamespace(monotonic=lambda: 5.0))
    calls = []

    async def hook(tg_id, username, display, msg):
        calls.append(msg["text"])

    client.app.state.on_dm = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    send(client, tok, "mira", thread(client, tok), text="рано")
    settle(client, lambda: calls)
    assert calls == ["рано"]


def test_bot_push_respects_notify_setting(client, con, tok):
    calls = []

    async def hook(tg_id, username, display, msg):
        calls.append(msg["text"])

    client.app.state.on_dm = hook
    con.execute("UPDATE users SET tg_id = 77 WHERE username = 'kostya'")
    uid = con.execute("SELECT id FROM users WHERE username = 'kostya'").fetchone()["id"]
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', 'notify.messages', 'false', 1, 0)", (uid,))
    send(client, tok, "mira", thread(client, tok), text="тихо")
    settle(client, lambda: calls, tries=10)
    assert calls == []


@pytest.mark.parametrize("count", [51, 101])
def test_message_page_flags_unread_gap_until_oldest_page(client, con, tok, count):
    tid = thread(client, tok)
    uid = con.execute("SELECT id FROM users WHERE username = 'kostya'").fetchone()[0]
    at = now_ms() - 10
    con.executemany("INSERT INTO dm_messages (id, thread_id, from_id, text, sent_at, deleted) VALUES (?, ?, ?, ?, ?, 0)",
                    [(f"m_{i:04d}", tid, uid, str(i), at) for i in range(count)])
    route = f"/api/dm/threads/{tid}"
    headers = h(tok["mira"])
    params = {}
    seen = []
    while True:
        page = client.get(route + "/messages", headers=headers, params=params).json()
        seen = page["messages"] + seen
        assert page["has_older"] == page["unread_before"]
        if not page["has_older"]:
            break
        first = page["messages"][0]
        params = {"before": first["sent_at"], "before_id": first["id"]}
        assert client.get("/api/dm/threads", headers=headers).json()["threads"][0]["unread"] == count
    assert [int(m["text"]) for m in seen] == list(range(count))
    assert client.post(route + "/read", headers=headers, json={"at": seen[-1]["sent_at"]}).json()["at"] == at
    assert client.get("/api/dm/threads", headers=headers).json()["threads"][0]["unread"] == 0


def test_read_of_fetched_page_does_not_read_message_sent_same_tick(client, con, tok, monkeypatch):
    tid = thread(client, tok)
    at = now_ms()
    monkeypatch.setattr(dm, 'now_ms', lambda: at)
    route = f'/api/dm/threads/{tid}'
    owner = h(tok['mira'])
    send(client, tok, 'kostya', tid, text='got page')
    first = client.get(route + '/messages', headers=owner).json()['messages'][-1]
    # Another message arrives between the completed GET and the POST /read, with the wall clock frozen.
    send(client, tok, 'kostya', tid, text='not loaded yet')
    def mark(at):
        return client.post(route + '/read', headers=owner, json={'at': at}).json()['at']

    def unread():
        return client.get('/api/dm/threads', headers=owner).json()['threads'][0]['unread']

    assert mark(first['sent_at']) == first['sent_at']
    assert unread() == 1
    last = client.get(route + '/messages', headers=owner).json()['messages'][-1]
    assert last['text'] == 'not loaded yet'
    assert mark(last['sent_at']) == last['sent_at']
    assert unread() == 0
    send(client, tok, 'kostya', tid, text='after receipt')
    assert unread() == 1


@pytest.mark.parametrize("action", ["open", "send", "edit", "read"])
@pytest.mark.parametrize("change", ["logout", "relogin"])
def test_delayed_dm_operation_stays_in_its_original_session(client, con, tok, monkeypatch, change, action):
    from sonar import sessions
    from sonar.api import dm as api_dm

    auth = h(tok["mira"])
    previous = sessions.app_session(con, tok["mira"])
    assert previous
    tid = thread(client, tok) if action != "open" else None
    if action in ("edit", "read"):
        mid = send(client, tok, "mira" if action == "edit" else "kostya", tid, text="начало").json()["id"]
    data = {"text": "отложено", "username": "kostya"}
    emitted, replacement = [], []
    monkeypatch.setattr(api_dm, "_publish", lambda *args, **kwargs: emitted.append(True))
    original = api_dm.small_body

    def rows():
        return {table: [tuple(row) for row in con.execute(f"SELECT * FROM {table} ORDER BY 1,2")]
                for table in ("dm_threads", "dm_members", "dm_messages", "dm_attachments")}

    before = rows()

    async def delayed(request):
        payload = await original(request)
        if change == "logout":
            sessions.drop(con, previous.id)
        else:
            device = sessions.DeviceInfo(previous.device_id, "новый вход", previous.platform)
            replacement.append(sessions.create(con, previous.user_id, device))
        return payload

    monkeypatch.setattr(api_dm, "small_body", delayed)
    if action == "open":
        response = client.post("/api/dm/threads", headers=auth, json=data)
    elif action == "edit":
        response = client.patch(f"/api/dm/messages/{mid}", headers=auth, json=data)
    else:
        route = "read" if action == "read" else "messages"
        response = client.post(f"/api/dm/threads/{tid}/{route}", headers=auth, json=data)
    assert response.status_code == 401
    assert rows() == before and not emitted
    assert sessions.app_session(con, tok["mira"]) is None
    if replacement:
        assert client.get("/api/dm/threads", headers=h(replacement[0])).status_code == 200


def test_replayed_message_rejects_different_body_and_author(client, con, tok):
    tid = thread(client, tok)
    body = {"id": "m_replay001", "text": "до обрыва"}
    original = send(client, tok, "mira", tid, **body)
    assert original.status_code == 201
    assert send(client, tok, "mira", tid, **body).json() == original.json()
    for actor, changed in [
        ("mira", {"text": "другое"}),
        ("mira", {"attachments": [{"kind": "track", "ref": "sc:3", "title": "a"}]}),
        ("kostya", {}),
    ]:
        result = send(client, tok, actor, tid, **(body | changed))
        assert result.status_code == 409
    assert con.execute("SELECT COUNT(*) FROM dm_messages WHERE thread_id=?", (tid,)).fetchone()[0] == 1


def test_page_cursor_survives_insert_and_removed_boundary(client, con, tok):
    tid = thread(client, tok)
    user = con.execute("SELECT id FROM users WHERE username='mira'").fetchone()[0]
    ids = [f"m_page_{n:04}" for n in range(dm.PAGE * 2)]
    con.executemany("INSERT INTO dm_messages (id, thread_id, from_id, text, sent_at, deleted) VALUES (?,?,?,?,?,0)",
                    [(mid, tid, user, str(i), 100) for i, mid in enumerate(ids)])
    first = dm.message_page(con, user, tid, None, dm.PAGE, None)
    pivot = first["messages"][0]
    assert first["has_older"]
    con.execute("DELETE FROM dm_messages WHERE id=?", (pivot["id"],))
    dm.send(con, user, tid, {"id": "m_page_new", "text": "новое"}, now=105)
    older = dm.message_page(con, user, tid, pivot["sent_at"], dm.PAGE, pivot["id"])
    assert not older["has_older"]
    assert [m["id"] for m in older["messages"] + first["messages"]] == ids


def test_receipt_replays_original_command_without_reverting_edit(client, con, tok):
    tid = thread(client, tok)
    user = con.execute("SELECT id FROM users WHERE username='mira'").fetchone()[0]
    body = {"id": "m_beforeedit", "text": "черновик"}
    original, fresh = dm.send(con, user, tid, body)
    assert fresh
    edited = dm.edit(con, user, original["id"], "исправлено")
    assert dm.send(con, user, tid, body) == (edited, False)
    dm.delete(con, user, original["id"])
    assert con.execute("SELECT COUNT(*) FROM dm_receipts").fetchone()[0] == 0
    with pytest.raises(dm.DMError) as error:
        dm.send(con, user, tid, body)
    assert error.value.status == 409
    assert dm.get_message(con, original["id"])["deleted"]


def test_page_queries_are_bounded_at_full_limit(client, con, tok):
    tid = thread(client, tok)
    user = con.execute("SELECT id FROM users WHERE username='mira'").fetchone()[0]
    for i in range(dm.PAGE):
        dm.send(con, user, tid, {"text": str(i), "attachments": [{"kind": "track", "ref": f"sc:{i}", "title": str(i)}]})
    queries = []
    con.set_trace_callback(lambda sql: queries.append(1) if sql.lstrip().upper().startswith("SELECT") else None)
    try:
        page = dm.message_page(con, user, tid, None, dm.PAGE, None)
    finally:
        con.set_trace_callback(None)
    assert [(m["from"], m["text"], m["attachments"][0]["ref"]) for m in page["messages"]] == [
        ("mira", str(i), f"sc:{i}") for i in range(dm.PAGE)]
    assert len(queries) <= 6
