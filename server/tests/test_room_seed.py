"""Публичный контракт переноса текущей очереди в новую комнату."""
import sqlite3
from contextlib import closing

import pytest
from fastapi.testclient import TestClient

from sonar import rooms, sessions
from sonar.config import Settings
from sonar.db import connect, now_ms
from sonar.web import create_app

PART = "/api/rooms/queue/part"
CREATE = "/api/rooms/queue/create"
KEY = "q_0123456789abcdef"


def manifest(total, **patch):
    return {"request_id": KEY, "total": total, "invite": ["lev"], "pos": min(36, max(0, total - 1)),
            "position_ms": 31_000 if total else 0, "playing": bool(total), **patch}


def part(source, index=0, **patch):
    return {"request_id": KEY, "total": len(source), "part": index,
            "refs": source[100 * index:100 * (index + 1)], **patch}


@pytest.fixture
def db(tmp_path):
    with closing(connect(tmp_path / "rooms.db")) as con:
        for number, name in enumerate(("mira", "lev", "anya"), 1):
            con.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                        " VALUES (?, ?, ?, ?, ?, 1)", (name, number, name, name, name))
        con.execute("INSERT INTO friends (a, b, since) VALUES ('lev', 'mira', 1)")
        yield con


def bearer(db, name):
    dev = sessions.DeviceInfo.parse({"id": name, "name": "PC", "platform": "windows"})
    return {"Authorization": "Bearer " + sessions.create(db, name, dev)}


@pytest.fixture
def client(db, tmp_path):
    with TestClient(create_app(db, Settings(data_dir=tmp_path))) as app:
        app.headers.update(bearer(db, "mira"))
        yield app


