"""Комнаты совместного прослушивания (docs/ROOMS.md, API.md «Комнаты»): ядро, REST и протокол `room.*` по `WS /api/live`.
Ядро — порт `room-core.ts` / `RoomCore.swift`; тесты те же по смыслу, что `room-core.test.ts`."""
import json
import time

import pytest
from fastapi.testclient import TestClient

from sonar import rooms
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}
NOW = 1_000_000


# ---- ядро ----

def member(name):
    return {"username": name, "display_name": name, "avatar_url": None}


def fresh(queue=("sc:1", "sc:2", "sc:3"), members=("kostya", "lev", "dasha")):
    """mira — хост и лидер; kostya — диджей; lev, dasha — слушатели."""
    room = rooms.new_room("r1", member("mira"), NOW)
    room["members"] = [member("mira"), *(member(m) for m in members)]
    room["djs"] = ["kostya"]
    room["queue"] = [{"ref": r, "added_by": "mira"} for r in queue]
    return room


def op(room, by, kind, now=NOW, **kw):
    return rooms.apply_op(room, by, {"type": kind, **kw}, now)


def ok(res):
    new, err = res
    assert err is None and new is not None, err
    return new


def err(res):
    new, code = res
    assert new is None
    return code


def test_new_room_is_paused_host_leads():
    room = rooms.new_room("r1", member("mira"), NOW)
    assert (room["host"], room["leader"], room["playing"], room["rev"], room["closed"]) == ("mira", "mira", False, 1, False)
    assert room["anchor"] == {"server_ts_ms": NOW, "position_ms": 0} and room["pos"] == 0


def test_roles():
    room = fresh()
    assert rooms.roles_of(room, "mira") == ["host", "leader"]
    assert rooms.roles_of(room, "kostya") == ["dj"]
    assert rooms.roles_of(room, "lev") == ["listener"]
    assert rooms.roles_of(room, "stranger") == []
    assert rooms.can_control(room, "mira") and not rooms.can_control(room, "kostya")
    assert rooms.can_edit_queue(room, "kostya") and not rooms.can_edit_queue(room, "lev")
    assert rooms.can_manage_roles(room, "mira") and not rooms.can_manage_roles(room, "kostya")


def test_only_leader_controls_playback():
    room = fresh()
    for who in ("kostya", "lev"):
        for kind, kw in (("play", {}), ("seek", {"position_ms": 5}), ("next", {}), ("prev", {}), ("jump", {"index": 1})):
            assert err(op(room, who, kind, **kw)) == "forbidden", (who, kind)
    assert err(op(room, "stranger", "play")) == "not_member"


def test_every_accepted_op_bumps_rev_and_does_not_mutate():
    room = fresh()
    snapshot = json.dumps(room, sort_keys=True)
    new = ok(op(room, "mira", "play"))
    assert new["rev"] == room["rev"] + 1 and json.dumps(room, sort_keys=True) == snapshot


def test_play_pause_seek_anchor():
    room = fresh()
    playing = ok(op(room, "mira", "play", now=NOW + 10))
    assert playing["playing"] and playing["anchor"] == {"server_ts_ms": NOW + 10, "position_ms": 0}
    assert rooms.anchor_position(playing, NOW + 2010) == 2000
    paused = ok(op(playing, "mira", "pause", now=NOW + 2010, position_ms=2000))
    assert not paused["playing"] and rooms.anchor_position(paused, NOW + 99999) == 2000
    sought = ok(op(paused, "mira", "seek", now=NOW + 3000, position_ms=30_000))
    assert sought["anchor"] == {"server_ts_ms": NOW + 3000, "position_ms": 30_000} and not sought["playing"]
    resumed = ok(op(sought, "mira", "play", now=NOW + 4000, position_ms=1000))
    assert resumed["playing"] and resumed["anchor"]["position_ms"] == 1000


def test_play_resumes_from_anchor_position():
    paused = ok(op(fresh(), "mira", "seek", position_ms=7000))
    assert ok(op(paused, "mira", "play", now=NOW + 5))["anchor"] == {"server_ts_ms": NOW + 5, "position_ms": 7000}


def test_noop_cases():
    room = fresh()
    assert err(op(room, "mira", "pause", position_ms=0)) == "noop"           # уже на паузе
    playing = ok(op(room, "mira", "play"))
    assert err(op(playing, "mira", "play")) == "noop"                        # уже играет, позиции нет
    assert err(op(room, "mira", "queue.move", **{"from": 1, "to": 1})) == "noop"
    assert err(op(room, "mira", "leader.set", username="mira")) == "noop"
    assert err(op(room, "mira", "dj.set", username="kostya", on=True)) == "noop"
    assert err(op(room, "mira", "dj.set", username="lev", on=False)) == "noop"
    assert err(op(room, "lev", "suggest", ref="sc:9")) == "noop"             # предложение состояния не меняет


def test_next_prev_jump_start_in_future():
    room = fresh()
    nxt = ok(op(room, "mira", "next", now=NOW + 100))
    assert nxt["pos"] == 1 and nxt["anchor"] == {"server_ts_ms": NOW + 100 + rooms.START_DELAY_MS, "position_ms": 0}
    jumped = ok(op(room, "mira", "jump", now=NOW, index=2))
    assert jumped["pos"] == 2 and jumped["anchor"]["server_ts_ms"] == NOW + rooms.START_DELAY_MS
    assert err(op(jumped, "mira", "next")) == "bad_index"                    # дальше очереди нет
    assert err(op(room, "mira", "jump", index=3)) == "bad_index"
    assert err(op(room, "mira", "jump", index=-1)) == "bad_index"


def test_prev_after_three_seconds_restarts_track():
    on_second = ok(op(fresh(), "mira", "jump", index=1))
    playing = ok(op(on_second, "mira", "play", now=NOW, position_ms=0))
    restart = ok(op(playing, "mira", "prev", now=NOW + 3001))
    assert restart["pos"] == 1 and restart["anchor"] == {"server_ts_ms": NOW + 3001, "position_ms": 0} and restart["playing"]
    back = ok(op(playing, "mira", "prev", now=NOW + 3000))                   # ровно 3 с — ещё предыдущий
    assert back["pos"] == 0 and back["anchor"]["server_ts_ms"] == NOW + 3000 + rooms.START_DELAY_MS


def test_prev_on_first_track_restarts():
    room = ok(op(fresh(), "mira", "play", now=NOW, position_ms=500))
    new = ok(op(room, "mira", "prev", now=NOW + 100))
    assert new["pos"] == 0 and new["anchor"]["position_ms"] == 0 and new["anchor"]["server_ts_ms"] == NOW + 100


def test_queue_edit_rights_and_playing_track_cannot_be_removed():
    room = fresh()
    added = ok(op(room, "kostya", "queue.add", ref="sc:4"))
    assert added["queue"][-1] == {"ref": "sc:4", "added_by": "kostya", "entry_id": f'r{added["rev"]}'}
    assert err(op(room, "lev", "queue.add", ref="sc:4")) == "forbidden"
    assert err(op(room, "lev", "queue.remove", index=1)) == "forbidden"
    assert err(op(room, "mira", "queue.remove", index=0)) == "bad_index"      # играет
    assert err(op(room, "mira", "queue.remove", index=9)) == "bad_index"
    on_two = ok(op(room, "mira", "jump", index=2))
    removed = ok(op(on_two, "kostya", "queue.remove", index=0))
    assert [q["ref"] for q in removed["queue"]] == ["sc:2", "sc:3"] and removed["pos"] == 1
    after = ok(op(room, "mira", "queue.remove", index=2))
    assert after["pos"] == 0 and len(after["queue"]) == 2


def test_queue_limit():
    room = fresh(queue=[f"sc:{i}" for i in range(rooms.QUEUE_MAX)])
    assert err(op(room, "mira", "queue.add", ref="sc:x")) == "full"


def test_moved_pos_and_queue_move_keeps_playing_track():
    assert rooms.moved_pos(2, 2, 0) == 0     # едем сами
    assert rooms.moved_pos(2, 0, 2) == 1     # трек перед нами уехал за нас
    assert rooms.moved_pos(2, 0, 1) == 2
    assert rooms.moved_pos(1, 3, 0) == 2     # трек из-за нас встал перед нами
    assert rooms.moved_pos(1, 3, 2) == 1
    room = ok(op(fresh(), "mira", "jump", index=1))
    moved = ok(op(room, "kostya", "queue.move", **{"from": 0, "to": 2}))
    assert [q["ref"] for q in moved["queue"]] == ["sc:2", "sc:3", "sc:1"] and moved["pos"] == 0
    assert moved["queue"][moved["pos"]]["ref"] == "sc:2"
    assert err(op(room, "mira", "queue.move", **{"from": 0, "to": 5})) == "bad_index"


def test_leader_and_dj_management():
    room = fresh()
    new = ok(op(ok(op(room, "mira", "play", now=NOW)), "mira", "leader.set", now=NOW + 4000, username="lev"))
    assert new["leader"] == "lev" and new["anchor"] == {"server_ts_ms": NOW + 4000, "position_ms": 4000} and new["playing"]
    assert err(op(room, "mira", "leader.set", username="ghost")) == "no_user"
    assert err(op(room, "mira", "dj.set", username="ghost", on=True)) == "no_user"
    assert err(op(room, "lev", "leader.set", username="lev")) == "forbidden"
    assert err(op(room, "kostya", "dj.set", username="lev", on=True)) == "forbidden"
    assert ok(op(room, "mira", "dj.set", username="lev", on=True))["djs"] == ["kostya", "lev"]
    assert ok(op(room, "mira", "dj.set", username="kostya", on=False))["djs"] == []
    # Передача смены трека не передаёт управление ролями.
    assert err(op(new, "lev", "dj.set", username="dasha", on=True)) == "forbidden"
    assert ok(op(new, "mira", "dj.set", username="dasha", on=True))["djs"] == ["kostya", "dasha"]


def test_leader_leaves_host_takes_remote_at_same_second():
    led = ok(op(ok(op(fresh(), "mira", "play", now=NOW)), "mira", "leader.set", now=NOW + 1000, username="lev"))
    left = ok(op(led, "lev", "leave", now=NOW + 6000))
    assert left["leader"] == "mira" and [m["username"] for m in left["members"]] == ["mira", "kostya", "dasha"]
    assert left["anchor"] == {"server_ts_ms": NOW + 6000, "position_ms": 6000} and left["playing"] and not left["closed"]


def test_listener_and_dj_leave():
    left = ok(op(fresh(), "kostya", "leave"))
    assert left["djs"] == [] and "kostya" not in [m["username"] for m in left["members"]] and left["leader"] == "mira"
    assert err(op(left, "kostya", "play")) == "not_member"


def test_host_leave_and_close_close_the_room():
    room = ok(op(fresh(), "mira", "play"))
    left = ok(op(room, "mira", "leave"))
    assert left["closed"] and not left["playing"] and "mira" not in [m["username"] for m in left["members"]]
    closed = ok(op(room, "mira", "close"))
    assert closed["closed"] and not closed["playing"] and len(closed["members"]) == 4
    assert err(op(room, "kostya", "close")) == "forbidden"
    assert err(op(closed, "mira", "play")) == "closed"
    assert err(op(closed, "lev", "leave")) == "closed"


