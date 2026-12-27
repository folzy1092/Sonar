"""Два независимых соединения SQLite и один последний слот комнаты."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from itertools import combinations, permutations
from threading import Event

import pytest

from sonar import rooms
from sonar.db import connect, tx


@pytest.fixture
def people(tmp_path):
    path = tmp_path / "rooms.sqlite"
    with closing(connect(path)) as db, closing(connect(path)) as second:
        names = ["mira", "nika", "kostya", "anya", "lev"]
        db.executemany("INSERT INTO users (id, number, login, username, display_name, created_at)"
                       " VALUES (?, ?, ?, ?, ?, 1)", [(n, i, n, n, n) for i, n in enumerate(names, 1)])
        db.executemany("INSERT INTO friends (a, b, since) VALUES (?, ?, 1)", combinations(sorted(names), 2))
        yield db, second


def contend(db, second, win, wait):
    """Удерживаем запись до первого запроса BEGIN второго соединения, без sleep."""
    attempted = Event()
    second.set_trace_callback(lambda sql: attempted.set() if sql.startswith("BEGIN") else None)
    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            with tx(db):
                result = pool.submit(wait)
                assert attempted.wait(3), "Второй участник не начал запись"
                win()
            return result.result(timeout=3)
    finally:
        second.set_trace_callback(None)


def test_last_slot_is_atomic_and_loser_keeps_invitation(people):
    db, second = people
    rid = rooms.create(db, "mira", ["nika", "kostya", "anya", "lev"])[0]["id"]
    for name in ("nika", "kostya"):
        assert rooms.join(db, rid, name)[2]

    def win():
        assert rooms.join(db, rid, "anya")[2]

    result = contend(db, second, win, lambda: rooms.join(second, rid, "lev"))
    assert result == (None, "full", False)
    room = rooms.load(db, rid)
    assert len(room["members"]) == 4
    assert room["rev"] == 4
    assert rooms.mine(db, "lev")["invites"] == [{"room_id": rid, "from": "mira"}]
    assert rooms.apply(db, rid, "anya", {"type": "leave"})[1] is None
    assert rooms.join(second, rid, "lev")[2]
    assert not rooms.mine(db, "lev")["invites"]


def test_concurrent_queue_appends_keep_both_rows_and_revisions(people):
    db, second = people
    rid = rooms.create(db, "mira", [])[0]["id"]

    def append(con, ref):
        return rooms.apply(con, rid, "mira", {"type": "queue.add", "ref": ref})

    state, error = contend(db, second, lambda: append(db, "sc:1"), lambda: append(second, "sc:2"))
    assert error is None
    assert state["rev"] == 3
    assert [item["ref"] for item in state["queue"]] == ["sc:1", "sc:2"]
    assert rooms.load(db, rid) == state


def test_every_queue_order_and_replayed_commands_keep_current_occurrence(people, playing_queue):
    db, second = people
    rid = playing_queue["id"]
    state = playing_queue

    def once(op):
        nonlocal state
        rev = state["rev"]
        writer, retry = (db, second) if rev % 2 else (second, db)
        state, error = rooms.apply(writer, rid, "mira", op, client_rev=rev)
        assert error is None and state["rev"] == rev + 1
        assert rooms.apply(retry, rid, "mira", op, client_rev=rev) == (None, "stale")
        assert rooms.load(retry, rid) == state
        assert state["playing"] and state["anchor"] == playing_queue["anchor"]
        assert state["queue"][state["pos"]] == playing_queue["queue"][0]

    once({"type": "queue.add", "ref": "sc:1"})
    initial = state["queue"]
    assert len({row["entry_id"] for row in initial}) == 4
    for order in permutations(initial):
        for target, row in enumerate(order):
            source = state["queue"].index(row)
            if source != target:
                once({"type": "queue.move", "from": source, "to": target})
        assert state["queue"] == list(order)

    for row in initial[1:]:
        once({"type": "queue.remove", "index": state["queue"].index(row)})
    assert state["queue"] == initial[:1] and state["pos"] == 0


def test_departed_inviter_cannot_leave_open_invitations(people):
    db, _ = people
    rid = rooms.create(db, "mira", ["nika"])[0]["id"]
    assert rooms.join(db, rid, "nika")[2]
    assert rooms.invite_to(db, rid, "nika", "anya") == "anya"
    assert rooms.apply(db, rid, "nika", {"type": "leave"})[1] is None
    assert rooms.mine(db, "anya")["invites"] == []
    assert rooms.join(db, rid, "anya") == (None, "not_member", False)
    assert rooms.invite_to(db, rid, "mira", "nika") == "nika"
    assert rooms.join(db, rid, "nika")[2]
    assert rooms.join(db, rid, "anya") == (None, "not_member", False)


def test_expiry_hides_invite_and_reissue_grants_new_window(people, monkeypatch):
    db, _ = people
    start = 1_800_000_000_000
    monkeypatch.setattr(rooms, "now_ms", lambda: start)
    rid = rooms.create(db, "mira", ["anya", "lev"])[0]["id"]
    end = start + 24 * 60 * 60 * 1000
    assert rooms.join(db, rid, "anya", now=end - 1)[2]
    monkeypatch.setattr(rooms, "now_ms", lambda: end)
    assert not rooms.mine(db, "lev")["invites"]
    assert rooms.join(db, rid, "lev") == (None, "not_member", False)
    assert rooms.join(db, rid, "anya")[1:] == (None, False)
    assert rooms.invite_to(db, rid, "mira", "lev") == "lev"
    assert rooms.join(db, rid, "lev")[2]


@pytest.mark.asyncio
async def test_slow_leave_notification_cannot_unsubscribe_a_rejoined_guest(people):
    from sonar.live import Conn, Hub

    db, _ = people
    rid = rooms.create(db, "mira", ["nika"])[0]["id"]
    assert rooms.join(db, rid, "nika")[2]
    hub, channel = Hub(), rooms.channel(rid)
    guest = Conn(None, "nika", "phone")
    hub.join(guest, channel)
    guest.room_transport[channel] = 2
    left, error = rooms.apply(db, rid, "nika", {"type": "leave"})
    assert error is None
    delivered = []

    async def receive(event):
        delivered.append(event)
        # Пока старый ответ в пути, со второго устройства снова входят по новому приглашению.
        assert rooms.invite_to(db, rid, "mira", "nika") == "nika"
        assert rooms.join(db, rid, "nika")[2]
        other = Conn(None, "nika", "desktop")
        hub.join(other, channel)
        other.room_transport[channel] = 2
        return True

    guest.send = receive
    await rooms.publish(hub, left, left="nika")
    assert delivered == [{"type": "room.state", "room": left}]
    assert not guest.channels and not guest.room_transport
    assert [(peer.device_id, peer.room_transport[channel]) for peer in hub.channels[channel]] == [("desktop", 2)]


def test_reconnect_rejects_late_leader_change_and_old_controls(people):
    db, second = people
    rid = rooms.create(db, "mira", ["nika", "kostya"])[0]["id"]
    assert rooms.join(db, rid, "nika")[2]
    initial, _, _ = rooms.join(db, rid, "kostya")

    def transfer(con, target, rev):
        return rooms.apply(con, rid, "mira", {"type": "leader.set", "username": target}, client_rev=rev)

    early, error = transfer(db, "nika", initial["rev"])
    assert error is None
    assert rooms.join(second, rid, "mira") == (early, None, False)
    newer, error = transfer(second, "kostya", early["rev"])
    assert error is None
    assert transfer(db, "nika", initial["rev"]) == (None, "stale")
    assert rooms.apply(db, rid, "nika", {"type": "seek", "position_ms": 4000},
                       client_rev=early["rev"]) == (None, "forbidden")
    assert rooms.load(db, rid) == newer
    assert rooms.join(second, rid, "mira") == (newer, None, False)


@pytest.mark.parametrize("operation", [
    {"type": "queue.add", "ref": "sc:3"}, {"type": "queue.remove", "index": 1},
    {"type": "queue.move", "from": 1, "to": 0}, {"type": "dj.set", "username": "nika", "on": True},
    {"type": "close"},
])
def test_replay_on_another_device_cannot_rebase_a_command(people, operation):
    db, second = people
    rid = rooms.create(db, "mira", ["nika"])[0]["id"]
    assert rooms.join(db, rid, "nika")[2]
    first, _ = rooms.apply(db, rid, "mira", {"type": "queue.add", "ref": "sc:1"})
    latest, _ = rooms.apply(second, rid, "mira", {"type": "queue.add", "ref": "sc:2"}, client_rev=first["rev"])
    assert rooms.apply(db, rid, "mira", operation, client_rev=first["rev"]) == (None, "stale")
    assert rooms.load(second, rid) == latest


@pytest.fixture
def playing_queue(people):
    db, _ = people
    rid = rooms.create(db, "mira", ["nika"])[0]["id"]
    assert rooms.join(db, rid, "nika")[2]
    for ref in ["sc:1", "sc:2", "sc:2"]:
        assert rooms.apply(db, rid, "mira", {"type": "queue.add", "ref": ref})[1] is None
    assert rooms.apply(db, rid, "mira", {"type": "play", "position_ms": 2000})[1] is None
    return rooms.load(db, rid)


def participant(room, username="nika"):
    return next(member for member in room["members"] if member["username"] == username)


def change(db, room, by, kind, **fields):
    new, err = rooms.apply(db, room["id"], by, {"type": kind, **fields}, client_rev=room["rev"])
    assert err is None and new["rev"] == room["rev"] + 1
    assert rooms.load(db, room["id"]) == new
    return new


def test_one_vote_per_account_not_per_socket_and_no_extra_vote_on_reentry(people, playing_queue):
    db, second = people
    rid = playing_queue["id"]
    _, a, b = (item["entry_id"] for item in playing_queue["queue"])
    first = change(db, playing_queue, "nika", "queue.vote", entry_id=a, on=True)
    vote = {"type": "queue.vote", "entry_id": a, "on": True}
    assert rooms.apply(second, rid, "nika", vote, client_rev=first["rev"]) == (None, "noop")
    last = change(second, first, "nika", "queue.vote", entry_id=b, on=True)
    assert rooms.apply(db, rid, "nika", vote, client_rev=first["rev"]) == (None, "stale")
    assert rooms.apply(db, rid, "anya", vote, client_rev=last["rev"]) == (None, "not_member")
    assert [m["vote_entry"] for m in last["members"] if m["vote_entry"]] == [b]
    assert last["queue"] == playing_queue["queue"]
    approved = change(second, last, "mira", "queue.editor.set", username="nika", on=True)
    ready = change(db, approved, "nika", "queue.ready", entry_id=a, ready=True)
    assert rooms.join(second, rid, "nika") == (ready, None, False)
    change(db, ready, "nika", "leave")
    assert not db.execute("SELECT 1 FROM room_participation WHERE room_id=?", (rid,)).fetchall()
    assert rooms.invite_to(db, rid, "mira", "nika") == "nika"
    again, _, _ = rooms.join(second, rid, "nika")
    assert participant(again)["vote_entry"] is None and participant(again)["next_ready"] is None
    assert not participant(again)["queue_editor"]
    voted = change(db, again, "nika", "queue.vote", entry_id=a, on=True)
    assert [m["vote_entry"] for m in voted["members"] if m["vote_entry"]] == [a]
    revoked = change(second, voted, "nika", "queue.vote", entry_id=a, on=False)
    assert participant(revoked)["vote_entry"] is None


def test_ready_is_explicit_per_entry_and_decline_does_not_pause(people, playing_queue):
    db, second = people
    base = playing_queue
    current, a, b = (item["entry_id"] for item in base["queue"])
    for user, op in [("nika", {"type": "queue.ready", "entry_id": b, "ready": False}),
                     ("mira", {"type": "queue.vote", "entry_id": current, "on": True})]:
        assert rooms.apply(db, base["id"], user, op, client_rev=base["rev"]) == (None, "bad_index")
    declined = change(db, base, "nika", "queue.ready", entry_id=a, ready=False)
    assert participant(declined)["next_ready"] is False and participant(declined, "mira")["next_ready"] is None
    assert declined["playing"] and declined["anchor"] == base["anchor"] and declined["queue"] == base["queue"]
    retract = change(second, declined, "nika", "queue.ready", entry_id=a, ready=None)
    assert participant(retract)["next_ready"] is None
    yes = change(db, retract, "mira", "queue.ready", entry_id=a, ready=True)
    voted = change(db, yes, "nika", "queue.vote", entry_id=b, on=True)
    moved = change(db, voted, "mira", "queue.move", **{"from": 2, "to": 1})
    assert participant(moved, "mira")["next_ready"] is None
    assert participant(moved)["vote_entry"] == b
    past = change(db, moved, "mira", "next")
    assert participant(past)["vote_entry"] is None
    assert participant(change(second, past, "mira", "prev"))["vote_entry"] is None


def test_editor_is_only_for_queue_until_revocation(people, playing_queue):
    db, second = people
    base, rid = playing_queue, playing_queue["id"]
    grant = {"type": "queue.editor.set", "username": "nika", "on": True}
    add = {"type": "queue.add", "ref": "sc:4"}
    assert rooms.apply(db, rid, "mira", grant) == (None, "stale")
    assert rooms.apply(db, rid, "nika", grant, client_rev=base["rev"]) == (None, "forbidden")
    assert rooms.apply(db, rid, "nika", add) == (None, "forbidden")
    allowed = change(second, base, "mira", "queue.editor.set", username="nika", on=True)
    assert participant(allowed)["queue_editor"] is True
    for kind in ("pause", "next", "speed.set", "dj.set", "leader.set", "queue.clear", "queue.editor.set"):
        assert rooms.apply(db, rid, "nika", {"type": kind}, client_rev=allowed["rev"]) == (None, "forbidden")
    added = change(db, allowed, "nika", "queue.add", ref="sc:4")
    moved = change(db, added, "nika", "queue.move", **{"from": 3, "to": 2})
    removed = change(db, moved, "nika", "queue.remove", index=2)
    revoked = change(second, removed, "mira", "queue.editor.set", username="nika", on=False)
    assert rooms.apply(db, rid, "nika", add, client_rev=removed["rev"]) == (None, "forbidden")
    assert rooms.apply(db, rid, "nika", add) == (None, "forbidden")
    assert rooms.load(db, rid) == revoked and not participant(revoked)["queue_editor"]


def test_choice_payload_has_no_username_path_or_service():
    assert rooms.parse_op({"type": "queue.ready", "entry_id": "r7", "ready": False,
                           "path": "private", "service": "private", "username": "mira"}) == {
                               "type": "queue.ready", "entry_id": "r7", "ready": False}
    assert rooms.parse_op({"type": "queue.vote", "entry_id": "r7", "on": True, "username": "mira"}) == {
        "type": "queue.vote", "entry_id": "r7", "on": True}
    for bad in ({"type": "queue.ready", "entry_id": "r7", "ready": 1},
                {"type": "queue.ready", "entry_id": "r7"},
                {"type": "queue.vote", "entry_id": "", "on": False},
                {"type": "queue.vote", "entry_id": ["r7"], "on": True},
                {"type": "queue.editor.set", "username": "mira", "on": 0}):
        assert rooms.parse_op(bad) is None


def test_old_room_survives_opening_with_new_participation_table(people, playing_queue):
    db, _ = people
    path = db.execute("PRAGMA database_list").fetchone()[2]
    db.execute("DROP TABLE IF EXISTS room_participation")
    with closing(connect(path)) as upgraded:
        state = rooms.load(upgraded, playing_queue["id"])
        assert state == playing_queue and all(m["vote_entry"] is None for m in state["members"])
        granted = change(upgraded, state, "mira", "queue.editor.set", username="nika", on=True)
        closed = change(upgraded, granted, "mira", "close")
        assert not participant(closed)["queue_editor"]
        assert not upgraded.execute("SELECT 1 FROM room_participation").fetchall()
