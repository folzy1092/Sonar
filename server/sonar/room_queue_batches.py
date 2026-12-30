"""Atomic, explicit catalogue queue batches for existing rooms.

Creation seeds remain separate. Only public catalogue references are staged.
Final responses are idempotent for the life of the room; never replay a write.
"""
from __future__ import annotations

import hashlib
import json
import re
import uuid

from . import friends as F, rooms
from .db import now_ms, tx
from .room_seeds import PART_SIZE

REQUEST = re.compile(r"[A-Za-z0-9_-]{16,80}")
PROPOSAL = re.compile(r"[0-9a-f]{32}")
MAX_DRAFTS = 4
MAX_PROPOSALS = 8
MAX_BATCHES = 256  # terminal receipts are retained; do not evict them and replay
TTL_MS = rooms.SEED_TTL_MS


def _error(code, status=409):
    return rooms.RoomError(status, code, {
        "bad_queue": "Проверь состав очереди",
        "queue_changed": "Этот запрос уже содержит другую очередь",
        "queue_incomplete": "Не все части очереди получены",
        "queue_busy": "Слишком много очередей в этой комнате",
        "full": "В очереди комнаты нет места для всех треков",
        "stale": "Комната изменилась. Проверь очередь снова",
        "forbidden": "У этой роли нет прав на это действие",
        "closed": "Комната закрыта",
        "not_member": "Ты больше не в комнате",
    }[code])


def _room_member(con, rid, sender):
    room, me = rooms.load(con, rid), F.user_row(con, sender)
    member = con.execute("SELECT joined_at FROM room_members WHERE room_id=? AND user_id=?", (rid, sender)).fetchone()
    if not room or not me or not member or not rooms._is_member(room, me["username"]):
        raise _error("not_member", 404)
    if room["closed"]:
        raise _error("closed")
    return room, me["username"], member["joined_at"]


def _identity(rid, sender, data):
    request, total = data.get("request_id"), data.get("total")
    if not isinstance(request, str) or not REQUEST.fullmatch(request) or type(total) is not int or not 1 <= total <= rooms.QUEUE_MAX:
        raise _error("bad_queue", 400)
    return (rid, sender, request), total


def _digest(obj):
    return hashlib.sha256(json.dumps(obj, separators=(",", ":"), ensure_ascii=True).encode()).hexdigest()


def prune(con, now):
    # Expired drafts have never been published. Expired proposals keep receipts
    # (cannot reappear on a late retry), but discard their private staging copy.
    con.execute("DELETE FROM room_queue_batches WHERE state='draft' AND created_at<=?", (now - TTL_MS,))
    con.execute("UPDATE room_queue_batch_parts SET payload=NULL WHERE payload IS NOT NULL AND EXISTS "
                "(SELECT 1 FROM room_queue_batches b WHERE b.room_id=room_queue_batch_parts.room_id "
                "AND b.sender_id=room_queue_batch_parts.sender_id AND b.request_id=room_queue_batch_parts.request_id "
                "AND b.state='proposed' AND b.created_at<=?)", (now - TTL_MS,))
    con.execute("UPDATE room_queue_batches SET state='expired' WHERE state='proposed' AND created_at<=?", (now - TTL_MS,))


def _batch(con, key, total, joined):
    row = con.execute("SELECT * FROM room_queue_batches WHERE room_id=? AND sender_id=? AND request_id=?", key).fetchone()
    if row and (row["total"] != total or row["membership_at"] != joined):
        raise _error("queue_changed")
    return row


def put_part(con, rid, sender, data):
    key, total = _identity(rid, sender, data)
    index, refs = data.get("part"), data.get("refs")
    if type(index) is not int or index < 0 or index * PART_SIZE >= total or not isinstance(refs, list) or len(refs) != min(PART_SIZE, total - index * PART_SIZE) or not all(rooms.catalog_ref(r) for r in refs):
        raise _error("bad_queue", 400)
    text = json.dumps(refs, separators=(",", ":"))
    digest = _digest(refs)
    with tx(con):
        _, _, joined = _room_member(con, rid, sender)
        now = now_ms()
        prune(con, now)
        row = _batch(con, key, total, joined)
        if not row:
            count = con.execute("SELECT count(*) FROM room_queue_batches WHERE room_id=?", (rid,)).fetchone()[0]
            drafts = con.execute("SELECT count(*) FROM room_queue_batches WHERE sender_id=? AND state='draft'", (sender,)).fetchone()[0]
            room_drafts = con.execute("SELECT count(*) FROM room_queue_batches WHERE room_id=? AND state='draft'", (rid,)).fetchone()[0]
            if count >= MAX_BATCHES or drafts >= MAX_DRAFTS or room_drafts >= MAX_DRAFTS * rooms.ROOM_MAX_MEMBERS_DEEP:
                raise _error("queue_busy", 429)
            con.execute("INSERT INTO room_queue_batches(room_id,sender_id,request_id,total,created_at,membership_at) VALUES(?,?,?,?,?,?)",
                        (*key, total, now, joined))
        existing = con.execute("SELECT digest FROM room_queue_batch_parts WHERE room_id=? AND sender_id=? AND request_id=? AND part=?", (*key, index)).fetchone()
        if existing:
            if existing["digest"] != digest:
                raise _error("queue_changed")
        else:
            if row and row["state"] != "draft":
                raise _error("queue_changed")
            con.execute("INSERT INTO room_queue_batch_parts(room_id,sender_id,request_id,part,payload,digest) VALUES(?,?,?,?,?,?)",
                        (*key, index, text, digest))
    return {"part": index, "total": total}