def test_join_rules_and_limit():
    room = rooms.new_room("r1", member("mira"), NOW)
    join = lambda r, name, limit=4: rooms.apply_op(r, name, {"type": "join", "member": member(name)}, NOW, limit)
    for name in ("a", "b", "c"):
        room = ok(join(room, name))
    assert len(room["members"]) == 4
    assert err(join(room, "d")) == "full"
    assert err(join(room, "a")) == "noop"
    assert err(rooms.apply_op(room, "d", {"type": "join", "member": member("e")}, NOW)) == "forbidden"
    assert len(ok(join(room, "d", rooms.room_limit(True)))["members"]) == 5
    assert (rooms.room_limit(False), rooms.room_limit(True)) == (4, 8)
    assert rooms.limits() == {"free": 4, "deep": 8}


def test_parse_op():
    assert rooms.parse_op({"type": "play"}) == {"type": "play", "position_ms": None}
    assert rooms.parse_op({"type": "play", "position_ms": 1500.6, "x": 1}) == {"type": "play", "position_ms": 1501}
    assert rooms.parse_op({"type": "pause"}) is None
    assert rooms.parse_op({"type": "seek", "position_ms": -1}) is None
    assert rooms.parse_op({"type": "seek", "position_ms": True}) is None
    assert rooms.parse_op({"type": "jump", "index": 1.5}) is None
    assert rooms.parse_op({"type": "jump", "index": 2.0}) == {"type": "jump", "index": 2}
    assert rooms.parse_op({"type": "queue.add", "ref": "x" * 201}) is None
    assert rooms.parse_op({"type": "queue.add", "ref": "  sc:1 "}) == {"type": "queue.add", "ref": "sc:1"}
    assert rooms.parse_op({"type": "queue.move", "from": 0, "to": 1}) == {"type": "queue.move", "from": 0, "to": 1}
    assert rooms.parse_op({"type": "dj.set", "username": "@Lev", "on": "yes"}) is None
    assert rooms.parse_op({"type": "dj.set", "username": "@Lev", "on": True}) == {"type": "dj.set", "username": "lev", "on": True}
    assert rooms.parse_op({"type": "join"}) is None and rooms.parse_op({"type": "nuke"}) is None and rooms.parse_op("x") is None


# ---- REST и протокол ----

@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=1000, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver") as c:
        yield c


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


def register(client, name):
    return client.post("/api/auth/register", json={"login": name, "password": "secret-pass", "device": {**DEV, "id": name}}).json()["session"]


def befriend(client, tok, a, b):
    rid = client.post("/api/friends/requests", headers=h(tok[a]), json={"username": b}).json()["request_id"]
    assert client.post(f"/api/friends/requests/{rid}/accept", headers=h(tok[b])).status_code == 200


@pytest.fixture
def tok(client):
    """mira дружит с kostya, lev и nik; dasha ей не друг."""
    out = {name: register(client, name) for name in ("mira", "kostya", "lev", "dasha", "nik")}
    for friend in ("kostya", "lev", "nik"):
        befriend(client, out, "mira", friend)
    return out


def uid(con, name):
    return con.execute("SELECT id FROM users WHERE username = ?", (name,)).fetchone()["id"]


def put_setting(con, name, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', ?, ?, 1, 0)",
                (uid(con, name), key, json.dumps(value)))


def make_room(client, tok, invite=(), who="mira"):
    r = client.post("/api/rooms", headers=h(tok[who]), json={"invite": list(invite)})
    assert r.status_code == 201, r.text
    return r.json()


def err_code(r):
    return r.json()["error"]["code"]


_SOCKETS = []


@pytest.fixture(autouse=True)
def close_sockets(client):
    """Сокеты, открытые тестом, закрываются до остановки приложения (иначе `with TestClient` ждёт их вечно)."""
    yield
    while _SOCKETS:
        try:
            _SOCKETS.pop().__exit__(None, None, None)
        except Exception:  # noqa: BLE001 — уже закрыт тестом
            pass


def open_ws(client, tok, who):
    cm = client.websocket_connect("/api/live", headers=h(tok[who]))
    ws = cm.__enter__()
    _SOCKETS.append(cm)
    assert ws.receive_json()["type"] == "hello"
    return ws


def join(ws, room_id):
    ws.send_json({"type": "room.join", "room": room_id})
    return ws.receive_json()


def send_op(ws, room_id, **o):
    ws.send_json({"type": "room.op", "room": room_id, "op": o, "client_rev": 0})


def quiet(ws):
    """Ничего лишнего не пришло: следующий ответ — `pong`, а не состояние или ошибка."""
    ws.send_json({"type": "ping", "t0": 42})
    msg = ws.receive_json()
    assert msg["type"] == "pong" and msg["t0"] == 42, msg


def test_create_room_snapshot(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    assert room["host"] == "mira" and room["leader"] == "mira" and room["djs"] == [] and room["queue"] == []
    assert [m["username"] for m in room["members"]] == ["mira"] and room["members"][0]["display_name"]
    assert (room["playing"], room["rev"], room["closed"], room["pos"]) == (False, 1, False, 0)
    assert room["anchor"]["position_ms"] == 0 and abs(room["anchor"]["server_ts_ms"] - now_ms()) < 5000
    assert set(room) == {"id", "host", "leader", "djs", "members", "queue", "pos", "playing", "speed", "anchor", "rev", "closed"}
    assert con.execute("SELECT user_id FROM room_invites WHERE room_id = ?", (room["id"],)).fetchone()["user_id"] == uid(con, "kostya")


def test_one_open_room_per_host(client, tok):
    room = make_room(client, tok)
    r = client.post("/api/rooms", headers=h(tok["mira"]), json={})
    assert r.status_code == 409 and err_code(r) == "already_open"
    with_ws = open_ws(client, tok, "mira")
    join(with_ws, room["id"])
    send_op(with_ws, room["id"], type="close")
    assert with_ws.receive_json()["room"]["closed"]
    make_room(client, tok)   # прошлая закрыта — можно новую


def test_invite_rules_on_create(client, tok, con):
    r = client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["dasha"]})
    assert r.status_code == 403 and err_code(r) == "not_allowed"               # не друг
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["ghost"]})) == "not_found"
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["mira"]})) == "self"
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": "kostya"})) == "bad_request"
    # один плохой — комнаты нет вовсе
    assert client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["kostya", "dasha"]}).status_code == 403
    assert con.execute("SELECT COUNT(*) FROM rooms").fetchone()[0] == 0
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": [f"u{i}" for i in range(8)]})) == "too_many"


def test_invite_blocked_either_way(client, tok):
    client.post("/api/users/nik/block", headers=h(tok["mira"]))
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["nik"]})) == "not_allowed"
    client.delete("/api/users/nik/block", headers=h(tok["mira"]))
    client.post("/api/users/mira/block", headers=h(tok["nik"]))               # теперь заблокировал он
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["nik"]})) == "not_allowed"


def test_invite_respects_room_invites_privacy(client, tok, con):
    put_setting(con, "kostya", "privacy.room_invites", "nobody")
    assert err_code(client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": ["kostya"]})) == "not_allowed"
    put_setting(con, "kostya", "privacy.room_invites", "friends")
    put_setting(con, "lev", "privacy.room_invites", "everyone")
    make_room(client, tok, ["kostya", "lev"])


def test_invite_endpoint(client, tok, con):
    room = make_room(client, tok)
    url = f"/api/rooms/{room['id']}/invite"
    assert client.post(url, headers=h(tok["mira"]), json={"username": "@Kostya"}).json() == {"username": "kostya", "sent": True}
    assert err_code(client.post(url, headers=h(tok["mira"]), json={"username": "dasha"})) == "not_allowed"
    assert err_code(client.post(url, headers=h(tok["mira"]), json={})) == "bad_request"
    assert client.post(url, headers=h(tok["kostya"]), json={"username": "lev"}).status_code == 404   # kostya ещё не в комнате
    assert client.post(url, headers=h(tok["mira"]), json={"username": "mira"}).status_code == 400
    # приглашённый — участник: звать повторно некого
    ws = open_ws(client, tok, "kostya")
    join(ws, room["id"])
    assert client.post(url, headers=h(tok["mira"]), json={"username": "kostya"}).json()["sent"] is False
    # участник зовёт своих друзей: kostya дружит с lev?
    befriend(client, tok, "kostya", "lev")
    assert client.post(url, headers=h(tok["kostya"]), json={"username": "lev"}).json()["sent"] is True
    wm = open_ws(client, tok, "mira")
    join(wm, room["id"])
    send_op(wm, room["id"], type="close")
    assert wm.receive_json()["room"]["closed"]
    r = client.post(url, headers=h(tok["mira"]), json={"username": "nik"})
    assert r.status_code == 409 and err_code(r) == "closed"


def test_invite_to_full_room(client, tok):
    room = make_room(client, tok, ["kostya", "lev", "nik"])
    wss = {n: open_ws(client, tok, n) for n in ("mira", "kostya", "lev", "nik")}
    for n in wss:
        join(wss[n], room["id"])
    befriend(client, tok, "kostya", "dasha")
    r = client.post(f"/api/rooms/{room['id']}/invite", headers=h(tok["kostya"]), json={"username": "dasha"})
    assert r.status_code == 409 and err_code(r) == "full"


def test_invite_event_reaches_invitee(client, tok):
    ws = open_ws(client, tok, "kostya")
    room = make_room(client, tok, ["kostya"])
    assert ws.receive_json() == {"type": "room.invite", "room_id": room["id"], "from": "mira"}
    client.post(f"/api/rooms/{room['id']}/invite", headers=h(tok["mira"]), json={"username": "lev"})
    ws2 = open_ws(client, tok, "lev")
    quiet(ws2)    # приглашение до подключения не повторяется — его читают через GET /rooms


def test_get_room_and_list(client, tok):
    room = make_room(client, tok, ["kostya"])
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["mira"])).json() == room
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["kostya"])).status_code == 404   # приглашён, но не вошёл
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["lev"])).status_code == 404
    assert client.get("/api/rooms/r_nope", headers=h(tok["mira"])).status_code == 404
    assert client.get("/api/rooms").status_code == 401
    mine = client.get("/api/rooms", headers=h(tok["mira"])).json()
    assert mine == {"rooms": [room], "invites": []}
    assert client.get("/api/rooms", headers=h(tok["kostya"])).json() == {"rooms": [], "invites": [{"room_id": room["id"], "from": "mira"}]}


def test_config_has_room_limit(client):
    config = client.get("/api/config").json()
    assert config["room_limit"] == {"free": 4, "deep": 8}
    assert config["room_blend_version"] == 1


def test_join_requires_invite(client, tok):
    room = make_room(client, tok, ["kostya"])
    ws = open_ws(client, tok, "lev")
    assert join(ws, room["id"]) == {"type": "room.error", "room": room["id"], "code": "not_member"}
    assert join(ws, "r_unknown")["code"] == "not_member"
    quiet(ws)


