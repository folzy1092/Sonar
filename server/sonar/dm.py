"""Личные сообщения (docs/DM.md, API.md «Личные сообщения»): только между друзьями, без сквозного шифрования, 30 дней.

Правила — те же, что в ядрах клиентов (`lib/dm/dm-core.ts`, `Core/DM/DMCore.swift`):
- текст обрезается по краям, до `TEXT_MAX` символов (кодовых точек), до `ATTACH_MAX` вложений, пустое без вложений
  не уходит; вложение — `track {ref, title, artist, cover_url}` | `playlist {id, title, count, cover_url}` |
  `room {room_id, host, title}`;
- писать можно только другу, если он не закрыл `privacy.messages` (`friends` / `nobody`) и никто никого не заблокировал;
  проверяется при каждой отправке, а не при открытии треда;
- правка — своё, не удалённое, не старше `EDIT_MS`, вложения не меняются; удаление — своё в любое время, место в ленте
  остаётся (`deleted`, текст и вложения стёрты);
- прочитанность — отметкой времени у участника (`read_at`), не флагом на сообщении;
- `id` сообщения может прийти от клиента (`m_…`): повтор после обрыва не создаёт второе;
- хранение — `RETENTION_MS` (30 дней, решение владельца 2026-11-25), чистка — `prune` (раз в час, при работе).
"""
from __future__ import annotations

import hashlib
import json
import re
import secrets
import sqlite3
import time

from . import friends as F
from .db import now_ms, tx

TEXT_MAX = 2000
ATTACH_MAX = 4
EDIT_MS = 48 * 3600_000
RETENTION_MS = 30 * 86_400_000
PAGE = 50
PRUNE_EVERY_S = 3600
_ID = re.compile(r"m_[A-Za-z0-9_-]{6,40}")
_last_prune = 0.0


class DMError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def _s(v, n: int = 300) -> str:
    return v.strip()[:n] if isinstance(v, str) else ""


def clean_attachment(a) -> dict | None:
    """Вложение клиента → допустимая форма (лишние поля выкидываются), мусор — None."""
    if not isinstance(a, dict):
        return None
    kind = a.get("kind")
    if kind == "track" and _s(a.get("ref")) and _s(a.get("title")):
        return {"kind": "track", "ref": _s(a.get("ref"), 200), "title": _s(a.get("title")), "artist": _s(a.get("artist")),
                "cover_url": _s(a.get("cover_url"), 1000) or None}
    if kind == "playlist" and _s(a.get("id")) and _s(a.get("title")):
        n = a.get("count")
        return {"kind": "playlist", "id": _s(a.get("id"), 200), "title": _s(a.get("title")),
                "count": n if isinstance(n, int) and not isinstance(n, bool) and n >= 0 else 0,
                "cover_url": _s(a.get("cover_url"), 1000) or None}
    if kind == "room" and _s(a.get("room_id")):
        return {"kind": "room", "room_id": _s(a.get("room_id"), 100), "host": _s(a.get("host"), 40), "title": _s(a.get("title"))}
    return None


def clean_text(text) -> str:
    t = text.strip() if isinstance(text, str) else ""
    if len(t) > TEXT_MAX:    # Python считает кодовые точки — как `[...text]` в TS
        raise DMError(400, "too_long", f"Сообщение длиннее {TEXT_MAX} символов")
    return t


def can_write(con: sqlite3.Connection, from_id: str, to_id: str) -> bool:
    if not F.are_friends(con, from_id, to_id) or F.either_blocked(con, from_id, to_id):
        return False
    return F.setting(con, to_id, "privacy.messages", "friends") != "nobody"


def thread_with(con: sqlite3.Connection, me: str, username: str) -> str:
    """Личный тред с другом (есть — тот же, нет — создаётся). Не друг или закрыл сообщения — 403."""
    # Решение о создании принимаем под той же блокировкой, что и запись участников.
    with tx(con):
        try:
            peer = F.user_by_name(con, username)["id"]
        except F.FriendError:
            raise DMError(404, "not_found", "Такого пользователя нет") from None
        if peer == me:
            raise DMError(400, "self", "Себе не написать")
        if not can_write(con, me, peer):
            raise DMError(403, "not_allowed", "Писать можно только другу, который не закрыл сообщения")
        r = con.execute("SELECT t.id FROM dm_threads t JOIN dm_members a ON a.thread_id = t.id AND a.user_id = ?"
                        " JOIN dm_members b ON b.thread_id = t.id AND b.user_id = ? WHERE t.room_id IS NULL"
                        " AND (SELECT COUNT(*) FROM dm_members m WHERE m.thread_id = t.id) = 2", (me, peer)).fetchone()
        if r:
            return r["id"]
        tid = "t_" + secrets.token_urlsafe(9)
        now = now_ms()
        con.execute("INSERT INTO dm_threads (id, room_id, created_at) VALUES (?, NULL, ?)", (tid, now))
        con.executemany("INSERT INTO dm_members (thread_id, user_id, read_at) VALUES (?,?,0)", [(tid, me), (tid, peer)])
    return tid