def _refs(con, key, total):
    rows = con.execute("SELECT part,payload FROM room_queue_batch_parts WHERE room_id=? AND sender_id=? AND request_id=? ORDER BY part", key).fetchall()
    if [r["part"] for r in rows] != list(range((total + PART_SIZE - 1) // PART_SIZE)) or any(r["payload"] is None for r in rows):
        raise _error("queue_incomplete")
    refs = [ref for row in rows for ref in json.loads(row["payload"])]
    if len(refs) != total or not all(rooms.catalog_ref(r) for r in refs):
        raise _error("queue_incomplete")
    return refs


def _append(con, room, by, refs, rev, now):
    if type(rev) is not int or rev != room["rev"]:
        raise _error("stale")
    if len(room["queue"]) + len(refs) > rooms.QUEUE_MAX:
        raise _error("full")
    # q0..999 are creation seeds, rN are ordinary inserts. Reserve disjoint
    # valid q IDs for batches; old vote/ready parsers also accept them.
    base = (room["rev"] + 1) * rooms.QUEUE_MAX
    entries = [{"ref": ref, "added_by": by, "entry_id": f"q{base+i}"} for i, ref in enumerate(refs)]
    if any(len(q["entry_id"]) > 21 for q in entries):
        raise _error("bad_queue")
    new, err = rooms._ok(room, queue=[*room["queue"], *entries])
    if err or new is None:
        raise _error("bad_queue")
    rooms._commit(con, room, new, now)
    return new


def _discard_payload(con, key):
    con.execute("UPDATE room_queue_batch_parts SET payload=NULL WHERE room_id=? AND sender_id=? AND request_id=?", key)


def finish(con, rid, sender, data):
    key, total = _identity(rid, sender, data)
    mode, rev = data.get("mode"), data.get("rev")
    if mode not in ("append", "propose") or type(rev) is not int or rev < 1:
        raise _error("bad_queue", 400)
    manifest = _digest([mode, rev])
    with tx(con):
        room, by, joined = _room_member(con, rid, sender)
        now = now_ms()
        prune(con, now)
        row = _batch(con, key, total, joined)
        if not row:
            raise _error("queue_incomplete")
        if row["state"] != "draft":
            if row["manifest"] != manifest:
                raise _error("queue_changed")
            return {"status": row["state"], "count": total, "room": room}, None
        if mode == "append" and not rooms.can_edit_queue(room, by):
            raise _error("forbidden", 403)
        if rev != room["rev"]:
            raise _error("stale")
        refs = _refs(con, key, total)
        if mode == "append":
            room = _append(con, room, by, refs, rev, now)
            state, proposal = "appended", None
            _discard_payload(con, key)
        else:
            count, proposed_total = con.execute("SELECT count(*),coalesce(sum(total),0) FROM room_queue_batches WHERE room_id=? AND state='proposed'", (rid,)).fetchone()
            if count >= MAX_PROPOSALS or proposed_total + total > rooms.QUEUE_MAX:
                raise _error("queue_busy", 429)
            state, proposal = "proposed", uuid.uuid4().hex
        con.execute("UPDATE room_queue_batches SET state=?,manifest=?,proposal=? WHERE room_id=? AND sender_id=? AND request_id=?",
                    (state, manifest, proposal, *key))
        return {"status": state, "count": total, "room": room}, room if state == "appended" else None


def proposals(con, rid, user):
    with tx(con):
        room, by, _ = _room_member(con, rid, user)
        if by != room["host"]:
            raise _error("forbidden", 403)
        prune(con, now_ms())
        rows = con.execute("SELECT b.*,u.username FROM room_queue_batches b JOIN users u ON u.id=b.sender_id "
                           "JOIN room_members m ON m.room_id=b.room_id AND m.user_id=b.sender_id AND m.joined_at=b.membership_at "
                           "WHERE b.room_id=? AND b.state='proposed' ORDER BY b.created_at,b.proposal", (rid,)).fetchall()
        return [{"id": b["proposal"], "by": b["username"], "count": b["total"],
                 "refs": _refs(con, (rid, b["sender_id"], b["request_id"]), b["total"])} for b in rows]


def resolve(con, rid, user, data):
    proposal, accept, rev = data.get("proposal"), data.get("accept"), data.get("rev")
    if not isinstance(proposal, str) or not PROPOSAL.fullmatch(proposal) or type(accept) is not bool or type(rev) is not int or rev < 1:
        raise _error("bad_queue", 400)
    with tx(con):
        room, by, _ = _room_member(con, rid, user)
        if by != room["host"]:
            raise _error("forbidden", 403)
        now = now_ms()
        prune(con, now)
        row = con.execute("SELECT * FROM room_queue_batches WHERE room_id=? AND proposal=?", (rid, proposal)).fetchone()
        if not row:
            raise _error("queue_changed")
        state = "accepted" if accept else "rejected"
        if row["state"] == state:
            return {"status": state, "count": row["total"], "room": room}, None
        if row["state"] != "proposed":
            raise _error("queue_changed")
        if room["rev"] != rev:
            raise _error("stale")
        key = (rid, row["sender_id"], row["request_id"])
        if accept:
            _, sender, joined = _room_member(con, rid, row["sender_id"])
            if joined != row["membership_at"]:
                raise _error("queue_changed")
            refs = _refs(con, key, row["total"])
            room = _append(con, room, sender, refs, rev, now)
        _discard_payload(con, key)
        con.execute("UPDATE room_queue_batches SET state=? WHERE room_id=? AND sender_id=? AND request_id=?", (state, *key))
        return {"status": state, "count": row["total"], "room": room}, room if accept else None