def test_join_flow_and_state_broadcast(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    first = join(wm, room["id"])
    assert first["type"] == "room.state" and first["room"] == room                 # участник: снимок без rev + 1
    state = join(wk, room["id"])
    assert state["type"] == "room.state" and state["room"]["rev"] == 2
    assert [m["username"] for m in state["room"]["members"]] == ["mira", "kostya"]
    assert wm.receive_json() == state                                              # хозяин видит нового участника
    assert con.execute("SELECT COUNT(*) FROM room_invites").fetchone()[0] == 0     # приглашение потрачено
    assert join(wk, room["id"])["room"]["rev"] == 2                                # повторный join — тот же снимок
    quiet(wm)


def test_op_broadcasts_state_with_next_rev(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    send_op(wm, room["id"], type="queue.add", ref="sc:1")
    a, b = wm.receive_json(), wk.receive_json()
    assert a == b and a["room"]["rev"] == 3 and a["room"]["queue"] == [{"ref": "sc:1", "added_by": "mira", "entry_id": "r3"}]
    send_op(wm, room["id"], type="play")
    st = wm.receive_json()["room"]
    wk.receive_json()
    assert st["rev"] == 4 and st["playing"]
    row = con.execute("SELECT rev, playing, pos FROM rooms WHERE id = ?", (room["id"],)).fetchone()
    assert (row["rev"], row["playing"], row["pos"]) == (4, 1, 0)
    assert [r["ref"] for r in con.execute("SELECT ref FROM room_queue WHERE room_id = ?", (room["id"],))] == ["sc:1"]


def test_forbidden_for_listener_and_noop_is_silent(client, tok):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    send_op(wk, room["id"], type="play")
    assert wk.receive_json() == {"type": "room.error", "room": room["id"], "code": "forbidden"}
    quiet(wm)                                                                      # другим — ничего
    send_op(wm, room["id"], type="pause", position_ms=0)                           # уже на паузе — noop
    quiet(wm)
    quiet(wk)
    send_op(wm, room["id"], type="jump", index=4)
    assert wm.receive_json()["code"] == "bad_index"
    wm.send_json({"type": "room.op", "room": room["id"], "op": {"type": "seek", "position_ms": -5}})  # мусор — игнор
    wm.send_json({"type": "room.op", "room": room["id"], "op": "nope"})
    wm.send_json({"type": "room.op", "op": {"type": "play"}})
    quiet(wm)


def test_roles_over_socket(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    send_op(wk, room["id"], type="queue.add", ref="sc:1")
    assert wk.receive_json()["code"] == "forbidden"
    send_op(wm, room["id"], type="dj.set", username="kostya", on=True)
    wm.receive_json(), wk.receive_json()
    assert con.execute("SELECT dj FROM room_members WHERE user_id = ?", (uid(con, "kostya"),)).fetchone()["dj"] == 1
    send_op(wk, room["id"], type="queue.add", ref="sc:1")
    assert wk.receive_json()["room"]["queue"][0]["added_by"] == "kostya"
    wm.receive_json()
    send_op(wm, room["id"], type="leader.set", username="ghost")
    assert wm.receive_json()["code"] == "no_user"
    send_op(wm, room["id"], type="leader.set", username="kostya")
    assert wm.receive_json()["room"]["leader"] == "kostya"
    wk.receive_json()
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["kostya"])).json()["leader"] == "kostya"


def test_leader_leaves_then_host_leads(client, tok, con):
    room = make_room(client, tok, ["kostya", "lev"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    wl = open_ws(client, tok, "lev")
    for ws in (wm, wk, wl):
        join(ws, room["id"])
    wm.receive_json(), wm.receive_json(), wk.receive_json()
    send_op(wm, room["id"], type="leader.set", username="kostya")
    for ws in (wm, wk, wl):
        assert ws.receive_json()["room"]["leader"] == "kostya"
    wk.send_json({"type": "room.leave", "room": room["id"]})
    for ws in (wm, wk, wl):                                                        # вышедший тоже видит свой выход
        st = ws.receive_json()["room"]
    assert st["leader"] == "mira" and [m["username"] for m in st["members"]] == ["mira", "lev"] and not st["closed"]
    send_op(wk, room["id"], type="play")                                           # уже не в комнате и не слушает канал
    assert wk.receive_json()["code"] == "not_member"
    quiet(wm)
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["kostya"])).status_code == 404
    assert con.execute("SELECT leader_id FROM rooms WHERE id = ?", (room["id"],)).fetchone()["leader_id"] == uid(con, "mira")


def test_host_leave_closes_room_for_everyone(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    wm.send_json({"type": "room.leave", "room": room["id"]})
    for ws in (wm, wk):
        st = ws.receive_json()["room"]
        assert st["closed"] and not st["playing"] and st["rev"] == 3
    assert con.execute("SELECT closed_at FROM rooms WHERE id = ?", (room["id"],)).fetchone()["closed_at"] is not None
    assert client.get("/api/rooms", headers=h(tok["mira"])).json()["rooms"] == []
    # участнику закрытая комната видна как закрытая, join даёт её снимок
    assert client.get(f"/api/rooms/{room['id']}", headers=h(tok["kostya"])).json()["closed"] is True
    assert join(wk, room["id"])["room"]["closed"] is True
    send_op(wk, room["id"], type="leave")
    assert wk.receive_json()["code"] == "closed"
    quiet(wk)


def test_close_op_host_only(client, tok):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    send_op(wk, room["id"], type="close")
    assert wk.receive_json()["code"] == "forbidden"
    send_op(wm, room["id"], type="close")
    assert wm.receive_json()["room"]["closed"] and wk.receive_json()["room"]["closed"]


def test_join_closed_room_by_invitee(client, tok):
    room = make_room(client, tok, ["kostya"])
    wm = open_ws(client, tok, "mira")
    join(wm, room["id"])
    send_op(wm, room["id"], type="close")
    wm.receive_json()
    wk = open_ws(client, tok, "kostya")
    assert join(wk, room["id"])["code"] == "closed"


def test_member_limit_free_and_deep(client, tok, con):
    for n in ("uma", "vera", "yana", "zoya"):
        tok[n] = register(client, n)
        befriend(client, tok, "mira", n)
    room = make_room(client, tok, ["kostya", "lev", "nik", "uma"])
    wss = {n: open_ws(client, tok, n) for n in ("mira", "kostya", "lev", "nik", "uma")}
    for n in ("mira", "kostya", "lev", "nik"):
        assert join(wss[n], room["id"])["type"] == "room.state"
    assert join(wss["uma"], room["id"]) == {"type": "room.error", "room": room["id"], "code": "full"}
    # с Sonar Deep у хоста — до 8
    con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note, created_at)"
                " VALUES (?, 'ping', 'paid', 'admin', 0, ?, 0, '', 0)", (uid(con, "mira"), now_ms() + 86_400_000))
    assert join(wss["uma"], room["id"])["room"]["members"][-1]["username"] == "uma"


def test_suggest_goes_to_leader_and_djs(client, tok):
    room = make_room(client, tok, ["kostya", "lev"])
    wm, wk, wl = (open_ws(client, tok, n) for n in ("mira", "kostya", "lev"))
    for ws in (wm, wk, wl):
        join(ws, room["id"])
    wm.receive_json(), wm.receive_json(), wk.receive_json()
    send_op(wm, room["id"], type="dj.set", username="kostya", on=True)
    for ws in (wm, wk, wl):
        ws.receive_json()
    wl.send_json({"type": "room.suggest", "room": room["id"], "ref": "sc:77"})
    expect = {"type": "room.suggested", "room": room["id"], "by": "lev", "ref": "sc:77"}
    assert wm.receive_json() == expect and wk.receive_json() == expect
    quiet(wl)                                                                      # самому предложившему — не приходит
    send_op(wl, room["id"], type="suggest", ref="sc:78")                          # то же через room.op
    assert wm.receive_json()["ref"] == "sc:78" and wk.receive_json()["ref"] == "sc:78"
    wl.send_json({"type": "room.suggest", "room": room["id"], "ref": "x" * 201})  # слишком длинный — игнор
    quiet(wl)
    wd = open_ws(client, tok, "dasha")
    wd.send_json({"type": "room.suggest", "room": room["id"], "ref": "sc:1"})
    assert wd.receive_json()["code"] == "not_member"


def test_host_without_connection_closes_room_after_grace(client, tok, con, monkeypatch):
    monkeypatch.setattr(rooms, "HOST_GRACE_S", 0.3)
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    wm.close()                                                                     # обрыв — не выход
    st = wk.receive_json()["room"]                                                 # через grace — закрыта, kostya узнаёт
    assert st["closed"] and st["rev"] == 3
    assert con.execute("SELECT closed_at FROM rooms WHERE id = ?", (room["id"],)).fetchone()["closed_at"] is not None


def test_host_reconnect_in_time_keeps_room(client, tok, con, monkeypatch):
    monkeypatch.setattr(rooms, "HOST_GRACE_S", 0.6)
    room = make_room(client, tok, ["kostya"])
    wm = open_ws(client, tok, "mira")
    join(wm, room["id"])
    wm.close()
    wm2 = open_ws(client, tok, "mira")
    assert join(wm2, room["id"])["room"]["rev"] == 1                               # снимок, не выход
    time.sleep(1.0)
    assert con.execute("SELECT closed_at FROM rooms WHERE id = ?", (room["id"],)).fetchone()["closed_at"] is None
    quiet(wm2)


def test_room_nobody_ever_joined_closes(client, tok, con, monkeypatch):
    monkeypatch.setattr(rooms, "HOST_GRACE_S", 0.1)
    room = make_room(client, tok)
    for _ in range(50):
        if con.execute("SELECT closed_at FROM rooms WHERE id = ?", (room["id"],)).fetchone()["closed_at"] is not None:
            return
        time.sleep(0.05)
    pytest.fail("комната без хоста в сокете не закрылась")


def test_listener_disconnect_is_not_leaving(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, room["id"])
    join(wk, room["id"])
    wm.receive_json()
    wk.close()
    time.sleep(0.1)
    assert [m["username"] for m in client.get(f"/api/rooms/{room['id']}", headers=h(tok["mira"])).json()["members"]] == ["mira", "kostya"]
    wk2 = open_ws(client, tok, "kostya")
    assert join(wk2, room["id"])["room"]["rev"] == 2                               # вернулся без нового rev


def test_prune_closed_rooms_after_a_week(client, tok, con):
    old = make_room(client, tok)
    con.execute("UPDATE rooms SET closed_at = ? WHERE id = ?", (now_ms() - rooms.CLOSED_KEEP_MS - 1, old["id"]))
    second = make_room(client, tok)
    con.execute("UPDATE rooms SET closed_at = ? WHERE id = ?", (now_ms() - 1000, second["id"]))
    third = make_room(client, tok)
    assert rooms.prune(con) == 1
    ids = {r["id"] for r in con.execute("SELECT id FROM rooms")}
    assert ids == {second["id"], third["id"]}
    assert con.execute("SELECT COUNT(*) FROM room_members WHERE room_id = ?", (old["id"],)).fetchone()[0] == 0


# ---- правки по ревью Р5-1 ----

def join_room(client, tok, room_id, names):
    """Все `names` входят в комнату по сокету; возвращает их сокеты."""
    wss = {n: open_ws(client, tok, n) for n in names}
    for ws in wss.values():
        join(ws, room_id)
    return wss