@pytest.mark.parametrize("n", [0, 1, 255, 1000])
def test_create_whole_queue_once_in_play_order(client, db, tmp_path, monkeypatch, n):
    sent = []
    monkeypatch.setattr("sonar.api.rooms._invite_event", lambda req, rid, host, peers: sent.extend(peers))
    refs = [f"sc:{(i * 37 + 5) % 1009}" for i in range(n)]
    if n > 36:
        refs[36] = refs[3]
    for i in reversed(range((n + 99) // 100)):
        assert client.post(PART, json=part(refs, i)).status_code == 200
        assert client.post(PART, json=part(refs, i)).status_code == 200
    assert client.get("/api/rooms").json()["rooms"] == []
    assert rooms.mine(db, "lev")["invites"] == []
    assert sent == []
    response = client.post(CREATE, json=manifest(n))
    assert response.status_code == 201
    room = response.json()
    assert room["pos"] == (36 if n >= 37 else 0)
    assert room["playing"] is bool(n)
    assert room["anchor"]["position_ms"] == (31_000 if n else 0)
    assert [q["ref"] for q in room["queue"]] == refs
    assert len(set(q["entry_id"] for q in room["queue"])) == n
    assert all(q["added_by"] == "mira" for q in room["queue"])
    assert len(rooms.mine(db, "lev")["invites"]) == 1
    assert client.post(CREATE, json=manifest(n)).json() == room
    assert sent == ["lev"]
    assert client.post(CREATE, json=manifest(n, invite=[])).status_code == 409
    assert client.get("/api/rooms").json()["rooms"] == [room]
    with closing(connect(tmp_path / "rooms.db")) as reopened:
        assert rooms.load(reopened, room["id"]) == room
    if n > 36:
        moved, error = rooms.apply(db, room["id"], "mira", {"type": "queue.move", "from": 36, "to": 2},
                                   client_rev=room["rev"])
        assert error is None
        assert moved["pos"] == 2
        assert rooms.load(db, room["id"])["queue"][2] == room["queue"][36]
        assert client.post(CREATE, json=manifest(n)).json() == moved
        assert sent == ["lev"]


def test_missing_part_conflicting_retry_wrong_owner_or_invalid_invite_cannot_publish(client, db):
    refs = ["yt:sample_1"] * 101
    assert client.post(PART, json=part(refs)).is_success
    assert client.post(CREATE, json=manifest(101)).status_code == 409
    assert client.post(PART, json=part(["sc:3"] * 101)).status_code == 409
    assert client.post(PART, json=part(refs, 1), headers=bearer(db, "anya")).is_success
    assert client.post(CREATE, json=manifest(101)).status_code == 409
    assert client.post(PART, json=part(refs, 1)).is_success
    assert client.post(CREATE, json=manifest(101, invite=["lev", "anya"])).status_code == 403
    assert not rooms.mine(db, "lev")["invites"]
    assert not rooms.mine(db, "mira")["rooms"]
    assert client.post(CREATE, json=manifest(101, playing=False)).json()["playing"] is False
    assert client.post(PART, json=part(refs)).is_success
    assert client.post(PART, json=part(["sc:3"] * 101)).status_code == 409


@pytest.mark.parametrize("ref", ["file:///music", "local:42", "sc:123?token=value", "sc:../song",
                                 "https://invalid.test/track", "ym:", "yt:ab cd", "sc:1\n", None, {"ref": "sc:1"}])
def test_only_public_track_references_are_staged(client, db, ref):
    assert client.post(PART, json=part([ref])).status_code == 400
    assert not rooms.mine(db, "mira")["rooms"]


@pytest.mark.parametrize("patch", [{"request_id": ""}, {"total": 1001}, {"total": True}, {"total": -1},
                                   {"part": -1}, {"part": 1}, {"part": False}, {"refs": []}, {"total": 99}])
def test_part_size_index_and_total_are_exact(client, patch):
    assert client.post(PART, json=part(["sc:1"], **patch)).status_code == 400


@pytest.mark.parametrize("patch", [{"pos": 1}, {"pos": -1}, {"pos": False}, {"position_ms": -1},
                                   {"position_ms": 99_999_999}, {"playing": 1}, {"invite": "lev"}])
def test_invalid_anchor_is_not_silently_replaced(client, db, patch):
    assert client.post(PART, json=part(["sc:4"])).is_success
    assert client.post(CREATE, json=manifest(1, **patch)).status_code == 400
    assert not rooms.mine(db, "mira")["rooms"]


def test_staging_expires_and_is_bounded(client, db):
    for i in range(4):
        r = client.post(PART, json=part(["sc:1"], request_id=KEY + str(i)))
        assert r.is_success
    assert client.post(PART, json=part(["sc:1"])).status_code == 429
    rooms.prune(db, now=now_ms() + 16 * 60_000)
    assert client.post(CREATE, json=manifest(1, request_id=KEY + "0")).status_code == 409
    assert client.post(PART, json=part(["sc:1"])).is_success


def test_queue_write_failure_rolls_back_room_members_invites_and_allows_retry(client, db):
    assert client.post(PART, json=part(["sc:1", "sc:2"])).is_success
    db.execute("CREATE TRIGGER failed_entry BEFORE INSERT ON room_queue WHEN NEW.idx=1"
               " BEGIN SELECT RAISE(ABORT, 'test error'); END")
    with pytest.raises(sqlite3.IntegrityError, match="test error"):
        client.post(CREATE, json=manifest(2))
    for table in ("rooms", "room_members", "room_invites", "room_queue"):
        assert not db.execute(f"SELECT 1 FROM {table}").fetchone()
    db.execute("DROP TRIGGER failed_entry")
    assert client.post(CREATE, json=manifest(2)).status_code == 201


def test_clear_belongs_to_host_keeps_members_and_stops_anchor(client, db):
    assert client.post(PART, json=part(["sc:4", "sc:4"])).is_success
    room = client.post(CREATE, json=manifest(2, pos=1)).json()
    rid = room["id"]
    assert rooms.join(db, rid, "lev")[2]
    before = rooms.apply(db, rid, "mira", {"type": "dj.set", "username": "lev", "on": True})[0]
    op = rooms.parse_op({"type": "queue.clear"})
    assert op == {"type": "queue.clear"}
    assert rooms.apply(db, rid, "lev", op) == (None, "forbidden")
    cleared, error = rooms.apply(db, rid, "mira", op, now=102000, client_rev=before["rev"])
    assert error is None
    assert cleared == {**before, "rev": before["rev"] + 1, "queue": [], "pos": 0, "playing": False,
                       "anchor": {"position_ms": 0, "server_ts_ms": 102000}}
    assert rooms.load(db, rid) == cleared
    assert rooms.apply(db, rid, "mira", op, client_rev=cleared["rev"]) == (None, "noop")
    assert client.post(CREATE, json=manifest(2, pos=1)).json() == cleared


def test_upgrade_old_queue_preserves_duplicate_identity(db, tmp_path):
    rid = rooms.create(db, "mira", [])[0]["id"]
    db.execute("ALTER TABLE room_queue DROP COLUMN entry_id")
    db.executemany("INSERT INTO room_queue VALUES (?,?,?,?)", [(rid, i, "sc:22", "mira") for i in range(2)])
    with closing(connect(tmp_path / "rooms.db")) as upgraded:
        room = rooms.load(upgraded, rid)
        first, second = room["queue"]
        assert first["entry_id"] != second["entry_id"]
        moved, error = rooms.apply(upgraded, rid, "mira", {"type": "queue.move", "from": 1, "to": 0},
                                   client_rev=room["rev"])
        assert error is None
        assert moved["queue"] == [second, first]
        assert rooms.load(upgraded, rid) == moved


@pytest.mark.parametrize("endpoint", [PART, CREATE, "classic", "invite"])
@pytest.mark.parametrize("invalidate", ["relogin", "logout", "ban"])
def test_revoked_session_after_reading_body_cannot_mutate_room(client, db, monkeypatch, endpoint, invalidate):
    from sonar.api import rooms as api_rooms

    refs = ["sc:1"]
    if endpoint == CREATE:
        assert client.post(PART, json=part(refs)).is_success
    if endpoint == "invite":
        room_id = client.post("/api/rooms", json={"invite": []}).json()["id"]
    tables = ("room_seeds", "room_seed_parts", "rooms", "room_members", "room_invites", "room_queue")
    before = {name: [tuple(row) for row in db.execute(f"SELECT * FROM {name}")] for name in tables}
    sent = []
    monkeypatch.setattr(api_rooms, "_invite_event", lambda req, rid, host, peers: sent.extend(peers))
    original = api_rooms.small_body
    previous = sessions.by_token(db, client.headers["Authorization"].split()[1])
    assert previous is not None
    replacement = []

    async def read_then_invalidate(request):
        data = await original(request)
        if invalidate == "relogin":
            replacement.append(bearer(db, previous.user_id))
        elif invalidate == "logout":
            sessions.drop(db, previous.id)
        else:
            db.execute("UPDATE users SET banned=1 WHERE id=?", (previous.user_id,))
        return data

    monkeypatch.setattr(api_rooms, "small_body", read_then_invalidate)
    if endpoint == "invite":
        path, payload = f"/api/rooms/{room_id}/invite", {"username": "lev"}
    else:
        path, payload = {
            PART: (PART, part(refs)), CREATE: (CREATE, manifest(len(refs))),
            "classic": ("/api/rooms", {"invite": ["lev"]}),
        }[endpoint]
    response = client.post(path, json=payload)
    assert response.status_code == 401
    assert {name: [tuple(row) for row in db.execute(f"SELECT * FROM {name}")] for name in tables} == before
    assert sent == []
    if invalidate == "relogin":
        monkeypatch.setattr(api_rooms, "small_body", original)
        assert client.post(path, json=payload, headers=replacement[0]).is_success
        assert sent == ([] if endpoint == PART else ["lev"])


def active_part(client, rid, refs, key=KEY, index=0, **kwargs):
    return client.post(f"/api/rooms/{rid}/queue/part", json=part(refs,index,request_id=key), **kwargs)


def active_finish(client, room, refs, key=KEY, mode="append", **kwargs):
    return client.post(f"/api/rooms/{room['id']}/queue/finish",
                       json={"request_id":key,"total":len(refs),"rev":room["rev"],"mode":mode}, **kwargs)


def test_append_existing_room_atomic_anchor_and_exact_replay(client, db):
    room = client.post("/api/rooms", json={"invite":[]}).json()
    rid = room["id"]
    room, _ = rooms.apply(db, rid, "mira", {"type":"queue.add","ref":"sc:1"},client_rev=room["rev"])
    room, _ = rooms.apply(db, rid, "mira", {"type":"play"},client_rev=room["rev"])
    refs = ["sc:2"]*101
    assert active_part(client,rid,refs).is_success
    assert active_finish(client,room,refs).status_code == 409
    assert rooms.load(db,rid) == room
    assert active_part(client,rid,refs,index=1).is_success
    response = active_finish(client,room,refs)
    assert response.status_code == 200
    updated = response.json()["room"]
    assert response.json()["status"] == "appended"
    assert updated["anchor"] == room["anchor"]
    assert updated["playing"] == room["playing"] and updated["pos"] == room["pos"]
    assert updated["rev"] == room["rev"] + 1
    assert [r["ref"] for r in updated["queue"]] == ["sc:1"]+refs
    assert len({r["entry_id"] for r in updated["queue"]}) == 102
    assert active_part(client,rid,refs).is_success
    assert active_finish(client,room,refs).json()["room"] == updated
    assert active_part(client,rid,["sc:3"]*101).status_code == 409
    assert active_part(client,rid,["sc:3"],key="second_request_123456").is_success
    second = active_finish(client,updated,["sc:3"],key="second_request_123456")
    assert second.json()["room"]["queue"][-1]["ref"] == "sc:3"
    assert active_finish(client,room,refs).json()["room"] == second.json()["room"]


def test_active_queue_requires_member_rev_and_capacity(client, db):
    room = client.post("/api/rooms", json={"invite":[]}).json()
    rid = room["id"]
    refs = ["sc:2"]*1000
    assert active_part(client,rid,refs,headers=bearer(db,"anya")).status_code == 404
    assert active_part(client,rid,["local:/private"]).status_code == 400
    for i in range(10):
        assert active_part(client,rid,refs,index=i).is_success
    newer,_=rooms.apply(db,rid,"mira",{"type":"queue.add","ref":"sc:1"},client_rev=room["rev"])
    assert active_finish(client,room,refs).status_code == 409
    assert active_finish(client,newer,refs).status_code == 409
    assert rooms.load(db,rid) == newer


def test_guest_proposal_is_one_moderated_batch(client, db):
    room = client.post("/api/rooms", json={"invite":["lev"]}).json()
    rid=room["id"]
    guest=bearer(db,"lev")
    joined=client.post(f"/api/rooms/{rid}/enter",json={},headers=guest)
    assert joined.is_success
    room=joined.json()
    refs=["sc:2"]*101
    for i in range(2):
        assert active_part(client,rid,refs,index=i,headers=guest).is_success
    assert active_finish(client,room,refs,headers=guest).status_code == 403
    response=active_finish(client,room,refs,mode="propose",headers=guest)
    assert response.is_success and response.json()["status"]=="proposed"
    assert rooms.load(db,rid)==room
    route=f"/api/rooms/{rid}/queue/proposals"
    assert client.get(route,headers=guest).status_code==403
    proposals=client.get(route).json()
    assert len(proposals)==1 and proposals[0]["refs"]==refs and proposals[0]["by"]=="lev"
    resolve=f"/api/rooms/{rid}/queue/resolve"
    decision={"proposal":proposals[0]["id"],"rev":room["rev"],"accept":True}
    assert client.post(resolve,json=decision,headers=guest).status_code==403
    accepted=client.post(resolve,json=decision).json()
    assert accepted["status"]=="accepted"
    assert [q["ref"] for q in accepted["room"]["queue"]]==refs
    assert all(q["added_by"]=="lev" for q in accepted["room"]["queue"])
    assert accepted["room"]["anchor"]==room["anchor"]
    assert client.post(resolve,json=decision).json()==accepted
    assert client.post(resolve,json={**decision,"accept":False}).status_code==409
    assert client.get(route).json()==[]
    assert active_finish(client,room,refs,mode="propose",headers=guest).json()["status"]=="accepted"


def test_rejected_proposal_never_adds_and_lost_membership_cannot_accept(client, db):
    room=client.post("/api/rooms",json={"invite":["lev"]}).json()
    rid=room["id"]
    guest=bearer(db,"lev")
    room=client.post(f"/api/rooms/{rid}/enter",json={},headers=guest).json()
    refs=["sc:2"]
    assert active_part(client,rid,refs,headers=guest).is_success
    assert active_finish(client,room,refs,mode="propose",headers=guest).is_success
    route=f"/api/rooms/{rid}/queue/proposals"
    pid=client.get(route).json()[0]["id"]
    resolve=f"/api/rooms/{rid}/queue/resolve"
    rejected=client.post(resolve,json={"proposal":pid,"rev":room["rev"],"accept":False}).json()
    assert rejected["status"]=="rejected" and rejected["room"]==room
    assert active_part(client,rid,refs,key="another_request_12345",headers=guest).is_success
    assert active_finish(client,room,refs,key="another_request_12345",mode="propose",headers=guest).is_success
    pid=client.get(route).json()[0]["id"]
    newer,_=rooms.apply(db,rid,"lev",{"type":"leave"},client_rev=room["rev"])
    assert client.get(route).json()==[]
    assert client.post(resolve,json={"proposal":pid,"rev":newer["rev"],"accept":True}).status_code==404
    assert rooms.load(db,rid)==newer