def members(con: sqlite3.Connection, thread_id: str) -> list[str]:
    return [r[0] for r in con.execute("SELECT user_id FROM dm_members WHERE thread_id = ?", (thread_id,))]


# t — проверяемый диалог. Проверяем блокировку в том же снимке, что и членство.
_HIDDEN = """t.room_id IS NULL AND EXISTS (
    SELECT 1 FROM dm_members a JOIN dm_members b ON a.thread_id=b.thread_id
    JOIN user_blocks u ON u.user_id=a.user_id AND u.blocked_id=b.user_id
    WHERE a.thread_id=t.id
)"""


def hidden(con: sqlite3.Connection, thread_id: str) -> bool:
    return con.execute(f"SELECT 1 FROM dm_threads t WHERE t.id=? AND {_HIDDEN}", (thread_id,)).fetchone() is not None


def _member_of(con: sqlite3.Connection, thread_id: str, user_id: str) -> None:
    access = con.execute(
        f"SELECT {_HIDDEN} FROM dm_threads t JOIN dm_members m ON m.thread_id=t.id"
        " WHERE t.id=? AND m.user_id=?", (thread_id, user_id)).fetchone()
    if access is None:
        raise DMError(404, "not_found", "Такого треда нет")
    if access[0]:
        raise DMError(403, "not_allowed", "Диалог недоступен")


def _message(con: sqlite3.Connection, r: sqlite3.Row) -> dict:
    atts = [json.loads(a["data"]) for a in con.execute(
        "SELECT data FROM dm_attachments WHERE message_id = ? ORDER BY idx", (r["id"],))] if not r["deleted"] else []
    who = F.user_row(con, r["from_id"])
    return _serialize_message(r, who["username"] if who else None, atts)


def _serialize_message(r: sqlite3.Row, username: str | None, atts: list[dict]) -> dict:
    return {"id": r["id"], "thread_id": r["thread_id"], "from": username, "text": r["text"],
            "attachments": atts, "reply_to": r["reply_to"], "sent_at": r["sent_at"], "edited_at": r["edited_at"],
            "deleted": bool(r["deleted"])}


def get_message(con: sqlite3.Connection, mid: str) -> dict | None:
    r = con.execute("SELECT * FROM dm_messages WHERE id = ?", (mid,)).fetchone()
    return _message(con, r) if r else None


def threads(con: sqlite3.Connection, me: str) -> list[dict]:
    """Мои треды, свежие сверху: собеседник, последнее сообщение, непрочитанные, отметки прочтения."""
    out = []
    for t in con.execute("SELECT t.id, t.room_id, m.read_at FROM dm_threads t JOIN dm_members m ON m.thread_id = t.id"
                         f" WHERE m.user_id = ? AND NOT ({_HIDDEN})", (me,)).fetchall():
        others = [u for u in members(con, t["id"]) if u != me]
        peer_row = F.user_row(con, others[0]) if len(others) == 1 and not t["room_id"] else None
        last = con.execute("SELECT * FROM dm_messages WHERE thread_id = ? ORDER BY sent_at DESC, id DESC LIMIT 1",
                           (t["id"],)).fetchone()
        peer_read = con.execute("SELECT MIN(read_at) FROM dm_members WHERE thread_id = ? AND user_id != ?",
                                (t["id"], me)).fetchone()[0] or 0
        unread = con.execute("SELECT COUNT(*) FROM dm_messages WHERE thread_id = ? AND from_id != ? AND sent_at > ?"
                             " AND deleted = 0", (t["id"], me, t["read_at"])).fetchone()[0]
        out.append({"id": t["id"], "room_id": t["room_id"], "peer": F.member(con, peer_row) if peer_row else None,
                    "last": _message(con, last) if last else None, "unread": unread,
                    "my_read_at": t["read_at"], "peer_read_at": peer_read})
    out.sort(key=lambda x: -(x["last"]["sent_at"] if x["last"] else 0))
    return out