@pytest.mark.parametrize(("by", "peer", "left"), [
    ("mira", "kostya", "kostya"), ("kostya", "mira", "kostya"), ("kostya", "lev", "kostya"),
])
def test_block_in_open_room_updates_all_sessions_and_keeps_host(client, tok, con, by, peer, left):
    rid = make_room(client, tok, ["kostya", "lev"])["id"]
    guests = [open_ws(client, tok, "kostya") for _ in range(2)]
    for ws in guests:
        join(ws, rid)
    lev = open_ws(client, tok, "lev")
    before = join(lev, rid)["room"]
    for ws in guests:
        assert ws.receive_json()["room"] == before
    host = open_ws(client, tok, "mira")
    assert join(host, rid)["room"] == before
    assert client.post(f"/api/users/{peer}/block", headers=h(tok[by])).status_code == 204
    after = rooms.load(con, rid)
    assert after["rev"] == before["rev"] + 1 and not after["closed"]
    assert {m["username"] for m in after["members"]} == {"mira", "lev"}
    for who, sock in [("mira", host), ("lev", lev), *[(left, ws) for ws in guests]]:
        assert sock.receive_json() == {"type": "room.state", "room": after}
        if who in (by, peer):
            assert sock.receive_json() == {"type": "social.changed", "peer": peer if who == by else by}
        quiet(sock)
    for ws in guests:
        assert join(ws, rid)["code"] == "not_member"
    send_op(host, rid, type="queue.add", ref="sc:3")
    assert lev.receive_json()["room"]["queue"][0]["ref"] == "sc:3"
    for ws in guests:
        quiet(ws)


def test_block_with_host_forbids_invite_by_another_member(client, tok):
    room = make_room(client, tok, ["kostya"])
    join_room(client, tok, room["id"], ["kostya"])
    befriend(client, tok, "kostya", "dasha")
    client.post("/api/users/dasha/block", headers=h(tok["mira"]))                  # хост заблокировал dasha
    r = client.post(f"/api/rooms/{room['id']}/invite", headers=h(tok["kostya"]), json={"username": "dasha"})
    assert r.status_code == 403 and err_code(r) == "not_allowed"
    client.delete("/api/users/dasha/block", headers=h(tok["mira"]))
    client.post("/api/users/mira/block", headers=h(tok["dasha"]))                  # тот же отказ, если блок поставила она
    r = client.post(f"/api/rooms/{room['id']}/invite", headers=h(tok["kostya"]), json={"username": "dasha"})
    assert r.status_code == 403 and err_code(r) == "not_allowed"


def test_block_with_any_member_forbids_invite(client, tok):
    room = make_room(client, tok, ["kostya", "lev"])
    join_room(client, tok, room["id"], ["kostya", "lev"])
    befriend(client, tok, "mira", "dasha")
    client.post("/api/users/dasha/block", headers=h(tok["lev"]))                  # блок не с хостом, а с рядовым участником
    r = client.post(f"/api/rooms/{room['id']}/invite", headers=h(tok["mira"]), json={"username": "dasha"})
    assert err_code(r) == "not_allowed"


def test_block_with_host_after_invite_forbids_join(client, tok):
    room = make_room(client, tok, ["kostya"])
    join_room(client, tok, room["id"], ["kostya"])
    befriend(client, tok, "kostya", "dasha")
    url = f"/api/rooms/{room['id']}/invite"
    assert client.post(url, headers=h(tok["kostya"]), json={"username": "dasha"}).json()["sent"] is True
    client.post("/api/users/dasha/block", headers=h(tok["mira"]))                  # приглашение уже лежит — потом блок с хостом
    assert client.get("/api/rooms", headers=h(tok["dasha"])).json()["invites"] == []
    wd = open_ws(client, tok, "dasha")
    assert join(wd, room["id"]) == {"type": "room.error", "room": room["id"], "code": "not_member"}   # тот же ответ, без причины
    quiet(wd)


def test_join_after_unfriend_is_refused(client, tok):
    room = make_room(client, tok, ["kostya"])
    assert client.delete("/api/friends/kostya", headers=h(tok["mira"])).status_code == 204
    assert client.get("/api/rooms", headers=h(tok["kostya"])).json()["invites"] == []
    wk = open_ws(client, tok, "kostya")
    assert join(wk, room["id"])["code"] == "not_member"


def test_join_after_closing_room_invites_is_refused(client, tok, con):
    room = make_room(client, tok, ["kostya", "lev"])
    put_setting(con, "kostya", "privacy.room_invites", "nobody")
    assert client.get("/api/rooms", headers=h(tok["kostya"])).json()["invites"] == []
    wk = open_ws(client, tok, "kostya")
    assert join(wk, room["id"])["code"] == "not_member"
    put_setting(con, "lev", "privacy.room_invites", "friends")                    # открытые приглашения входу не мешают
    wl = open_ws(client, tok, "lev")
    assert join(wl, room["id"])["type"] == "room.state"


def test_outsider_gets_not_member_even_in_closed_room(client, tok):
    room = make_room(client, tok)
    wm = open_ws(client, tok, "mira")
    join(wm, room["id"])
    send_op(wm, room["id"], type="close")
    assert wm.receive_json()["room"]["closed"]
    wd = open_ws(client, tok, "dasha")
    send_op(wd, room["id"], type="play")
    assert wd.receive_json() == {"type": "room.error", "room": room["id"], "code": "not_member"}


def test_invite_limit_on_create_is_deep_room_size_minus_host(client, tok):
    most = rooms.room_limit(True) - 1
    too_many = [f"ghost{i}" for i in range(most + 1)]
    r = client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": too_many})
    assert r.status_code == 400 and err_code(r) == "too_many"
    # дубли считаются как есть, но ровно `most` имён лимит проходят (дальше — обычные проверки каждого)
    r = client.post("/api/rooms", headers=h(tok["mira"]), json={"invite": too_many[:most]})
    assert err_code(r) == "not_found"


