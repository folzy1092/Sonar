"""Два независимых соединения SQLite и один последний слот комнаты."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from itertools import combinations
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