def messages(con: sqlite3.Connection, me: str, thread_id: str, before: int | None = None, limit: int = PAGE,
             before_id: str | None = None) -> list[dict]:
    """Страница ленты (по `sent_at`, старые первыми). Курсор — (`before`, `before_id`) первого сообщения прошлой
    страницы: два сообщения в одну миллисекунду на стыке страниц не теряются. Без `before_id` — строго раньше `before`."""
    _member_of(con, thread_id, me)
    t = before if before else 2**62
    rows = con.execute(
        "SELECT m.*, u.username AS sender FROM dm_messages m LEFT JOIN users u ON u.id=m.from_id "
        "WHERE m.thread_id = ? AND (m.sent_at, m.id) < (?, ?) ORDER BY m.sent_at DESC, m.id DESC LIMIT ?",
        (thread_id, t, before_id or "", max(1, min(limit, PAGE))),
    ).fetchall()
    # Только сообщения уже проверенного диалога и только текущая страница.
    attachments = {row["id"]: [] for row in rows if not row["deleted"]}
    if attachments:
        slots = ",".join("?" for _ in attachments)
        for mid, data in con.execute(
            f"SELECT message_id, data FROM dm_attachments WHERE message_id IN ({slots}) ORDER BY message_id, idx",
            tuple(attachments),
        ):
            attachments[mid].append(json.loads(data))
    return [_serialize_message(row, row["sender"], attachments.get(row["id"], [])) for row in reversed(rows)]


def message_page(con: sqlite3.Connection, me: str, thread_id: str, before: int | None,
                 limit: int, before_id: str | None) -> dict:
    with tx(con, immediate=False):
        page = messages(con, me, thread_id, before, limit, before_id)
        if not page:
            return {"messages": [], "has_older": False, "unread_before": False}
        first = page[0]
        older = con.execute(
            "SELECT MAX(CASE WHEN from_id != ? AND deleted = 0 THEN sent_at END), COUNT(*)"
            " FROM dm_messages WHERE thread_id = ? AND (sent_at, id) < (?, ?)",
            (me, thread_id, first["sent_at"], first["id"]),
        ).fetchone()
        read_at = con.execute("SELECT read_at FROM dm_members WHERE thread_id = ? AND user_id = ?", (thread_id, me)).fetchone()[0]
        return {"messages": page, "has_older": older[1] > 0, "unread_before": (older[0] or 0) > read_at}


def send(con: sqlite3.Connection, me: str, thread_id: str, body: dict, now: int | None = None) -> tuple[dict, bool]:
    """→ (сообщение, новое ли). Повтор с тем же `id` — то же сообщение, `False`."""
    mid = body.get("id")
    if not isinstance(mid, str) or not _ID.fullmatch(mid):
        mid = "m_" + secrets.token_urlsafe(12)
    text = clean_text(body.get("text"))
    raw = body.get("attachments") or []
    if not isinstance(raw, list) or len(raw) > ATTACH_MAX:
        raise DMError(400, "too_many_attachments", f"Не больше {ATTACH_MAX} вложений")
    atts = [a for a in (clean_attachment(x) for x in raw) if a]
    if not text and not atts:
        raise DMError(400, "empty", "Пустое сообщение")
    reply = body.get("reply_to") if isinstance(body.get("reply_to"), str) else None
    # Сравниваем принятые поля, порядок ключей запроса не влияет. Текст второй раз не храним.
    payload = json.dumps([text, atts, reply], sort_keys=True, separators=(",", ":")).encode()
    digest = hashlib.sha256(payload).digest()
    now = now or now_ms()
    with tx(con):
        _member_of(con, thread_id, me)
        old = con.execute(
            "SELECT m.*, r.payload_digest FROM dm_messages m LEFT JOIN dm_receipts r ON r.message_id=m.id"
            " WHERE m.id=?", (mid,),
        ).fetchone()
        if old is not None:
            if old["thread_id"] != thread_id or old["from_id"] != me:
                raise DMError(409, "id_taken", "Такой id уже занят")
            current = _message(con, old)
            if old["payload_digest"] is None:
                # До появления квитанций можно подтвердить только совпадение с сохранённой записью.
                same = not current["deleted"] and (current["text"], current["attachments"], current["reply_to"]) == (text, atts, reply)
            else:
                same = old["payload_digest"] == digest
            if not same:
                raise DMError(409, "message_conflict", "Под этим номером уже отправлено другое сообщение")
            return current, False
        _may_write(con, me, thread_id)
        if reply and con.execute("SELECT 1 FROM dm_messages WHERE id = ? AND thread_id = ?", (reply, thread_id)).fetchone() is None:
            reply = None
        # `read_at` у всех версий клиента — одна миллисекунда, не пара (время, id).
        # Новый входящий не должен совпасть с уже выданной отметкой даже при остановившихся часах.
        last, receipt = con.execute(
            "SELECT (SELECT MAX(sent_at) FROM dm_messages WHERE thread_id = ?),"
            " (SELECT MAX(read_at) FROM dm_members WHERE thread_id = ?)", (thread_id, thread_id),
        ).fetchone()
        now = max(now, (last or 0) + 1, (receipt or 0) + 1)
        con.execute("INSERT INTO dm_messages (id, thread_id, from_id, text, reply_to, sent_at, edited_at, deleted)"
                    " VALUES (?,?,?,?,?,?,NULL,0)", (mid, thread_id, me, text, reply, now))
        con.execute("INSERT INTO dm_receipts(message_id, payload_digest) VALUES (?, ?)", (mid, digest))
        con.executemany("INSERT INTO dm_attachments (message_id, idx, kind, data) VALUES (?,?,?,?)",
                        [(mid, i, a["kind"], json.dumps(a, ensure_ascii=False)) for i, a in enumerate(atts)])
        message = get_message(con, mid)
    maybe_prune(con)
    return message, True