def test_delete_leader_account_returns_lead_to_host(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = join_room(client, tok, room["id"], ["mira", "kostya"]).values()
    wm.receive_json()
    send_op(wm, room["id"], type="leader.set", username="kostya")
    assert wm.receive_json()["room"]["leader"] == "kostya"
    rev = rooms.load(con, room["id"])["rev"]
    accounts = client.app.state.accounts
    accounts.delete(accounts.by_id(uid(con, "kostya")))
    after = rooms.load(con, room["id"])
    assert after is not None and not after["closed"]                                  # комната жива
    assert after["leader"] == "mira" and after["rev"] == rev + 1
    assert [m["username"] for m in after["members"]] == ["mira"]


def test_delete_host_account_removes_room(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    accounts = client.app.state.accounts
    accounts.delete(accounts.by_id(uid(con, "mira")))
    assert rooms.load(con, room["id"]) is None


WEB_ORIGIN = {"Origin": "https://try-sonar.ru"}


def delete_via_web(client, who):
    """Удаление аккаунта так, как его делает человек на сайте: вход по cookie и `DELETE /api/web/account`."""
    r = client.post("/api/web/login", json={"login": who, "password": "secret-pass"}, headers=WEB_ORIGIN)
    assert r.status_code == 200, r.text
    cookie = {"Cookie": "sonar_web=" + r.headers["set-cookie"].split("sonar_web=", 1)[1].split(";", 1)[0]}
    return client.request("DELETE", "/api/web/account", json={"username": who, "password": "secret-pass"},
                          headers={**WEB_ORIGIN, **cookie})


def state_until(ws, done):
    """Дочитать сокет до первого `room.state`, где `done(room)`: до него лежат рассылки о входах участников."""
    for _ in range(6):
        msg = ws.receive_json()
        if msg["type"] == "room.state" and done(msg["room"]):
            return msg["room"]
    pytest.fail("нужный room.state не пришёл")


def test_delete_member_account_sends_room_state_without_him(client, tok, con):
    room = make_room(client, tok, ["kostya", "lev"])
    wss = join_room(client, tok, room["id"], ["mira", "kostya", "lev"])
    rev = rooms.load(con, room["id"])["rev"]
    assert delete_via_web(client, "kostya").status_code == 204
    for who in ("mira", "lev"):
        after = state_until(wss[who], lambda r: "kostya" not in [m["username"] for m in r["members"]])
        assert after["rev"] == rev + 1 and not after["closed"]
        assert sorted(m["username"] for m in after["members"]) == ["lev", "mira"]
    assert [m["username"] for m in rooms.load(con, room["id"])["members"]] == ["mira", "lev"]


def test_delete_leader_member_account_returns_lead_to_host_and_notifies(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    wm, wk = join_room(client, tok, room["id"], ["mira", "kostya"]).values()
    send_op(wm, room["id"], type="leader.set", username="kostya")
    state_until(wm, lambda r: r["leader"] == "kostya")
    assert delete_via_web(client, "kostya").status_code == 204
    after = state_until(wm, lambda r: r["leader"] == "mira")
    assert not after["closed"] and [m["username"] for m in after["members"]] == ["mira"]


def test_delete_host_account_closes_room_for_members_like_host_leave(client, tok, con):
    room = make_room(client, tok, ["kostya", "lev"])
    wss = join_room(client, tok, room["id"], ["mira", "kostya", "lev"])
    assert delete_via_web(client, "mira").status_code == 204
    for who in ("kostya", "lev"):
        after = state_until(wss[who], lambda r: r["closed"])
        assert after["playing"] is False and "mira" not in [m["username"] for m in after["members"]]


def test_delete_account_survives_broadcast_failure(client, tok, con, monkeypatch):
    room = make_room(client, tok, ["kostya"])
    join_room(client, tok, room["id"], ["mira", "kostya"])

    async def boom(*args, **kwargs):
        raise RuntimeError("рассылка упала")

    monkeypatch.setattr(rooms, "publish", boom)
    assert delete_via_web(client, "kostya").status_code == 204
    assert con.execute("SELECT 1 FROM users WHERE username = 'kostya'").fetchone() is None


def test_open_rooms_get_host_timer_on_startup(con, tmp_path, tok, monkeypatch):
    monkeypatch.setattr(rooms, "HOST_GRACE_S", 0.2)
    room, _ = rooms.create(con, uid(con, "mira"), [])      # как после перезапуска: комната в базе, таймера в памяти нет
    closed, _ = rooms.create(con, uid(con, "kostya"), [])
    con.execute("UPDATE rooms SET closed_at = 1 WHERE id = ?", (closed["id"],))
    with TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver") as fresh_app:
        assert set(fresh_app.app.state.hub.room_timers) == {room["id"]}               # закрытой таймер не нужен
        for _ in range(60):
            if rooms.load(con, room["id"])["closed"]:
                return
            time.sleep(0.05)
    pytest.fail("комната без хоста после старта не закрылась")


def test_op_rate_limit_per_user_in_room_is_silent(client, tok):
    room = make_room(client, tok, ["kostya"])
    wm, wk = join_room(client, tok, room["id"], ["mira", "kostya"]).values()
    wm.receive_json()
    for pos in range(rooms.OPS_PER_WINDOW + 3):
        send_op(wm, room["id"], type="seek", position_ms=pos * 1000)
    revs = [wm.receive_json()["room"]["rev"] for _ in range(rooms.OPS_PER_WINDOW)]
    assert revs == list(range(3, 3 + rooms.OPS_PER_WINDOW))                           # принято ровно OPS_PER_WINDOW
    quiet(wm)                                                                         # лишнее — ни ошибки, ни рассылки
    # лимит — на человека: другой участник в той же комнате не страдает
    wk.send_json({"type": "room.suggest", "room": room["id"], "ref": "sc:5"})
    assert wm.receive_json()["type"] == "room.suggested"


def test_throttled_window_slides(monkeypatch):
    class FakeHub:
        room_hits: dict = {}

    hub, clock = FakeHub(), [100.0]
    monkeypatch.setattr(rooms.time, "monotonic", lambda: clock[0])
    assert [rooms.throttled(hub, "r", "u") for _ in range(rooms.OPS_PER_WINDOW + 1)] == [False] * rooms.OPS_PER_WINDOW + [True]
    assert rooms.throttled(hub, "r", "other") is False                                # у другого свой счёт
    assert rooms.throttled(hub, "r2", "u") is False                                   # и в другой комнате — свой
    clock[0] += rooms.OPS_WINDOW_S + 0.1
    assert rooms.throttled(hub, "r", "u") is False


@pytest.mark.parametrize("rev", [None, False, "2", 1, 3])
def test_clear_needs_the_revision_shown_to_the_host(client, tok, con, rev):
    rid = make_room(client, tok)["id"]
    ws = open_ws(client, tok, "mira")
    join(ws, rid)
    send_op(ws, rid, type="queue.add", ref="sc:11")
    shown = ws.receive_json()["room"]
    assert shown["rev"] == 2
    request = {"type": "room.op", "room": rid, "op": {"type": "queue.clear"}}
    if rev is not None:
        request["client_rev"] = rev
    ws.send_json(request)
    assert ws.receive_json() == {"type": "room.error", "room": rid, "code": "stale"}
    assert ws.receive_json() == {"type": "room.state", "room": shown}
    assert rooms.load(con, rid) == shown
    ws.send_json({**request, "client_rev": shown["rev"]})
    assert ws.receive_json()["room"]["queue"] == []
    quiet(ws)


def test_confirmed_clear_cannot_remove_a_later_dj_entry(client, tok, con):
    rid = make_room(client, tok, ["kostya"])["id"]
    ws = open_ws(client, tok, "mira")
    join(ws, rid)
    assert rooms.join(con, rid, uid(con, "kostya"))[2]
    send_op(ws, rid, type="dj.set", username="kostya", on=True)
    assert ws.receive_json()["room"]["djs"] == ["kostya"]
    send_op(ws, rid, type="queue.add", ref="sc:11")
    seen = ws.receive_json()["room"]
    fresh, err = rooms.apply(con, rid, uid(con, "kostya"), {"type": "queue.add", "ref": "sc:22"})
    assert not err and len(fresh["queue"]) == 2
    ws.send_json({"type": "room.op", "room": rid, "op": {"type": "queue.clear"}, "client_rev": seen["rev"]})
    assert ws.receive_json()["type"] == "room.error"
    assert ws.receive_json() == {"type": "room.state", "room": fresh}
    assert rooms.load(con, rid) == fresh
    quiet(ws)


def test_host_keeps_pause_seek_and_roles_after_handing_off_remote():
    r = ok(op(fresh(), "mira", "leader.set", username="lev"))
    assert rooms.can_control(r, "mira") and rooms.can_control(r, "lev")
    for who in ("lev", "kostya", "dasha"):
        assert err(op(r, who, "play")) == "forbidden"
        assert err(op(r, who, "pause", position_ms=700)) == "forbidden"
        assert err(op(r, who, "dj.set", username=who, on=True)) == "forbidden"
        assert err(op(r, who, "leader.set", username="dasha")) == "forbidden"
    for who in ("mira", "lev"):
        state = ok(op(r, who, "next"))
        assert not state["playing"] and state["pos"] == 1
        assert not ok(op(state, who, "jump", index=2))["playing"]
        assert not ok(op(state, who, "seek", position_ms=900))["playing"]
    playing = ok(op(r, "mira", "play"))
    assert err(op(playing, "mira", "play", position_ms=0)) == "noop"
    stopped = ok(op(playing, "mira", "pause", now=NOW + 7000, position_ms=5))
    assert rooms.anchor_position(stopped, NOW + 37000) == 7000


@pytest.mark.parametrize("speed", [0.5, 0.51, 0.9, 1, 1.25, 1.99, 2])
def test_room_speed_validated_and_synchronized(speed):
    raw = {"type": "speed.set", "speed": speed}
    assert rooms.parse_op({**raw, "position_ms": 400}) == raw
    playing = ok(op(fresh(), "mira", "play"))
    assert rooms.anchor_position({**playing, "speed": speed}, NOW + 10000) == round(speed * 10000)
    assert rooms.anchor_position({**playing, "speed": 0.5}, NOW + 1) == 1


@pytest.mark.parametrize("speed", [0, -1, 0.49, 2.01, 1.005, 1.001, 1e120, 10**400, True, None, "1", float("inf"), float("nan")])
def test_room_speed_rejects_unusable_numbers(speed):
    assert rooms.parse_op({"type": "speed.set", "speed": speed}) is None


def test_room_speed_rebases_anchor_on_server_clock_and_preserves_start():
    r = ok(op(fresh(), "mira", "leader.set", username="lev"))
    assert r["speed"] == 1
    assert err(op(r, "lev", "speed.set", speed=1.25)) == "forbidden"
    assert err(op(r, "dasha", "speed.set", speed=1.25)) == "forbidden"
    assert err(op(r, "mira", "speed.set", speed=1)) == "noop"
    playing = ok(op(r, "mira", "play"))
    fast = ok(op(playing, "kostya", "speed.set", now=NOW + 2000, speed=1.25))
    assert fast["anchor"] == {"server_ts_ms": NOW + 2000, "position_ms": 2000}
    slow = ok(op(fast, "mira", "speed.set", now=NOW + 12000, speed=0.9))
    assert slow["anchor"]["position_ms"] == 14500
    paused = ok(op(slow, "mira", "pause", now=NOW + 13000, position_ms=1))
    assert paused["anchor"]["position_ms"] == 15400
    normal = ok(op(paused, "mira", "speed.set", now=NOW + 60000, speed=1))
    assert rooms.anchor_position(normal, NOW + 100000) == 15400
    waiting = ok(op(fast, "lev", "next", now=NOW + 3000))
    changed = ok(op(waiting, "mira", "speed.set", now=NOW + 3200, speed=0.9))
    assert changed["anchor"] == waiting["anchor"] and changed["playing"]
    assert rooms.anchor_position(changed, NOW + 3000 + rooms.START_DELAY_MS + 1000) == 900


def test_room_speed_after_revocation_and_stale_host_on_second_device(client, tok, con):
    r = make_room(client, tok, ["kostya"])
    assert r.get("speed") == 1
    rid = r["id"]
    assert rooms.join(con, rid, uid(con, "kostya"))[2]
    host, dj = uid(con, "mira"), uid(con, "kostya")
    add = ok(rooms.apply(con, rid, host, {"type": "dj.set", "username": "kostya", "on": True}))
    speed = {"type": "speed.set", "speed": 1.25}
    updated = ok(rooms.apply(con, rid, dj, speed, client_rev=add["rev"]))
    assert updated == rooms.load(con, rid)
    assert rooms.apply(con, rid, host, {**speed, "speed": 0.9}, client_rev=add["rev"]) == (None, "stale")
    assert rooms.apply(con, rid, host, {"type": "play"}, client_rev=add["rev"]) == (None, "stale")
    revoked = ok(rooms.apply(con, rid, host, {"type": "dj.set", "username": "kostya", "on": False}))
    assert rooms.apply(con, rid, dj, speed, client_rev=updated["rev"]) == (None, "forbidden")
    assert rooms.load(con, rid) == revoked


def test_room_speed_mixed_clients_keep_invite_and_existing_clock(client, tok, con):
    r = make_room(client, tok, ["kostya"])
    assert r.get("speed") == 1
    rid = r["id"]
    host = open_ws(client, tok, "mira")
    guest = open_ws(client, tok, "kostya")
    host.send_json({"type": "room.join", "room": rid, "transport_version": 2})
    assert host.receive_json()["room"] == r
    change = {"type": "room.op", "room": rid, "op": {"type": "speed.set", "speed": 1.25}, "client_rev": 1}
    host.send_json(change)
    fast = host.receive_json()["room"]
    assert fast["speed"] == 1.25 and fast["rev"] == 2
    assert join(guest, rid)["code"] == "incompatible"
    assert rooms.mine(con, uid(con, "kostya"))["invites"][0]["room_id"] == rid
    host.send_json({**change, "client_rev": 2, "op": {"type": "speed.set", "speed": 1}})
    normal = host.receive_json()["room"]
    assert normal["speed"] == 1
    joined = join(guest, rid)["room"]
    assert host.receive_json()["room"] == joined
    host.send_json({**change, "client_rev": joined["rev"]})
    assert host.receive_json()["code"] == "incompatible"
    assert host.receive_json()["room"] == joined
    assert rooms.load(con, rid) == joined
    guest.send_json({"type": "room.join", "room": rid, "transport_version": 2})
    assert guest.receive_json()["room"] == joined
    host.send_json({**change, "client_rev": joined["rev"]})
    assert host.receive_json()["room"]["speed"] == 1.25
    assert guest.receive_json()["room"]["speed"] == 1.25


def test_room_leader_transfer_and_leave_keep_future_start():
    r = ok(op(fresh(), "mira", "play"))
    ready = ok(op(r, "mira", "next", now=NOW + 1000))
    handed = ok(op(ready, "mira", "leader.set", now=NOW + 1100, username="lev"))
    returned = ok(op(handed, "lev", "leave", now=NOW + 1200))
    assert returned["anchor"] == handed["anchor"] == ready["anchor"]
    assert rooms.anchor_position(returned, NOW + 1000 + rooms.START_DELAY_MS) == 0


@pytest.mark.parametrize("rev", [True, False, 0.0, 1.0, "1", [], {}])
def test_room_transport_only_accepts_integer_revision(client, tok, con, rev):
    r = make_room(client, tok)
    assert rooms.apply(con, r["id"], uid(con, "mira"), {"type": "play"}, client_rev=rev) == (None, "stale")
    assert rooms.load(con, r["id"]) == r


def test_transport_version_belongs_to_the_joined_channel(client, tok):
    first = make_room(client, tok, ["kostya"])
    second = make_room(client, tok, who="kostya")
    host, guest = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    rid = first["id"]
    host.send_json({"type": "room.join", "room": rid, "transport_version": 2})
    assert host.receive_json()["room"] == first
    r = join(guest, rid)["room"]
    assert host.receive_json()["room"] == r
    guest.send_json({"type": "room.join", "room": second["id"], "transport_version": 2})
    assert guest.receive_json()["room"] == second
    host.send_json({"type": "room.op", "room": rid, "op": {"type": "speed.set", "speed": 1.25},
                    "client_rev": r["rev"]})
    assert host.receive_json() == {"type": "room.error", "room": rid, "code": "incompatible"}
    assert host.receive_json()["room"] == r
    quiet(guest)


def test_pause_check_echo_only_to_existing_requester(client, tok):
    r = make_room(client, tok, ["kostya"])
    host = open_ws(client, tok, "mira")
    guest = open_ws(client, tok, "kostya")
    hello = {"type": "room.join", "room": r["id"], "transport_version": 2}
    host.send_json(hello)
    assert host.receive_json() == {"type": "room.state", "room": r}
    guest.send_json(hello)
    state = host.receive_json()
    assert guest.receive_json() == state
    host.send_json({**hello, "pause_check": "fresh-123"})
    assert host.receive_json() == {**state, "pause_check": "fresh-123"}
    for invalid in (None, False, ["s"], "", "x" * 65, "bad key", "bad\n"):
        host.send_json({**hello, "pause_check": invalid})
        assert host.receive_json() == state
    host.send_json({"type": "room.join", "room": r["id"], "pause_check": "old"})
    assert host.receive_json() == state
    quiet(guest)


def test_host_checks_lost_pause_then_retries_with_guest_listening(client, tok, monkeypatch):
    """Два соединения, пропуск команды и повторная сверка без изменения состояния гостя."""
    rid = make_room(client, tok, ["kostya"])["id"]
    host, guest = (open_ws(client, tok, name) for name in ("mira", "kostya"))
    hello = {"type": "room.join", "room": rid, "transport_version": 2}
    host.send_json(hello)
    assert host.receive_json()["room"]["rev"] == 1
    guest.send_json(hello)
    current = host.receive_json()
    assert guest.receive_json() == current
    monkeypatch.setattr(rooms, "OPS_WINDOW_S", 60)
    monkeypatch.setattr(rooms, "OPS_PER_WINDOW", 3)

    def commit(ws, state, **operation):
        ws.send_json({"type": "room.op", "room": rid, "client_rev": state["room"]["rev"], "op": operation})
        result = host.receive_json()
        assert result["type"] == "room.state" and result["room"]["rev"] == state["room"]["rev"] + 1
        assert guest.receive_json() == result
        return result

    current = commit(host, current, type="queue.add", ref="sc:22")
    current = commit(host, current, type="dj.set", username="kostya", on=True)
    current = commit(guest, current, type="speed.set", speed=1.25)
    current = commit(host, current, type="play")
    assert current["room"]["playing"] and current["room"]["speed"] == 1.25
    host.send_json({"type": "room.op", "room": rid, "client_rev": current["room"]["rev"],
                    "op": {"type": "pause", "position_ms": 0}})
    host.send_json({**hello, "pause_check": "check-1"})
    assert host.receive_json() == {**current, "pause_check": "check-1"}
    quiet(guest)
    monkeypatch.setattr(rooms, "OPS_WINDOW_S", 0)
    paused = commit(host, current, type="pause", position_ms=0)
    assert not paused["room"]["playing"]
    changed = commit(guest, paused, type="speed.set", speed=0.9)
    assert changed["room"]["anchor"]["position_ms"] == paused["room"]["anchor"]["position_ms"]
    assert not changed["room"]["playing"]
    assert commit(host, changed, type="play")["room"]["playing"]


@pytest.mark.parametrize("op", [{"type": "queue.remove", "index": 1}, {"type": "queue.move", "from": 1, "to": 2}])
@pytest.mark.parametrize("revision", [None, 0, "old"])
def test_indexed_edit_requires_the_queue_that_was_shown(client, tok, con, op, revision):
    rid = make_room(client, tok)["id"]
    ws = open_ws(client, tok, "mira")
    join(ws, rid)
    for ref in ("sc:1", "sc:2", "sc:2"):
        send_op(ws, rid, type="queue.add", ref=ref)
        seen = ws.receive_json()["room"]
    # Другой пульт поменял местами два вхождения с одной ссылкой.
    current = ok(rooms.apply(con, rid, uid(con, "mira"), {"type": "queue.move", "from": 2, "to": 1},
                             client_rev=seen["rev"]))
    assert current["queue"][1]["entry_id"] == seen["queue"][2]["entry_id"]
    request = {"type": "room.op", "room": rid, "op": op}
    if revision is not None:
        request["client_rev"] = seen["rev"] if revision == "old" else revision
    ws.send_json(request)
    assert ws.receive_json() == {"type": "room.error", "room": rid, "code": "stale"}
    assert ws.receive_json() == {"type": "room.state", "room": current}
    assert rooms.load(con, rid) == current
    ws.send_json({**request, "client_rev": current["rev"]})
    accepted = ws.receive_json()["room"]
    assert accepted["queue"][1] == seen["queue"][1]
    assert accepted["rev"] == current["rev"] + 1
    quiet(ws)


def test_host_removes_leader_on_all_connections_and_reentry_needs_new_invite(client, tok, con):
    rid = make_room(client, tok, ["kostya"])["id"]
    path = f"/api/rooms/{rid}/remove"
    peers = [open_ws(client, tok, "kostya") for _ in range(2)]
    for peer in peers:
        before = join(peer, rid)["room"]
    host = open_ws(client, tok, "mira")
    assert join(host, rid)["room"] == before
    request = {"username": "kostya", "rev": before["rev"]}
    for action in ("dj.set", "leader.set"):
        send_op(host, rid, type=action, username="kostya", on=True)
        latest = host.receive_json()["room"]
        for peer in peers:
            assert peer.receive_json()["room"] == latest
    assert latest["leader"] == "kostya" and latest["djs"] == ["kostya"]
    headers = h(tok["mira"])
    assert err_code(client.post(path, headers=headers, json=request)) == "stale"
    request["rev"] = latest["rev"]
    assert client.post(path, headers=h(tok["kostya"]), json=request).status_code == 404
    assert err_code(client.post(path, headers=headers, json=dict(request, username="mira"))) == "not_member"
    response = client.post(path, headers=headers, json=request)
    assert response.status_code == 200
    after = response.json()
    assert after == host.receive_json()["room"]
    assert after["rev"] == latest["rev"] + 1 and not after["djs"] and after["leader"] == "mira"
    assert [m["username"] for m in after["members"]] == ["mira"]
    for peer in peers:
        assert peer.receive_json()["room"] == after
        assert join(peer, rid)["code"] == "not_member"
    send_op(host, rid, type="queue.add", ref="sc:2")
    assert host.receive_json()["room"]["queue"][0]["ref"] == "sc:2"
    for peer in peers:
        quiet(peer)
    assert err_code(client.post(f"/api/rooms/{rid}/enter", headers=h(tok["kostya"]), json={})) == "not_member"
    assert rooms.invite_to(con, rid, uid(con, "mira"), "kostya") == uid(con, "kostya")
    renewed = join(peers[0], rid)["room"]
    assert not renewed["djs"] and renewed["leader"] == "mira"
    assert err_code(client.post(path, headers=headers, json=request)) == "stale"
    assert rooms.load(con, rid) == renewed


def test_access_invitation_password_pause_and_reset(client, tok, con):
    rid = make_room(client, tok, ["kostya", "lev", "nik"])["id"]
    access, enter = f"/api/rooms/{rid}/access", f"/api/rooms/{rid}/enter"
    host, guest = h(tok["mira"]), h(tok["kostya"])
    first = {"version": 0, "password": "synthetic first"}
    assert client.post(access, headers=guest, json=first).status_code == 404
    assert client.get(access, headers=host).json() == {"version": 0, "password_required": False, "paused": False, "can_remove": True}
    locked = client.post(access, headers=host, json=first)
    assert locked.json() == {"version": 1, "password_required": True, "paused": False, "can_remove": True}
    assert err_code(client.post(access, headers=host, json=first)) == "stale"
    assert err_code(client.post(enter, headers=h(tok["dasha"]), json=first)) == "not_member"
    ws = open_ws(client, tok, "kostya")
    assert join(ws, rid)["code"] == "password_required"
    assert err_code(client.post(enter, headers=guest, json={"password": "wrong"})) == "wrong_password"
    assert rooms.mine(con, uid(con, "kostya"))["invites"] == [{"room_id": rid, "from": "mira"}]
    seen = client.post(enter, headers=guest, json=first)
    assert seen.status_code == 200
    assert join(ws, rid)["room"] == seen.json()
    assert client.get(access, headers=guest).status_code == 404
    assert client.post(access, headers=guest, json={"version": 1, "password": None}).status_code == 404
    change = {"version": 1, "password": "synthetic second", "paused": True}
    assert client.post(access, headers=host, json=change).json()["paused"]
    assert join(ws, rid)["room"] == seen.json()
    lev = h(tok["lev"])
    assert err_code(client.post(enter, headers=lev, json=change)) == "entry_paused"
    assert join(open_ws(client, tok, "lev"), rid)["code"] == "entry_paused"
    assert client.post(access, headers=host, json={"version": 2, "paused": False}).json()["password_required"]
    assert err_code(client.post(enter, headers=lev, json=first)) == "wrong_password"
    assert client.post(enter, headers=lev, json=change).status_code == 200
    assert not client.post(access, headers=host, json={"version": 3, "password": None}).json()["password_required"]
    assert join(open_ws(client, tok, "nik"), rid)["type"] == "room.state"
    for raw in (locked.text, seen.text, client.get(f"/api/rooms/{rid}", headers=host).text,
                client.get("/api/rooms", headers=host).text):
        assert "synthetic" not in raw and "argon2" not in raw


def test_entry_rechecks_gate_after_verification(client, tok, con, monkeypatch):
    from sonar import accounts
    rid = make_room(client, tok, ["kostya"])["id"]
    data = {"password": "synthetic race", "version": 0}
    assert client.post(f"/api/rooms/{rid}/access", headers=h(tok["mira"]), json=data).status_code == 200

    async def verify(*args):
        assert not con.in_transaction
        con.execute("UPDATE room_access SET version=version+1, paused=1 WHERE room_id=?", (rid,))
        return True

    monkeypatch.setattr(accounts, "check_password", verify)
    answer = client.post(f"/api/rooms/{rid}/enter", headers=h(tok["kostya"]), json=data)
    assert err_code(answer) == "entry_paused"
    assert rooms.mine(con, uid(con, "kostya"))["invites"]


def test_password_attempts_are_bounded_before_verification(client, tok, con, monkeypatch):
    from sonar import accounts
    rid = make_room(client, tok, ["kostya"])["id"]
    data = {"password": "synthetic attempt", "version": 0}
    assert client.post(f"/api/rooms/{rid}/access", headers=h(tok["mira"]), json=data).status_code == 200
    calls = []

    async def refused(*args):
        calls.append(1)
        return False

    monkeypatch.setattr(accounts, "check_password", refused)
    results = [client.post(f"/api/rooms/{rid}/enter", headers=h(tok["kostya"]), json=data) for _ in range(6)]
    assert [err_code(r) for r in results] == ["wrong_password"] * 5 + ["too_many"]
    assert len(calls) == 5
    assert rooms.mine(con, uid(con, "kostya"))["invites"]


def test_entry_rechecks_invite_and_transport_and_clears_data_on_close(client, tok, con, monkeypatch):
    from sonar import accounts
    room = make_room(client, tok, ["kostya", "lev"])
    rid = room["id"]
    access, enter = f"/api/rooms/{rid}/access", f"/api/rooms/{rid}/enter"
    first = {"version": 0, "password": "synthetic gate"}
    host, guest = h(tok["mira"]), h(tok["kostya"])
    for invalid in ({"version": False, "paused": True}, {"version": 0, "password": "  "},
                    {"version": 0, "password": "a" * 129}, {"version": 0, "paused": 1}):
        assert client.post(access, headers=host, json=invalid).status_code == 400
    assert client.post(access, headers=host, json=first).status_code == 200
    ok(rooms.apply(con, rid, uid(con, "mira"), {"type": "speed.set", "speed": 1.25}, client_rev=room["rev"]))
    assert err_code(client.post(enter, headers=guest, json=first)) == "incompatible"
    assert client.post(enter, headers=guest, json={**first, "transport_version": 2}).status_code == 200

    async def expire(*args):
        con.execute("UPDATE room_invites SET created_at=0 WHERE room_id=?", (rid,))
        return True

    monkeypatch.setattr(accounts, "check_password", expire)
    lost = client.post(enter, headers=h(tok["lev"]), json={**first, "transport_version": 2})
    assert err_code(lost) == "not_member"
    assert len(rooms.load(con, rid)["members"]) == 2
    ok(rooms.apply(con, rid, uid(con, "mira"), {"type": "close"}))
    assert not con.execute("SELECT 1 FROM room_access WHERE room_id=?", (rid,)).fetchone()


def test_guest_proposal_vote_ready_and_queue_revocation_over_live(client, tok):
    rid = make_room(client, tok, ["kostya", "lev"])["id"]
    host, editor, guest = (open_ws(client, tok, name) for name in ("mira", "kostya", "lev"))
    peers = (host, editor, guest)
    for ws in peers:
        state = join(ws, rid)["room"]
    host.receive_json(), host.receive_json(), editor.receive_json()

    def publish(sender, kind, **fields):
        nonlocal state
        sender.send_json({"type": "room.op", "room": rid, "client_rev": state["rev"], "op": {"type": kind, **fields}})
        updated = host.receive_json()
        assert updated["type"] == "room.state" and updated["room"]["rev"] == state["rev"] + 1
        for peer in (editor, guest):
            assert peer.receive_json() == updated
        state = updated["room"]

    publish(host, "queue.editor.set", username="kostya", on=True)
    publish(editor, "queue.add", ref="sc:1")
    guest.send_json({"type": "room.suggest", "room": rid, "ref": "sc:2"})
    suggestion = {"type": "room.suggested", "room": rid, "by": "lev", "ref": "sc:2"}
    assert host.receive_json() == editor.receive_json() == suggestion
    publish(editor, "queue.add", ref="sc:2")
    entry = state["queue"][1]["entry_id"]
    publish(guest, "queue.vote", entry_id=entry, on=True, username="mira")
    publish(guest, "queue.ready", entry_id=entry, ready=False, path="private", service="private")
    listener = next(m for m in state["members"] if m["username"] == "lev")
    assert listener["next_ready"] is False and listener["vote_entry"] == entry
    assert "private" not in str(state)
    publish(host, "queue.editor.set", username="kostya", on=False)
    editor.send_json({"type": "room.op", "room": rid, "client_rev": state["rev"] - 1,
                      "op": {"type": "queue.add", "ref": "sc:3"}})
    assert editor.receive_json()["code"] == "forbidden"
    # Если рассылка отзыва не дошла, старая кнопка получает актуальные права. Не ждём на пустом сокете.
    editor.send_json({"type": "ping", "t0": 411})
    assert editor.receive_json() == {"type": "room.state", "room": state}
    assert editor.receive_json()["type"] == "pong"
    guest.send_json({"type": "room.suggest", "room": rid, "ref": "sc:2"})
    assert host.receive_json() == suggestion
    quiet(editor)


def test_vote_rejoin_and_readiness_follow_entry_over_live(client, tok, con, monkeypatch):
    """Даже у двух копий трека один голос. Отказ гостя не останавливает остальных."""
    # Несколько минут действий за один такт. Лимит проверяется в test_throttled_window_slides.
    monkeypatch.setattr(rooms, "OPS_PER_WINDOW", 12)
    rid = make_room(client, tok, ["kostya"])["id"]
    host, guest = (open_ws(client, tok, name) for name in ("mira", "kostya"))
    join(host, rid)
    state = join(guest, rid)["room"]
    assert host.receive_json()["room"] == state

    def publish(sender, kind, **fields):
        nonlocal state
        sender.send_json({"type": "room.op", "room": rid, "client_rev": state["rev"],
                          "op": {"type": kind, **fields}})
        sender.send_json({"type": "ping", "t0": 811})
        update = sender.receive_json()
        assert update["type"] == "room.state" and update["room"]["rev"] == state["rev"] + 1
        assert sender.receive_json()["type"] == "pong"
        assert (guest if sender is host else host).receive_json() == update
        state = update["room"]

    for ref in ("sc:1", "sc:2", "sc:2"):
        publish(host, "queue.add", ref=ref)
    first, second = [q["entry_id"] for q in state["queue"][1:]]
    assert first != second
    publish(host, "play", position_ms=1000)
    anchor = state["anchor"]
    publish(guest, "queue.vote", entry_id=first, on=True)
    publish(host, "queue.ready", entry_id=first, ready=True)
    publish(guest, "queue.ready", entry_id=first, ready=False)
    assert state["playing"] and state["anchor"] == anchor
    assert {m["username"]: m["next_ready"] for m in state["members"]} == {"mira": True, "kostya": False}
    publish(host, "queue.move", **{"from": 2, "to": 1})
    assert all(m["next_ready"] is None for m in state["members"])
    assert [m["vote_entry"] for m in state["members"] if m["vote_entry"]] == [first]
    guest.send_json({"type": "room.op", "room": rid, "client_rev": state["rev"],
                     "op": {"type": "queue.ready", "entry_id": first, "ready": True}})
    assert guest.receive_json()["code"] == "bad_index"
    quiet(host)
    guest.send_json({"type": "room.leave", "room": rid})
    state = guest.receive_json()["room"]
    assert host.receive_json()["room"] == state
    assert [m["username"] for m in state["members"]] == ["mira"]
    assert con.execute("SELECT COUNT(*) FROM room_participation WHERE room_id=?", (rid,)).fetchone()[0] == 0
    assert client.post(f"/api/rooms/{rid}/invite", headers=h(tok["mira"]), json={"username": "kostya"}).json()["sent"]
    assert guest.receive_json()["type"] == "room.invite"
    state = join(guest, rid)["room"]
    assert host.receive_json()["room"] == state
    assert all(m["vote_entry"] is None for m in state["members"])
    publish(guest, "queue.vote", entry_id=first, on=True)
    guest.send_json({"type": "room.op", "room": rid, "client_rev": state["rev"],
                     "op": {"type": "queue.vote", "entry_id": first, "on": True}})
    quiet(guest)
    quiet(host)
    publish(guest, "queue.vote", entry_id=second, on=True)
    assert [m["vote_entry"] for m in state["members"] if m["vote_entry"]] == [second]
    publish(guest, "queue.ready", entry_id=second, ready=False)
    publish(host, "next")
    assert state["playing"] and state["pos"] == 1 and state["queue"][1]["entry_id"] == second
    assert all(m["next_ready"] is None and m["vote_entry"] is None for m in state["members"])


def test_reconnected_former_leader_gets_current_controls_without_second_advance(client, tok):
    rid = make_room(client, tok, ["kostya"])["id"]
    host, guest = (open_ws(client, tok, name) for name in ("mira", "kostya"))
    join(host, rid)
    state = join(guest, rid)
    assert host.receive_json() == state

    def commit(kind, sender=host, **fields):
        sender.send_json({"type": "room.op", "room": rid, "client_rev": state["room"]["rev"],
                          "op": {"type": kind, **fields}})
        sender.send_json({"type": "ping", "t0": 411})
        result = sender.receive_json()
        assert result["type"] == "room.state" and result["room"]["rev"] == state["room"]["rev"] + 1
        assert sender.receive_json()["type"] == "pong"
        assert (guest if sender is host else host).receive_json() == result
        return result

    state = commit("queue.add", ref="sc:1")
    state = commit("leader.set", username="kostya")
    state = commit("queue.add", sender=guest, ref="sc:2")
    late = {"type": "room.op", "room": rid, "client_rev": state["room"]["rev"], "op": {"type": "next"}}
    state = commit("leader.set", username="mira")
    # Устаревший пульт потерял смену ведущего, а на новом соединении уже идёт подписка.
    second = open_ws(client, tok, "kostya")
    assert join(second, rid) == state
    guest.send_json(late)
    guest.send_json({"type": "ping", "t0": 411})
    assert guest.receive_json()["code"] == "forbidden"
    assert guest.receive_json() == state
    assert guest.receive_json()["type"] == "pong"
    assert join(second, rid) == state
    quiet(host)
    state = commit("next")
    assert state["room"]["pos"] == 1 and second.receive_json() == state
    # Поздний повтор уже принятой команды от действующего ведущего.
    host.send_json({**late, "client_rev": state["room"]["rev"] - 1})
    host.send_json({"type": "ping", "t0": 412})
    assert host.receive_json()["code"] == "stale"
    assert host.receive_json() == state
    assert host.receive_json()["type"] == "pong"
    quiet(guest)
    quiet(second)


def blend_offer(room):
    a, b = room["queue"][room["pos"]:room["pos"] + 2]
    return {"type": "blend.offer", "a": a["entry_id"], "b": b["entry_id"], "a_end_ms": 30000,
            "b_in_ms": 1100, "b_end_ms": 80000, "duration_ms": 6000, "version": 1}


def test_shared_blend_plan_bounds():
    room = fresh()
    for i, row in enumerate(room["queue"]):
        row["entry_id"] = f"q{i}"
    offer = blend_offer(room)
    assert rooms.parse_op(offer) == offer
    for bad in ({"duration_ms": 0}, {"duration_ms": 31000}, {"version": True}, {"version": 2},
                {"a": "private"}, {"a": "q1"}, {"a_end_ms": 3600}, {"b_end_ms": 7100},
                {"b_in_ms": -1}, {"gains": []}, {"url": "private"}, {"b_in_ms": float("nan")}):
        assert rooms.parse_op({**offer, **bad}) is None
    assert rooms.parse_op({"type": "blend.ready", "id": "b7", "ready": True, "path": "private"}) is None
    assert rooms.parse_op({"type": "blend.ready", "id": "b7", "ready": 1}) is None
    assert err(rooms.apply_op(room, "mira", {**offer, "b": "q2"}, NOW)) == "incompatible"
    assert err(rooms.apply_op(room, "kostya", offer, NOW)) == "forbidden"


def test_shared_blend_phase_and_single_finish(client, tok, con):
    from sonar import feature_flags

    rid = make_room(client, tok, ["kostya"])["id"]
    host, guest = (uid(con, name) for name in ("mira", "kostya"))
    now = now_ms()
    state, error, changed = rooms.join(con, rid, guest, now, blend_supported=True)
    assert not error and changed
    peers = {host, guest}

    def request(command, user=host, at=0, connected=peers, revision=None):
        return rooms.apply(con, rid, user, command, now + at, blend_peers=connected,
                           client_rev=state["rev"] if revision is None else revision)

    def commit(command, user=host, at=0):
        nonlocal state
        update = ok(request(command, user, at))
        assert update["rev"] == state["rev"] + 1
        state = rooms.load(con, rid)
        assert state.get("blend") == update.get("blend")
        return state

    def deep(user):
        con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note, created_at)"
                    " VALUES (?, 'ping', 'paid', 'admin', 0, ?, 0, '', 0)", (user, now + 60000))

    for ref in ("sc:1", "sc:1", "ym:3"):
        commit({"type": "queue.add", "ref": ref})
    commit({"type": "play", "position_ms": 0})
    commit({"type": "dj.set", "username": "kostya", "on": True})
    offer = blend_offer(state)
    deep(guest)
    assert err(request(offer)) == err(request(offer, guest)) == "forbidden"
    con.execute("DELETE FROM subscriptions WHERE user_id=?", (guest,))
    deep(host)
    assert err(request(offer, revision=0)) == "stale"
    assert err(request(offer, connected={host})) == "incompatible"
    feature_flags.set_flag(con, "blend", ["android"], now + 60000, by="test", reason="Проверка комнаты", now=now)
    assert err(request(offer)) == "forbidden"
    feature_flags.clear_flag(con, "blend", by="test", reason="Возврат после теста", now=now)
    first = commit(offer)["blend"]["id"]
    commit({"type": "blend.ready", "id": first, "ready": False}, guest)
    assert state["playing"] and state["blend"]["stage"] == "unavailable"
    assert err(request({"type": "blend.start", "id": first})) == "stale"
    plan = commit(offer)["blend"]
    key = plan["id"]
    assert key != first and plan["gains"][0] == [1, 0] and plan["gains"][-1] == [0, 1]
    assert all(abs(x*x + y*y - 1) < 0.000001 for x, y in plan["gains"])
    start = {"type": "blend.start", "id": key}
    finish = {"type": "blend.finish", "id": key}
    assert err(request(start)) == "not_ready"
    for member_id in (host, guest):
        commit({"type": "blend.ready", "id": key, "ready": True}, member_id)
    assert err(request(start, guest)) == "forbidden"
    assert err(request(start, connected={host})) == "incompatible"
    assert err(request(start, at=23000)) == "late"
    assert commit(start)["blend"]["start_ms"] == now + 24000
    assert err(request(finish, at=25000)) == "early"
    # Досрочная отмена несовместимыми действиями проверяется на копиях одного и того же снимка.
    for command in ({"type": "queue.remove", "index": 1}, {"type": "seek", "position_ms": 50},
                    {"type": "queue.clear"}, {"type": "prev"}, {"type": "jump", "index": 0},
                    {"type": "speed.set", "speed": 1.25}, {"type": "close"}):
        assert "blend" not in ok(rooms.apply_op(state, "mira", command, now + 25100))
    assert rooms.join(con, rid, guest, now + 25500, blend_supported=True) == (state, None, False)
    assert rooms.join(con, rid, guest, now + 25500, blend_supported=False)[1] == "incompatible"
    commit({"type": "pause", "position_ms": 0}, at=26000)
    assert state["blend"]["start_ms"] is None and state["anchor"]["position_ms"] == 26000
    assert err(request(finish, at=36000)) == "early"
    commit({"type": "play"}, at=36000)
    assert state["blend"]["start_ms"] == now + 34000
    commit({"type": "leader.set", "username": "kostya"}, at=37000)
    assert state["blend"]["start_ms"] == now + 34000
    con.execute("DELETE FROM subscriptions WHERE user_id=?", (host,))
    rev = state["rev"]
    assert err(request(finish, at=40100)) == "forbidden"
    commit(finish, guest, at=40100)
    assert state["pos"] == 1 and state["anchor"]["position_ms"] == 7200 and "blend" not in state
    assert err(request(finish, guest, at=40101, revision=rev)) == "stale"
    assert err(request(blend_offer(state), at=40102)) == "forbidden"
    assert rooms.load(con, rid)["pos"] == 1


def test_shared_blend_socket_negotiation_and_unavailable_guest(client, tok, con):
    rid = make_room(client, tok, ["kostya"])["id"]
    host_id = uid(con, "mira")
    con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note, created_at)"
                " VALUES (?, 'ping', 'paid', 'admin', 0, ?, 0, '', 0)", (host_id, now_ms() + 60000))
    for ref in ("sc:1", "sc:2"):
        ok(rooms.apply(con, rid, host_id, {"type": "queue.add", "ref": ref}))
    host, guest = (open_ws(client, tok, name) for name in ("mira", "kostya"))
    hello = {"type": "room.join", "room": rid, "transport_version": 3}
    host.send_json(hello)
    assert host.receive_json()["type"] == "room.state"
    state = join(guest, rid)
    assert host.receive_json() == state
    offer = blend_offer(state["room"])
    message = {"type": "room.op", "room": rid, "client_rev": state["room"]["rev"], "op": offer}
    host.send_json(message)
    assert host.receive_json()["code"] == "incompatible"
    assert host.receive_json() == state
    guest.send_json(hello)
    assert guest.receive_json() == state
    host.send_json({**message, "op": {**offer, "path": "private"}})
    assert host.receive_json()["code"] == "bad_plan"
    host.send_json(message)
    agreed = host.receive_json()
    assert agreed["type"] == "room.state" and guest.receive_json() == agreed
    proposed = agreed["room"]["blend"]
    assert proposed["stage"] == "preparing" and proposed["start_ms"] is None
    guest.send_json({**message, "client_rev": agreed["room"]["rev"],
                     "op": {"type": "blend.ready", "id": proposed["id"], "ready": False}})
    fallback = guest.receive_json()
    assert fallback["type"] == "room.state" and host.receive_json() == fallback
    assert fallback["room"]["blend"]["stage"] == "unavailable"
    assert fallback["room"]["anchor"] == state["room"]["anchor"]
    assert "private" not in str(fallback)
    guest.send_json(hello)
    assert guest.receive_json() == fallback
    host.send_json({**message, "client_rev": fallback["room"]["rev"],
                    "op": {"type": "blend.cancel", "id": proposed["id"]}})
    normal = host.receive_json()
    assert normal["type"] == "room.state" and guest.receive_json() == normal
    assert "blend" not in normal["room"] and normal["room"]["queue"] == state["room"]["queue"]
    host.send_json({**message, "client_rev": normal["room"]["rev"]})
    pending = host.receive_json()
    assert guest.receive_json() == pending
    key = pending["room"]["blend"]["id"]
    ready = {"type": "blend.ready", "id": key, "ready": True}
    guest.send_json({**message, "client_rev": pending["room"]["rev"], "op": ready})
    acknowledged = guest.receive_json()
    assert host.receive_json() == acknowledged and acknowledged["room"]["blend"]["ready"] == ["kostya"]
    guest.send_json(hello)
    assert guest.receive_json() == acknowledged
    other = open_ws(client, tok, "kostya")
    other.send_json(hello)
    again = other.receive_json()
    assert again == guest.receive_json() == host.receive_json()
    assert again["room"]["rev"] == acknowledged["room"]["rev"] + 1
    assert again["room"]["blend"]["ready"] == []
    other.send_json({**message, "client_rev": again["room"]["rev"], "op": ready})
    assert other.receive_json()["code"] == "incompatible"
    host.send_json({**message, "client_rev": again["room"]["rev"], "op": {"type": "blend.start", "id": key}})
    assert host.receive_json()["code"] == "incompatible"
    assert host.receive_json() == again


