"""Перенос очереди в новую комнату. Пока нет всех частей, нет ни комнаты, ни приглашений."""
from __future__ import annotations

import hashlib
import json
import re
import sqlite3

from . import rooms
from .db import now_ms, tx
from .rooms import RoomError

PART_SIZE = 100
MAX_OPEN = 4
_REQUEST_ID = re.compile(r"[a-zA-Z0-9_-]{16,80}")


def _invalid():
    return RoomError(400, "bad_queue", "Проверь состав очереди и текущую позицию")


def _conflict():
    return RoomError(409, "queue_changed", "С этим запросом уже передана другая очередь")


def _incomplete():
    return RoomError(409, "queue_incomplete", "Передача очереди прервалась. Отправь её ещё раз")


def _identity(host: str, data: dict) -> tuple[tuple[str, str], int]:
    key, total = data.get("request_id"), data.get("total")
    if not isinstance(key, str) or not _REQUEST_ID.fullmatch(key):
        raise _invalid()
    if type(total) is not int or not 0 <= total <= rooms.QUEUE_MAX:
        raise _invalid()
    return (host, key), total


def _draft(con, key, total, now):
    row = con.execute("SELECT * FROM room_seeds WHERE host_id=? AND request_id=?", key).fetchone()
    if row and not row["room_id"] and row["created_at"] <= now - rooms.SEED_TTL_MS:
        con.execute("DELETE FROM room_seeds WHERE host_id=? AND request_id=?", key)
        return None
    if row and row["total"] != total:
        raise _conflict()
    return row


def _begin(con, key, total, now):
    con.execute("DELETE FROM room_seeds WHERE host_id=? AND room_id IS NULL AND created_at<=?",
                (key[0], now - rooms.SEED_TTL_MS))
    count = con.execute("SELECT count(*) FROM room_seeds WHERE host_id=? AND room_id IS NULL", (key[0],)).fetchone()[0]
    if count >= MAX_OPEN:
        raise RoomError(429, "queue_busy", "Слишком много незавершённых очередей. Попробуй позже")
    con.execute("INSERT INTO room_seeds (host_id, request_id, total, created_at) VALUES (?,?,?,?)",
                (*key, total, now))


def put_part(con: sqlite3.Connection, host: str, data: dict) -> dict:
    key, total = _identity(host, data)
    index, refs = data.get("part"), data.get("refs")
    if type(index) is not int or index < 0 or index * PART_SIZE >= total:
        raise _invalid()
    if not isinstance(refs, list) or len(refs) != min(PART_SIZE, total - index * PART_SIZE):
        raise _invalid()
    if not all(rooms.catalog_ref(ref) for ref in refs):
        raise _invalid()
    payload = json.dumps(refs, separators=(",", ":"))
    digest = hashlib.sha256(payload.encode()).hexdigest()
    with tx(con):
        now = now_ms()
        draft = _draft(con, key, total, now)
        if not draft:
            _begin(con, key, total, now)
        old = con.execute("SELECT digest FROM room_seed_parts WHERE host_id=? AND request_id=? AND part=?",
                          (*key, index)).fetchone()
        if old:
            if old["digest"] != digest:
                raise _conflict()
        else:
            if draft and draft["room_id"]:
                raise _conflict()
            con.execute("INSERT INTO room_seed_parts (host_id, request_id, part, payload, digest)"
                        " VALUES (?,?,?,?,?)", (*key, index, payload, digest))
    return {"part": index, "total": total}


def finish(con: sqlite3.Connection, host: str, data: dict) -> tuple[dict, list[str]]:
    key, total = _identity(host, data)
    pos, position, playing = data.get("pos"), data.get("position_ms"), data.get("playing")
    if type(pos) is not int or not 0 <= pos < max(1, total):
        raise _invalid()
    if type(position) is not int or not 0 <= position <= rooms.MAX_POSITION_MS:
        raise _invalid()
    if not isinstance(playing, bool) or (not total and (playing or position)):
        raise _invalid()
    invite = data.get("invite", [])
    if not isinstance(invite, list) or len(invite) >= rooms.ROOM_MAX_MEMBERS_DEEP or not all(
            isinstance(u, str) and 0 < len(u) <= 100 for u in invite):
        raise _invalid()
    manifest = hashlib.sha256(json.dumps([pos, position, playing, invite]).encode()).hexdigest()
    with tx(con):
        now = now_ms()
        draft = _draft(con, key, total, now)
        if draft and draft["room_id"]:
            if draft["manifest"] != manifest:
                raise _conflict()
            # Ответ потерялся. Восстанавливаем актуальную версию без повторных приглашений и перемотки.
            return rooms.for_member(con, draft["room_id"], host), []
        if not draft:
            if total:
                raise _incomplete()
            _begin(con, key, total, now)
        rows = con.execute("SELECT part, payload FROM room_seed_parts WHERE host_id=? AND request_id=?"
                           " ORDER BY part", key).fetchall()
        if [row["part"] for row in rows] != list(range((total + PART_SIZE - 1) // PART_SIZE)):
            raise _incomplete()
        refs = [ref for row in rows for ref in json.loads(row["payload"])]
        if len(refs) != total:
            raise _incomplete()
        room, peers = rooms.create(con, host, invite, now)
        rid = room["id"]
        con.executemany("INSERT INTO room_queue (room_id, idx, ref, added_by, entry_id) VALUES (?,?,?,?,?)",
                        ((rid, i, ref, host, f"q{i}") for i, ref in enumerate(refs)))
        con.execute("UPDATE rooms SET pos=?, playing=?, anchor_pos=? WHERE id=?", (pos, int(playing), position, rid))
        # После публикации достаточно отпечатков для сверки повторов, без второй копии очереди.
        con.execute("UPDATE room_seed_parts SET payload=NULL WHERE host_id=? AND request_id=?", key)
        con.execute("UPDATE room_seeds SET room_id=?, manifest=? WHERE host_id=? AND request_id=?",
                    (rid, manifest, *key))
        return rooms.load(con, rid), peers