def _may_write(con: sqlite3.Connection, me: str, thread_id: str) -> None:
    """Личный тред: собеседник всё ещё друг, не заблокирован и не закрыл сообщения (и для новых, и для правок)."""
    room = con.execute("SELECT room_id FROM dm_threads WHERE id = ?", (thread_id,)).fetchone()["room_id"]
    if room:
        return
    for other in members(con, thread_id):
        if other != me and not can_write(con, me, other):
            raise DMError(403, "not_allowed", "Писать можно только другу, который не закрыл сообщения")


def _own(con: sqlite3.Connection, me: str, mid: str) -> sqlite3.Row:
    r = con.execute("SELECT * FROM dm_messages WHERE id = ?", (mid,)).fetchone()
    if r is None or r["from_id"] != me:
        raise DMError(404, "not_found", "Такого сообщения нет")
    return r


def edit(con: sqlite3.Connection, me: str, mid: str, text, now: int | None = None) -> dict:
    r = _own(con, me, mid)
    now = now or now_ms()
    if r["deleted"]:
        raise DMError(409, "deleted", "Сообщение удалено")
    if now - r["sent_at"] > EDIT_MS:
        raise DMError(409, "too_old", "Править можно только 48 часов")
    _may_write(con, me, r["thread_id"])   # заблокировали — правка старого сообщения тоже не доходит
    t = clean_text(text)
    has_atts = con.execute("SELECT 1 FROM dm_attachments WHERE message_id = ?", (mid,)).fetchone() is not None
    if not t and not has_atts:
        raise DMError(400, "empty", "Пустое сообщение")
    con.execute("UPDATE dm_messages SET text = ?, edited_at = ? WHERE id = ?", (t, now, mid))
    return get_message(con, mid)


def delete(con: sqlite3.Connection, me: str, mid: str) -> dict:
    _own(con, me, mid)
    with tx(con):
        con.execute("UPDATE dm_messages SET deleted = 1, text = '' WHERE id = ?", (mid,))
        con.execute("DELETE FROM dm_attachments WHERE message_id = ?", (mid,))
        con.execute("DELETE FROM dm_receipts WHERE message_id = ?", (mid,))
    return get_message(con, mid)


def read(con: sqlite3.Connection, me: str, thread_id: str, at) -> int:
    _member_of(con, thread_id, me)
    at = at if isinstance(at, int) and not isinstance(at, bool) else now_ms()
    # При нескольких отправках за один тик последний выданный sent_at чуть опережает часы.
    # Нельзя принять произвольное время из будущего, но полученную страницу можно отметить сразу.
    newest = con.execute("SELECT MAX(sent_at) FROM dm_messages WHERE thread_id = ?", (thread_id,)).fetchone()[0]
    at = min(at, max(now_ms(), newest or 0))
    con.execute("UPDATE dm_members SET read_at = MAX(read_at, ?) WHERE thread_id = ? AND user_id = ?", (at, thread_id, me))
    return con.execute("SELECT read_at FROM dm_members WHERE thread_id = ? AND user_id = ?", (thread_id, me)).fetchone()[0]


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть сообщения старше 30 дней (вложения — каскадом) и пустые личные треды."""
    cutoff = (now or now_ms()) - RETENTION_MS
    with tx(con):
        n = con.execute("DELETE FROM dm_messages WHERE sent_at < ?", (cutoff,)).rowcount
        con.execute("DELETE FROM dm_threads WHERE room_id IS NULL AND created_at < ? AND NOT EXISTS"
                    " (SELECT 1 FROM dm_messages m WHERE m.thread_id = dm_threads.id)", (cutoff,))
    return n


def maybe_prune(con: sqlite3.Connection) -> None:
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con)