def test_delegated_leader_can_return_only_to_host_without_anchor_jump():
    live = ok(op(fresh(), "mira", "play"))
    handed = ok(op(live, "mira", "leader.set", now=NOW + 2000, username="lev"))
    assert err(op(handed, "lev", "leader.set", username="kostya")) == "forbidden"
    assert err(op(handed, "lev", "leader.set", username="lev")) == "forbidden"
    assert err(op(handed, "kostya", "leader.set", username="mira")) == "forbidden"
    assert err(op(handed, "dasha", "leader.set", username="mira")) == "forbidden"
    assert err(op(handed, "stranger", "leader.set", username="mira")) == "not_member"
    returned = ok(op(handed, "lev", "leader.set", now=NOW + 4500, username="mira"))
    assert returned["leader"] == "mira" and returned["rev"] == handed["rev"] + 1
    assert returned["playing"] and returned["anchor"] == {"server_ts_ms": NOW + 4500, "position_ms": 4500}
    assert returned["queue"] == handed["queue"] and returned["djs"] == handed["djs"]
    assert err(op(returned, "lev", "leader.set", username="mira")) == "forbidden"
    assert err(op(handed, "lev", "dj.set", username="lev", on=True)) == "forbidden"
    assert err(op(handed, "lev", "queue.editor.set", username="dasha", on=True)) == "forbidden"
    for kind in ("speed.set", "blend.offer", "blend.start", "blend.cancel"):
        assert rooms.can(handed, "mira", kind)
    assert not rooms.can(handed, "lev", "speed.set")
    assert rooms.can(handed, "kostya", "speed.set")
    assert not rooms.can(handed, "kostya", "blend.offer")


def test_leader_return_requires_current_revision_and_current_authority(client, tok, con):
    r = make_room(client, tok, ["kostya"])
    rid = r["id"]
    guest, host = uid(con, "kostya"), uid(con, "mira")
    assert rooms.join(con, rid, guest)[2]
    handed = ok(rooms.apply(con, rid, host, {"type": "leader.set", "username": "kostya"}))
    ret = {"type": "leader.set", "username": "mira"}
    for rev in (None, 0, handed["rev"] - 1):
        assert rooms.apply(con, rid, guest, ret, client_rev=rev) == (None, "stale")
    assert rooms.load(con, rid) == handed
    returned = ok(rooms.apply(con, rid, guest, ret, client_rev=handed["rev"]))
    assert returned["leader"] == "mira" and rooms.load(con, rid) == returned
    assert rooms.apply(con, rid, guest, ret, client_rev=handed["rev"]) == (None, "forbidden")


def test_delegated_leader_returns_host_over_actual_room_socket(client, tok, con):
    room = make_room(client, tok, ["kostya"])
    rid = room["id"]
    wm, wk = open_ws(client, tok, "mira"), open_ws(client, tok, "kostya")
    join(wm, rid)
    join(wk, rid)
    wm.receive_json()
    send_op(wm, rid, type="leader.set", username="kostya")
    handed = wm.receive_json()["room"]
    assert wk.receive_json()["room"] == handed
    assert handed["leader"] == "kostya"
    wk.send_json({"type": "room.op", "room": rid, "op": {"type": "leader.set", "username": "mira"},
                  "client_rev": handed["rev"]})
    returned = wk.receive_json()["room"]
    assert wm.receive_json()["room"] == returned
    assert returned["leader"] == "mira" and returned["rev"] == handed["rev"] + 1
    assert rooms.load(con, rid) == returned
