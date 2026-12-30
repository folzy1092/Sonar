"""Комнаты совместного прослушивания (docs/ROOMS.md, API.md «Комнаты»): модель, права, хранение, живой обработчик.

Правила ядра — порт `windows/src/lib/rooms/room-core.ts` (ПК) и `ios/Sonar/Core/Rooms/RoomCore.swift` (iPhone),
`android/.../core/rooms/RoomCore.kt` (Android): **менять во всех четырёх местах**, в docs/ROOMS.md и в тестах
(`room-core.test.ts`, `RoomCoreTests.swift`, `RoomCoreTest.kt`, `test_rooms.py`).
Сервер — источник истины: клиент шлёт намерение (`room.op`), показывает его только после `room.state` с бо́льшим `rev`.

Что сверх ядра клиентов (только сервер):
- очередь не длиннее `QUEUE_MAX`, `ref` — строка до `REF_MAX`; лишнее — `full` / молчание (битое сообщение игнорируется,
  как в `live.py`);
- хост держит не больше одной открытой комнаты; войти можно только по приглашению (`room_invites`) или участнику;
- отвалившееся соединение — не выход: хост без живого соединения в комнате дольше `HOST_GRACE_S` закрывает её;
- закрытые комнаты стираются через `CLOSED_KEEP_MS` (`prune`).

Комната в памяти — обычный `dict` формы `Room` из `room-core.ts` (снимок уходит клиентам как есть): ядро чистое, ничего
не меняет, каждая принятая операция возвращает новый `dict` с `rev + 1`.
"""
from __future__ import annotations

import asyncio
import logging
import math
import re
import secrets
import sqlite3
import time
from collections import deque
from typing import TYPE_CHECKING, Callable

from . import friends as F
from . import room_blend, subs
from .db import now_ms, tx

if TYPE_CHECKING:  # live.py сам подключает обработчик — импортировать его здесь нельзя (цикл)
    from .live import Conn, Hub

log = logging.getLogger("sonar.rooms")

# Участников бесплатно и с Sonar Deep у хоста (решение владельца 2026-11-25) — как `ROOM_MAX_MEMBERS(_DEEP)` у клиентов.
ROOM_MAX_MEMBERS = 4
ROOM_MAX_MEMBERS_DEEP = 8
START_DELAY_MS = 1500          # новый трек стартует у всех через столько: поток успевает прогреться
PREV_RESTART_MS = 3000         # «назад» дальше 3 с — в начало трека, иначе предыдущий
QUEUE_MAX = 1000
SEED_TTL_MS = 15 * 60_000
REF_MAX = 200
MAX_POSITION_MS = 24 * 3600_000
HOST_GRACE_S = 120             # хост без соединения в комнате дольше этого — комната закрывается
INVITE_TTL_MS = 86_400_000      # одни сутки с отправки или повторного приглашения
CLOSED_KEEP_MS = 7 * 86_400_000
PRUNE_EVERY_S = 3600
OPS_PER_WINDOW = 5             # `room.op` / `room.suggest` от одного человека в одной комнате: не чаще 5 за OPS_WINDOW_S,
OPS_WINDOW_S = 1.0             # лишнее — молча (иначе один клиент гонит запись в базу и рассылку всем)
HITS_PRUNE_AT = 1000           # столько ключей учёта частоты — вычистить давно молчавших
_last_prune = 0.0

PARTICIPATION_OPS = ("queue.editor.set", "queue.vote", "queue.ready")
OPS = ("play", "pause", "speed.set", "seek", "next", "prev", "jump", "queue.add", "queue.remove", "queue.move", "queue.clear",
       "leader.set", "dj.set", "close", "leave", "suggest", *PARTICIPATION_OPS, *room_blend.OPS)

Room = dict
Result = tuple[Room | None, str | None]    # (новая комната, None) | (None, код ошибки)


def room_limit(host_has_deep: bool) -> int:
    """Предел комнаты решает подписка хоста, а не того, кто заходит."""
    return ROOM_MAX_MEMBERS_DEEP if host_has_deep else ROOM_MAX_MEMBERS


def limits() -> dict:
    """`GET /config` → `room_limit`."""
    return {"free": ROOM_MAX_MEMBERS, "deep": ROOM_MAX_MEMBERS_DEEP}


# ---- ядро: роли и права (чистые функции) ----

def _is_member(room: Room, username: str) -> bool:
    return any(m["username"] == username for m in room["members"])


def roles_of(room: Room, username: str) -> list[str]:
    """Роли участника, сильнейшая первой. Не участник — пустой список."""
    if not _is_member(room, username):
        return []
    roles = [r for r, on in (("host", room["host"] == username), ("leader", room["leader"] == username),
                             ("dj", username in room["djs"])) if on]
    return roles or ["listener"]


def can_control(room: Room, username: str) -> bool:
    return _is_member(room, username) and username in (room["host"], room["leader"])


def can_edit_queue(room: Room, username: str) -> bool:
    return any(m["username"] == username and (m.get("queue_editor") is True or username in room["djs"]
               or username in (room["host"], room["leader"])) for m in room["members"])


def can_manage_roles(room: Room, username: str) -> bool:
    return _is_member(room, username) and room["host"] == username


def can(room: Room, username: str, op: str, *, target: str | None = None) -> bool:
    """Права операции; target сужает единственное исключение для возврата пульта."""
    if op == "join":
        return not room["closed"]
    if not _is_member(room, username):
        return False
    if op in ("leave", "suggest", "queue.ready", "queue.vote"):
        return True
    if op == "blend.ready":
        return True
    if op == "blend.finish":
        return username == room["leader"]
    if op in ("play", "pause", "blend.offer", "blend.start", "blend.cancel"):
        return username == room["host"]
    if op == "speed.set":
        return username == room["host"] or username in room["djs"]
    if op in ("seek", "next", "prev", "jump"):
        return can_control(room, username)
    if op in ("queue.add", "queue.remove", "queue.move"):
        return can_edit_queue(room, username)
    if op == "leader.set":
        return can_manage_roles(room, username) or (
            username == room["leader"] and username != room["host"]
            and target == room["host"] and _is_member(room, room["host"]))
    if op in ("dj.set", "queue.editor.set"):
        return can_manage_roles(room, username)
    return op in ("close", "queue.clear") and room["host"] == username


def anchor_position(room: Room, server_now: int) -> int:
    """Позиция лидера сейчас по якорю (часы сервера)."""
    a = room["anchor"]
    if not room["playing"]:
        return a["position_ms"]
    elapsed = max(0, server_now - a["server_ts_ms"])
    return a["position_ms"] + (elapsed * round(room.get("speed", 1) * 100) + 50) // 100


def moved_pos(pos: int, src: int, dst: int) -> int:
    """Куда уезжает играющий трек после перестановки `src → dst`."""
    if src == pos:
        return dst
    if src < pos <= dst:
        return pos - 1
    if dst <= pos < src:
        return pos + 1
    return pos


def _fresh_member(member: dict) -> dict:
    return {**member, "queue_editor": False, "vote_entry": None, "next_ready": None}


def _next_entry(room: Room) -> str | None:
    index = room["pos"] + 1
    return room["queue"][index].get("entry_id") if index < len(room["queue"]) else None


def _ok(room: Room, **patch) -> Result:
    new = {**room, **patch, "rev": room["rev"] + 1}
    if "blend" in new:
        room_blend.reconcile(new, patch)
    if new["closed"]:
        new["members"] = [_fresh_member(m) for m in new["members"]]
    elif "queue" in patch or "pos" in patch:
        # Одинаковые песни в разных местах очереди могут иметь разные голоса и готовность.
        future = {q.get("entry_id") for q in new["queue"][new["pos"] + 1:]}
        same_next = _next_entry(new) == _next_entry(room)
        new["members"] = [{**m, "vote_entry": m.get("vote_entry") if m.get("vote_entry") in future else None,
                           "next_ready": m.get("next_ready") if same_next else None} for m in new["members"]]
    return new, None


def _fail(code: str) -> Result:
    return None, code


def _in_range(items: list, i) -> bool:
    return isinstance(i, int) and not isinstance(i, bool) and 0 <= i < len(items)


def _at(room: Room, now: int, position_ms: int, playing: bool | None = None) -> dict:
    """Якорь «сейчас» на позиции; `playing` не задан — как было."""
    return {"anchor": {"server_ts_ms": now, "position_ms": max(0, position_ms)},
            "playing": room["playing"] if playing is None else playing}


def _start_track(now: int, pos: int) -> dict:
    """Новый трек: якорь в будущем на нуле, у каждого успевает прогреться поток."""
    return {"pos": pos, "anchor": {"server_ts_ms": now + START_DELAY_MS, "position_ms": 0}}


def _op_play(room: Room, by: str, op: dict, now: int) -> Result:
    if room["playing"]:
        return _fail("noop")
    pos = op["position_ms"] if op.get("position_ms") is not None else anchor_position(room, now)
    if room.get("blend") and pos != room["anchor"]["position_ms"]:
        return _ok(room, blend=None, **_at(room, now, pos, True))
    return _ok(room, **_at(room, now, pos, True))


def _op_pause(room: Room, by: str, op: dict, now: int) -> Result:
    return _fail("noop") if not room["playing"] else _ok(room, **_at(room, now, anchor_position(room, now), False))


def _valid_speed(v) -> bool:
    # Сотые для всех трёх плееров. Сравнение диапазона до умножения исключает бесконечность и огромные int.
    return type(v) in (int, float) and 0.5 <= v <= 2 and round(v, 2) == v


def _reanchor(room: Room, now: int) -> dict:
    """Переносим точку отсчёта, сохраняя назначенный старт и прежнюю позицию."""
    start = max(now, room["anchor"]["server_ts_ms"]) if room["playing"] else now
    return {"server_ts_ms": start, "position_ms": anchor_position(room, now)}


def _op_speed(room: Room, by: str, op: dict, now: int) -> Result:
    speed = op.get("speed")
    if not _valid_speed(speed):
        return _fail("bad_speed")
    if speed == room.get("speed", 1):
        return _fail("noop")
    return _ok(room, speed=speed, anchor=_reanchor(room, now))


def _op_seek(room: Room, by: str, op: dict, now: int) -> Result:
    return _ok(room, blend=None, **_at(room, now, op["position_ms"]))


def _op_next(room: Room, by: str, op: dict, now: int) -> Result:
    if room["pos"] + 1 >= len(room["queue"]):
        return _fail("bad_index")
    return _ok(room, **_start_track(now, room["pos"] + 1))


def _op_prev(room: Room, by: str, op: dict, now: int) -> Result:
    # как у плеера: дальше 3 с — в начало трека, иначе — предыдущий
    if anchor_position(room, now) > PREV_RESTART_MS or room["pos"] == 0:
        return _ok(room, blend=None, **_at(room, now, 0))
    return _ok(room, **_start_track(now, room["pos"] - 1))


def _op_jump(room: Room, by: str, op: dict, now: int) -> Result:
    return _ok(room, **_start_track(now, op["index"])) if _in_range(room["queue"], op["index"]) else _fail("bad_index")


def _op_queue_add(room: Room, by: str, op: dict, now: int) -> Result:
    if len(room["queue"]) >= QUEUE_MAX:
        return _fail("full")
    return _ok(room, queue=[*room["queue"], {"ref": op["ref"], "added_by": by, "entry_id": f'r{room["rev"] + 1}'}])


def _op_queue_clear(room: Room, by: str, op: dict, now: int) -> Result:
    if not room["queue"] and not room["playing"]:
        return _fail("noop")
    return _ok(room, queue=[], pos=0, **_at(room, now, 0, False))


def _op_queue_remove(room: Room, by: str, op: dict, now: int) -> Result:
    i = op["index"]
    if not _in_range(room["queue"], i) or i == room["pos"]:   # играющий трек убрать нельзя
        return _fail("bad_index")
    return _ok(room, queue=[q for n, q in enumerate(room["queue"]) if n != i],
               pos=room["pos"] - 1 if i < room["pos"] else room["pos"])


def _op_queue_move(room: Room, by: str, op: dict, now: int) -> Result:
    src, dst = op["from"], op["to"]
    if not _in_range(room["queue"], src) or not _in_range(room["queue"], dst):
        return _fail("bad_index")
    if src == dst:
        return _fail("noop")
    queue = list(room["queue"])
    queue.insert(dst, queue.pop(src))
    return _ok(room, queue=queue, pos=moved_pos(room["pos"], src, dst))


def _op_participation(room: Room, by: str, op: dict, now: int) -> Result:
    target = op["username"] if op["type"] == "queue.editor.set" else by
    member = next((m for m in room["members"] if m["username"] == target), None)
    if member is None:
        return _fail("no_user")
    if op["type"] == "queue.editor.set":
        if target == room["host"]:
            return _fail("forbidden")
        field, value = "queue_editor", op["on"]
    elif op["type"] == "queue.ready":
        if op["entry_id"] != _next_entry(room):
            return _fail("bad_index")
        field, value = "next_ready", op["ready"]
    else:
        entry = op["entry_id"]
        if not any(q.get("entry_id") == entry for q in room["queue"][room["pos"] + 1:]):
            return _fail("bad_index")
        if not op["on"] and member.get("vote_entry") != entry:
            return _fail("noop")
        field, value = "vote_entry", entry if op["on"] else None
    if member.get(field) == value:
        return _fail("noop")
    return _ok(room, members=[{**m, field: value} if m is member else m for m in room["members"]])


def _op_leader_set(room: Room, by: str, op: dict, now: int) -> Result:
    if not can(room, by, "leader.set", target=op["username"]):
        return _fail("forbidden")
    if not _is_member(room, op["username"]):
        return _fail("no_user")
    if room["leader"] == op["username"]:
        return _fail("noop")
    # новый лидер подхватывает с той же точки — у слушателей ничего не дёргается
    return _ok(room, leader=op["username"], anchor=_reanchor(room, now))


def _op_dj_set(room: Room, by: str, op: dict, now: int) -> Result:
    name, on = op["username"], op["on"]
    if not _is_member(room, name):
        return _fail("no_user")
    if (name in room["djs"]) == on:
        return _fail("noop")
    return _ok(room, djs=[*room["djs"], name] if on else [u for u in room["djs"] if u != name])


def _op_close(room: Room, by: str, op: dict, now: int) -> Result:
    return _ok(room, closed=True, playing=False)


def _op_suggest(room: Room, by: str, op: dict, now: int) -> Result:
    return _fail("noop")   # состояние не меняет: предложение уходит лидеру и диджеям отдельным событием


def _op_leave(room: Room, by: str, op: dict, now: int) -> Result:
    members = [m for m in room["members"] if m["username"] != by]
    if room["host"] == by:   # ушёл хост — комната закрывается: чужую комнату без хозяина никто не закроет
        return _ok(room, closed=True, playing=False, members=members)
    djs = [u for u in room["djs"] if u != by]
    if room["leader"] != by:
        return _ok(room, members=members, djs=djs)
    # ушёл лидер — пульт возвращается хосту с той же точки
    return _ok(room, members=members, djs=djs, leader=room["host"],
               anchor=_reanchor(room, now))


_OP_HANDLERS: dict[str, Callable[[Room, str, dict, int], Result]] = {
    "speed.set": _op_speed, "play": _op_play, "pause": _op_pause, "seek": _op_seek, "next": _op_next, "prev": _op_prev, "jump": _op_jump,
    "queue.clear": _op_queue_clear, "queue.add": _op_queue_add, "queue.remove": _op_queue_remove, "queue.move": _op_queue_move,
    **dict.fromkeys(PARTICIPATION_OPS, _op_participation),
    "leader.set": _op_leader_set, "dj.set": _op_dj_set, "close": _op_close, "leave": _op_leave, "suggest": _op_suggest,
}


def apply_op(room: Room, by: str, op: dict, server_now: int, max_members: int = ROOM_MAX_MEMBERS) -> Result:
    """Применить операцию участника `by` в момент `server_now`. Исходную комнату не меняет.
    Принятая — `rev + 1`; отказ — `(None, код)`; `noop` — «ничего не поменялось» (молча, без рассылки)."""
    if room["closed"]:
        return _fail("closed")
    if op["type"] == "join":
        member = op["member"]
        if member["username"] != by:
            return _fail("forbidden")
        if _is_member(room, by):
            return _fail("noop")
        if len(room["members"]) >= max_members:
            return _fail("full")
        return _ok(room, members=[*room["members"], _fresh_member(member)])
    if not _is_member(room, by):
        return _fail("not_member")
    if not can(room, by, op["type"], target=op.get("username") if op["type"] == "leader.set" else None):
        return _fail("forbidden")
    if op["type"] in room_blend.OPS:
        if room_blend.parse(op, MAX_POSITION_MS) is None:
            return _fail("bad_plan")
        patch, error = room_blend.change(room, by, op, server_now, anchor_position(room, server_now))
        return _fail(error) if error else _ok(room, **patch)
    return _OP_HANDLERS[op["type"]](room, by, op, server_now)


def new_room(room_id: str, host: dict, server_now: int) -> Room:
    """Пустая комната хоста: он же лидер и единственный участник; открывается на паузе."""
    return {"id": room_id, "host": host["username"], "leader": host["username"], "djs": [], "members": [_fresh_member(host)],
            "queue": [], "pos": 0, "playing": False, "speed": 1, "anchor": {"server_ts_ms": server_now, "position_ms": 0},
            "rev": 1, "closed": False}


# ---- разбор сообщения клиента ----

def _num(v, integral: bool = False) -> int | None:
    """Число из JSON → int. Дробное (позиция из `currentTime * 1000`) округляется; `integral` — только целые."""
    if isinstance(v, bool) or not isinstance(v, (int, float)) or (isinstance(v, float) and not math.isfinite(v)):
        return None
    if integral and v != int(v):
        return None
    return int(round(v))


def _position(v) -> int | None:
    n = _num(v)
    return n if n is not None and 0 <= n <= MAX_POSITION_MS else None


_CATALOG_REF = re.compile(r"(?:sc|ym):[0-9]{1,24}|yt:[a-zA-Z0-9_-]{1,32}|sp:[a-zA-Z0-9]{1,32}|vk:-?[0-9]{1,20}_[0-9]{1,20}")


def catalog_ref(v) -> bool:
    return isinstance(v, str) and len(v) <= REF_MAX and _CATALOG_REF.fullmatch(v) is not None


def _ref(v) -> str | None:
    return v.strip() if isinstance(v, str) and catalog_ref(v.strip()) else None


def _name(v) -> str | None:
    return v.strip().removeprefix("@").lower() if isinstance(v, str) and v.strip() else None


def parse_op(raw) -> dict | None:
    """Операция клиента → чистая форма (лишние поля выкидываются); мусор — None (сервер его игнорирует)."""
    if not isinstance(raw, dict) or raw.get("type") not in OPS:
        return None
    t = raw["type"]
    if t in room_blend.OPS:
        return room_blend.parse(raw, MAX_POSITION_MS)
    if t == "speed.set":
        return {"type": t, "speed": raw["speed"]} if _valid_speed(raw.get("speed")) else None
    if t == "play":
        pos = _position(raw.get("position_ms"))
        return None if raw.get("position_ms") is not None and pos is None else {"type": t, "position_ms": pos}
    if t in ("pause", "seek"):
        pos = _position(raw.get("position_ms"))
        return None if pos is None else {"type": t, "position_ms": pos}
    if t in ("jump", "queue.remove"):
        i = _num(raw.get("index"), True)
        return None if i is None else {"type": t, "index": i}
    if t == "queue.move":
        a, b = _num(raw.get("from"), True), _num(raw.get("to"), True)
        return None if a is None or b is None else {"type": t, "from": a, "to": b}
    if t in ("queue.add", "suggest"):
        ref = _ref(raw.get("ref"))
        return None if ref is None else {"type": t, "ref": ref}
    if t == "leader.set":
        name = _name(raw.get("username"))
        return None if name is None else {"type": t, "username": name}
    if t in ("queue.vote", "queue.ready"):
        entry = raw.get("entry_id")
        if not isinstance(entry, str) or not re.fullmatch(r"[rql][0-9]{1,20}", entry):
            return None
        field = "on" if t == "queue.vote" else "ready"
        if field not in raw or not (isinstance(raw[field], bool) or (field == "ready" and raw[field] is None)):
            return None
        return {"type": t, "entry_id": entry, field: raw[field]}
    if t in ("dj.set", "queue.editor.set"):
        name = _name(raw.get("username"))
        return None if name is None or not isinstance(raw.get("on"), bool) else {"type": t, "username": name, "on": raw["on"]}
    return {"type": t}


# ---- хранение ----

class RoomError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def load(con: sqlite3.Connection, room_id: str) -> Room | None:
    """Снимок комнаты — ровно `Room` из `room-core.ts`."""
    with tx(con, immediate=False):
        r = con.execute("SELECT r.*, h.username AS host, l.username AS leader, b.plan AS blend_plan FROM rooms r"
                        " JOIN users h ON h.id = r.host_id JOIN users l ON l.id = r.leader_id"
                        " LEFT JOIN room_blends b ON b.room_id = r.id WHERE r.id = ?",
                        (room_id,)).fetchone()
        if r is None:
            return None
        rows = con.execute("SELECT u.id, u.username, u.display_name, m.dj, p.queue_editor, p.vote_entry, p.next_ready"
                           " FROM room_members m JOIN users u ON u.id = m.user_id"
                           " LEFT JOIN room_participation p ON p.room_id=m.room_id AND p.user_id=m.user_id"
                           " WHERE m.room_id = ? ORDER BY m.joined_at, u.username", (room_id,)).fetchall()
        queue = con.execute("SELECT q.ref, q.entry_id, q.idx, COALESCE(u.username, '') AS added_by FROM room_queue q"
                            " LEFT JOIN users u ON u.id = q.added_by WHERE q.room_id = ? ORDER BY q.idx", (room_id,)).fetchall()
        return {**room_blend.decode(r["blend_plan"]), "id": r["id"], "host": r["host"],
                "leader": r["leader"], "djs": [m["username"] for m in rows if m["dj"]],
                "members": [{**card, "queue_editor": bool(row["queue_editor"]), "vote_entry": row["vote_entry"],
                             "next_ready": None if row["next_ready"] is None else bool(row["next_ready"])}
                            for card, row in zip(F.members(con, rows), rows)],
                "queue": [{"ref": q["ref"], "added_by": q["added_by"],
                           "entry_id": q["entry_id"] or f'l{q["idx"]}'} for q in queue],
                "pos": r["pos"], "playing": bool(r["playing"]), "speed": r["speed_hundredths"] / 100,
                "anchor": {"server_ts_ms": r["anchor_ts"], "position_ms": r["anchor_pos"]},
                "rev": r["rev"], "closed": r["closed_at"] is not None}


def _ids(con: sqlite3.Connection, names: set[str]) -> dict[str, str]:
    if not names:
        return {}
    q = ",".join("?" * len(names))
    return {r["username"]: r["id"] for r in con.execute(f"SELECT id, username FROM users WHERE username IN ({q})", tuple(names))}


def _commit(con: sqlite3.Connection, old: Room, new: Room, now: int) -> None:
    """Записать принятую операцию (`old → new`) одной транзакцией: `rev + 1` и всё, что поменялось."""
    names = {new["leader"], *(m["username"] for m in new["members"]), *(m["username"] for m in old["members"]),
             *(q["added_by"] for q in new["queue"] if q["added_by"])}
    ids = _ids(con, names)
    with tx(con):
        room_blend.save(con, old, new)
        con.execute("UPDATE rooms SET leader_id = ?, pos = ?, playing = ?, anchor_ts = ?, anchor_pos = ?, rev = ?,"
                    " speed_hundredths = ?, closed_at = COALESCE(closed_at, ?) WHERE id = ?",
                    (ids[new["leader"]], new["pos"], int(new["playing"]), new["anchor"]["server_ts_ms"],
                     new["anchor"]["position_ms"], new["rev"], round(new["speed"] * 100),
                     now if new["closed"] else None, new["id"]))
        if new["closed"]:
            con.execute("DELETE FROM room_access WHERE room_id=?", (new["id"],))
        before = {m["username"] for m in old["members"]}
        after = {m["username"] for m in new["members"]}
        for name in before - after:
            con.execute("DELETE FROM room_invites WHERE room_id = ? AND from_id = ?", (new["id"], ids[name]))
            con.execute("DELETE FROM room_members WHERE room_id = ? AND user_id = ?", (new["id"], ids[name]))
        for name in after - before:
            con.execute("INSERT OR IGNORE INTO room_members (room_id, user_id, dj, joined_at) VALUES (?,?,0,?)",
                        (new["id"], ids[name], now))
        if old["djs"] != new["djs"] or after != before:
            for name in after:
                con.execute("UPDATE room_members SET dj = ? WHERE room_id = ? AND user_id = ?",
                            (int(name in new["djs"]), new["id"], ids[name]))
        if old["members"] != new["members"]:
            previous = {m["username"]: m for m in old["members"]}
            for member in new["members"]:
                name = member["username"]
                if member == previous.get(name):
                    continue
                key = (new["id"], ids[name])
                if member["queue_editor"] or member["vote_entry"] or member["next_ready"] is not None:
                    con.execute("INSERT OR REPLACE INTO room_participation"
                                " (room_id, user_id, queue_editor, vote_entry, next_ready) VALUES (?,?,?,?,?)",
                                (*key, member["queue_editor"], member["vote_entry"], member["next_ready"]))
                elif name in previous:
                    con.execute("DELETE FROM room_participation WHERE room_id=? AND user_id=?", key)
        if old["queue"] != new["queue"]:
            con.execute("DELETE FROM room_queue WHERE room_id = ?", (new["id"],))
            con.executemany("INSERT INTO room_queue (room_id, idx, ref, added_by, entry_id) VALUES (?,?,?,?,?)",
                            [(new["id"], i, q["ref"], ids.get(q["added_by"]), q["entry_id"]) for i, q in enumerate(new["queue"])])


def _host_id(con: sqlite3.Connection, room_id: str) -> str | None:
    r = con.execute("SELECT host_id FROM rooms WHERE id = ?", (room_id,)).fetchone()
    return r["host_id"] if r else None


def members_limit(con: sqlite3.Connection, room_id: str) -> int:
    host = _host_id(con, room_id)
    return room_limit(host is not None and host in subs.deep_ids(con, [host]))


def apply(con: sqlite3.Connection, room_id: str, user_id: str, op: dict, now: int | None = None,
          *, client_rev: int | None = None, speed_supported: bool = True,
          blend_peers: set[str] | None = None) -> Result:
    """Захватываем запись до чтения версии, иначе два соединения могут записать один и тот же rev + 1."""
    with tx(con):
        now = now or now_ms()
        room, me = load(con, room_id), F.user_row(con, user_id)
        if room is None or me is None or not _is_member(room, me["username"]):
            return _fail("not_member")      # постороннему — `not_member` раньше `closed`: закрытая комната не выдаётся
        # Версия и право сверяются с тем же состоянием, в которое пишем. Старые пульты присылают 0.
        kind = op["type"]
        target = op.get("username") if kind == "leader.set" else None
        if not room["closed"] and can(room, me["username"], kind, target=target):
            required = kind in ("queue.clear", "queue.remove", "queue.move", "speed.set", *PARTICIPATION_OPS,
                                *room_blend.OPS) or (kind == "leader.set" and me["username"] != room["host"])
            legacy = client_rev is None or (type(client_rev) is int and client_rev == 0)
            # Роли, закрытие и правки очереди тоже относятся к показанному снимку.
            # Старый пульт без версии по-прежнему может управлять комнатой.
            if required or (kind != "leave" and not legacy):
                if type(client_rev) is not int or client_rev != room["rev"]:
                    return _fail("stale")
            if kind in ("blend.offer", "blend.start"):
                if not room_blend.authorized(con, user_id, now):
                    return _fail("forbidden")
                participants = {row[0] for row in con.execute("SELECT user_id FROM room_members WHERE room_id=?", (room_id,))}
                if blend_peers != participants:
                    return _fail("incompatible")
            if kind == "speed.set" and op.get("speed") != 1 and not speed_supported:
                return _fail("incompatible")
        new, err = apply_op(room, me["username"], op, now, members_limit(con, room_id))
        if new is None:
            return _fail(err)
        _commit(con, room, new, now)
        return new, None


def separate_blocked(con: sqlite3.Connection, by: str, peer: str) -> list[tuple[Room, str]]:
    """В транзакции блокировки. Только хозяин может исключить другого участника."""
    shared = con.execute(
        "SELECT r.id, r.host_id FROM rooms r JOIN room_members a ON a.room_id=r.id"
        " JOIN room_members b ON b.room_id=r.id WHERE a.user_id=? AND b.user_id=? AND r.closed_at IS NULL",
        (by, peer)).fetchall()
    # Старые приглашения третьих лиц не должны ожить после снятия блокировки.
    for member, guest in ((by, peer), (peer, by)):
        con.execute("DELETE FROM room_invites WHERE user_id=? AND room_id IN"
                    " (SELECT room_id FROM room_members WHERE user_id=?)", (guest, member))
    changes = []
    for row in shared:
        left = peer if row["host_id"] == by else by
        room, err = apply(con, row["id"], left, {"type": "leave"})
        if room is None:
            raise F.FriendError(409, err or "stale", "Состав комнаты изменился")
        changes.append((room, left))
    return changes


def invited(con: sqlite3.Connection, room_id: str, user_id: str, now: int) -> bool:
    invite = con.execute("SELECT i.from_id FROM room_invites i JOIN room_members m"
                         " ON m.room_id = i.room_id AND m.user_id = i.from_id"
                         " WHERE i.room_id = ? AND i.user_id = ? AND i.created_at > ?",
                         (room_id, user_id, now - INVITE_TTL_MS)).fetchone()
    return invite is not None and _may_invite(con, invite["from_id"], user_id, room_id)


def access(con: sqlite3.Connection, room_id: str) -> tuple[int, bool, str | None]:
    """Внутренние настройки входа. В общий снимок комнаты не попадают."""
    row = con.execute("SELECT version,paused,password_hash FROM room_access WHERE room_id=?", (room_id,)).fetchone()
    return (row[0], bool(row[1]), row[2]) if row else (0, False, None)


def join(con: sqlite3.Connection, room_id: str, user_id: str, now: int | None = None, *,
         speed_supported: bool = True, blend_supported: bool = False, new_socket: bool = False,
         verified_version: int | None = None) -> tuple[Room | None, str | None, bool]:
    """Вход: участник — получает снимок (без `rev + 1`); приглашённый — становится участником; чужой — `not_member`.
    → (комната, ошибка, поменялась ли комната: нужна ли рассылка всем)."""
    with tx(con):
        now = now or now_ms()
        room, me = load(con, room_id), F.user_row(con, user_id)
        if room is None or me is None:
            return None, "not_member", False
        incompatible = not room["closed"] and (
            (not speed_supported and room["speed"] != 1)
            or (not blend_supported and room.get("blend", {}).get("stage") == "armed")
        )
        if _is_member(room, me["username"]):
            if incompatible:
                return None, "incompatible", False
            plan = room.get("blend")
            if new_socket and plan and plan["stage"] == "preparing" and me["username"] in plan["ready"]:
                # После смены подключения нет подтверждения, что новая дека уже готова.
                ready = [name for name in plan["ready"] if name != me["username"]]
                new, _ = _ok(room, blend={**plan, "ready": ready})
                _commit(con, room, new, now)
                return new, None, True
            return room, None, False
        if not invited(con, room_id, user_id, now):
            return None, "not_member", False
        if room["closed"]:
            return None, "closed", False
        version, paused, password_hash = access(con, room_id)
        if paused:
            return None, "entry_paused", False
        if password_hash is not None and verified_version != version:
            return None, "password_required", False
        if incompatible:
            return None, "incompatible", False
        new, err = apply_op(room, me["username"], {"type": "join", "member": F.member(con, me)}, now, members_limit(con, room_id))
        if new is None:
            return None, err, False
        _commit(con, room, new, now)
        con.execute("DELETE FROM room_invites WHERE room_id = ? AND user_id = ?", (room_id, user_id))
        return new, None, True


def mine(con: sqlite3.Connection, user_id: str) -> dict:
    """Мои открытые комнаты и приглашения, на которые я ещё не ответил."""
    with tx(con, immediate=False):
        ids = [r[0] for r in con.execute("SELECT m.room_id FROM room_members m JOIN rooms r ON r.id = m.room_id"
                                         " WHERE m.user_id = ? AND r.closed_at IS NULL ORDER BY r.created_at", (user_id,))]
        invites = con.execute("SELECT i.room_id, i.from_id, u.username AS \"from\" FROM room_invites i JOIN rooms r ON r.id = i.room_id"
                              " JOIN room_members m ON m.room_id = i.room_id AND m.user_id = i.from_id"
                              " JOIN users u ON u.id = i.from_id WHERE i.user_id = ? AND r.closed_at IS NULL"
                              " AND i.created_at > ? ORDER BY i.created_at", (user_id, now_ms() - INVITE_TTL_MS)).fetchall()
        return {
            "rooms": [load(con, i) for i in ids],
            "invites": [{"room_id": i["room_id"], "from": i["from"]} for i in invites
                        if _may_invite(con, i["from_id"], user_id, i["room_id"])],
        }


def for_member(con: sqlite3.Connection, room_id: str, user_id: str) -> Room:
    """Снимок участнику (и в закрытой комнате); не участник — 404, чтобы не выдавать, что комната есть."""
    room, me = load(con, room_id), F.user_row(con, user_id)
    if room is None or me is None or not _is_member(room, me["username"]):
        raise RoomError(404, "not_found", "Такой комнаты нет")
    return room


# ---- создание и приглашения ----

def _may_invite(con: sqlite3.Connection, inviter: str, peer: str, room_id: str | None = None) -> bool:
    """Можно ли `inviter` звать `peer`: друзья, нет блока между ними и с любым участником комнаты (хост — минимум: звать
    в комнату к тому, кто тебя заблокировал, нельзя, даже если зовёт третий), `peer` не закрыл `privacy.room_invites`."""
    if not F.are_friends(con, inviter, peer) or F.either_blocked(con, inviter, peer):
        return False
    if room_id is not None:
        members = [r[0] for r in con.execute("SELECT user_id FROM room_members WHERE room_id = ?", (room_id,))]
        host = _host_id(con, room_id)
        if any(F.either_blocked(con, m, peer) for m in {*members, *([host] if host else [])}):
            return False
    return F.visible(con, peer, inviter, F.setting(con, peer, "privacy.room_invites", F.FRIENDS))


def invitable(con: sqlite3.Connection, me: str, username: str, room_id: str | None = None) -> str:
    """→ id того, кого можно позвать (`room_id` — уже существующая комната, иначе зовём в новую). Позвать можно только
    друга без блокировок в любую сторону, в том числе с участниками комнаты, который не закрыл приглашения
    (`privacy.room_invites`). Причину не раскрываем: не друг, блок и закрытые приглашения — один `not_allowed`."""
    try:
        peer = F.user_by_name(con, username)["id"]
    except F.FriendError:
        raise RoomError(404, "not_found", "Такого пользователя нет") from None
    if peer == me:
        raise RoomError(400, "self", "Себя звать не нужно")
    if not _may_invite(con, me, peer, room_id):
        raise RoomError(403, "not_allowed", "Позвать можно только друга, который не закрыл приглашения")
    return peer


def create(con: sqlite3.Connection, host_id: str, invite: list[str], now: int | None = None) -> tuple[Room, list[str]]:
    """Новая комната (хост = я, на паузе). Все приглашённые проверяются до создания: один отказ — комнаты нет.
    → (снимок, id приглашённых)."""
    now = now or now_ms()
    most = room_limit(True) - 1       # потолок самой большой комнаты без хоста; сколько войдёт на деле, решает `full` при входе
    if len(invite) > most:
        raise RoomError(400, "too_many", f"Позвать сразу можно не больше {most}")
    rid = "r_" + secrets.token_urlsafe(9)
    with tx(con):
        peers = list(dict.fromkeys(invitable(con, host_id, name) for name in invite))
        if con.execute("SELECT 1 FROM rooms WHERE host_id = ? AND closed_at IS NULL", (host_id,)).fetchone():
            raise RoomError(409, "already_open", "У тебя уже есть открытая комната")
        con.execute("INSERT INTO rooms (id, host_id, leader_id, anchor_ts, created_at) VALUES (?,?,?,?,?)",
                    (rid, host_id, host_id, now, now))
        con.execute("INSERT INTO room_members (room_id, user_id, joined_at) VALUES (?,?,?)", (rid, host_id, now))
        con.executemany("INSERT INTO room_invites (room_id, user_id, from_id, created_at) VALUES (?,?,?,?)",
                        [(rid, p, host_id, now) for p in peers])
    maybe_prune(con)
    return load(con, rid), peers


def invite_to(con: sqlite3.Connection, room_id: str, me: str, username: str, now: int | None = None) -> str | None:
    """Позвать друга в комнату (может любой участник). → id приглашённого; уже в комнате — None (молча)."""
    with tx(con):
        now = now or now_ms()
        room = for_member(con, room_id, me)
        if room["closed"]:
            raise RoomError(409, "closed", "Комната закрыта")
        peer = invitable(con, me, username, room_id)
        if con.execute("SELECT 1 FROM room_members WHERE room_id = ? AND user_id = ?", (room_id, peer)).fetchone():
            return None
        if len(room["members"]) >= members_limit(con, room_id):
            raise RoomError(409, "full", "В комнате нет мест")
        con.execute("INSERT OR REPLACE INTO room_invites (room_id, user_id, from_id, created_at) VALUES (?,?,?,?)",
                    (room_id, peer, me, now))
        return peer


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть закрытые комнаты старше недели (участники, очередь и приглашения — каскадом)."""
    now = now or now_ms()
    cutoff = now - CLOSED_KEEP_MS
    with tx(con):
        from . import room_queue_batches
        room_queue_batches.prune(con, now)
        con.execute("DELETE FROM room_seeds WHERE room_id IS NULL AND created_at <= ?", (now - SEED_TTL_MS,))
        con.execute("DELETE FROM room_invites WHERE created_at <= ?", (now - INVITE_TTL_MS,))
        return con.execute("DELETE FROM rooms WHERE closed_at IS NOT NULL AND closed_at < ?", (cutoff,)).rowcount


def maybe_prune(con: sqlite3.Connection) -> None:
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con)


# ---- живые события ----

def channel(room_id: str) -> str:
    return f"room:{room_id}"


def _state(room: Room) -> dict:
    return {"type": "room.state", "room": room}


def _error(room_id: str, code: str) -> dict:
    return {"type": "room.error", "room": room_id, "code": code}


def _timers(hub: Hub) -> dict[str, asyncio.Task]:
    return hub.room_timers


def throttled(hub: Hub, room_id: str, user_id: str) -> bool:
    """Человек шлёт операции в комнату чаще `OPS_PER_WINDOW` за `OPS_WINDOW_S` — это учтённое сообщение лишнее.
    Принятое сообщение записывается; отклонённое — нет (поток не продлевает себе блокировку)."""
    now = time.monotonic()
    if len(hub.room_hits) >= HITS_PRUNE_AT:
        for k in [k for k, q in hub.room_hits.items() if not q or now - q[-1] > OPS_WINDOW_S]:
            del hub.room_hits[k]
    hits = hub.room_hits.setdefault((room_id, user_id), deque())
    while hits and now - hits[0] > OPS_WINDOW_S:
        hits.popleft()
    if len(hits) >= OPS_PER_WINDOW:
        return True
    hits.append(now)
    return False


def watch_open(con: sqlite3.Connection, hub: Hub) -> None:
    """На старте процесса: у каждой открытой комнаты начинается отсчёт `HOST_GRACE_S` — хост успеет переподключиться, иначе
    после перезапуска сервера комната висела бы открытой вечно (таймеры живут в памяти и пропали вместе с процессом)."""
    for r in con.execute("SELECT id FROM rooms WHERE closed_at IS NULL").fetchall():
        watch(con, hub, r["id"])


def host_present(hub: Hub, room_id: str, host_id: str) -> bool:
    """У хоста есть живое соединение, подписанное на комнату."""
    return any(c.user_id == host_id for c in hub.channels.get(channel(room_id), ()))


def unwatch(hub: Hub, room_id: str) -> None:
    task = _timers(hub).pop(room_id, None)
    if task is not None and task is not asyncio.current_task():
        task.cancel()


def watch(con: sqlite3.Connection, hub: Hub, room_id: str) -> None:
    """Если хоста нет в комнате — запустить отсчёт `HOST_GRACE_S`; идёт уже — не трогать. Без соединения хоста
    комната не живёт: он вернулся (`room.join`) — отсчёт снимается, нет — комната закрывается."""
    host = _host_id(con, room_id)
    timers = _timers(hub)
    running = timers.get(room_id)
    if host is None or host_present(hub, room_id, host) or (running is not None and not running.done()):
        return
    timers[room_id] = asyncio.ensure_future(_grace(con, hub, room_id))


async def _grace(con: sqlite3.Connection, hub: Hub, room_id: str) -> None:
    try:
        await asyncio.sleep(HOST_GRACE_S)
        host, room = _host_id(con, room_id), load(con, room_id)
        if room is None or room["closed"] or host is None or host_present(hub, room_id, host):
            return
        log.info("комната %s: хоста нет дольше %s с — закрываем", room_id, HOST_GRACE_S)
        new, err = apply(con, room_id, host, {"type": "close"})
        if new is not None:
            await publish(hub, new)
    except asyncio.CancelledError:
        raise
    except Exception:  # noqa: BLE001 — сбой таймера не должен ронять цикл событий
        log.exception("комната %s: таймер хоста упал", room_id)
    finally:
        timers = _timers(hub)
        if timers.get(room_id) is asyncio.current_task():
            del timers[room_id]


async def publish(hub: Hub, room: Room, left: str | None = None, *, reply: Conn | None = None) -> None:
    """Снимок всем текущим соединениям и отправителю, даже если он ещё не подписался."""
    ch = channel(room["id"])
    targets = set(hub.channels.get(ch, ()))
    # Снимаем прежние подписки до первого await. Пока идёт доставка, гость может снова войти.
    if room["closed"]:
        unwatch(hub, room["id"])
        for key in [k for k in hub.room_hits if k[0] == room["id"]]:
            del hub.room_hits[key]
    for c in targets:
        if room["closed"] or c.user_id == left:
            hub.leave(c, ch)
    if reply is not None:
        targets.add(reply)
    event = _state(room)
    await asyncio.gather(*(c.send(event) for c in targets))


async def leave_all(con: sqlite3.Connection, hub: Hub, user_id: str) -> None:
    """Человек уходит из Sonar насовсем (удаление аккаунта): выходит из каждой своей открытой комнаты обычным `leave` —
    оставшимся уходит `room.state`, ушёл хост — комната закрывается, ушёл лидер — пульт возвращается хосту.
    Сбой рассылки не должен срывать удаление аккаунта: пишем в лог и идём дальше."""
    ids = [r["room_id"] for r in con.execute(
        "SELECT m.room_id FROM room_members m JOIN rooms r ON r.id = m.room_id WHERE m.user_id = ? AND r.closed_at IS NULL",
        (user_id,)).fetchall()]
    for room_id in ids:
        try:
            room, err = apply(con, room_id, user_id, {"type": "leave"})
            if room is not None:
                await publish(hub, room, left=user_id)
            else:
                log.warning("комната %s: выход при удалении аккаунта не принят (%s)", room_id, err)
        except Exception:  # noqa: BLE001
            log.exception("комната %s: выход при удалении аккаунта упал", room_id)


async def _on_join(conn: Conn, con: sqlite3.Connection, hub: Hub, room_id: str, transport: int,
                   pause_check: object = None) -> None:
    group = channel(room_id)
    room, err, changed = join(con, room_id, conn.user_id, speed_supported=transport >= 2,
                              blend_supported=transport >= 3, new_socket=conn not in hub.channels.get(group, ()))
    if room is None:
        await conn.send(_error(room_id, err or "not_member"))
        return
    if room["closed"]:
        await conn.send(_state(room))
        return
    conn.room_transport[channel(room_id)] = transport
    hub.join(conn, channel(room_id))
    if _host_id(con, room_id) == conn.user_id:
        unwatch(hub, room_id)
    else:
        watch(con, hub, room_id)
    if changed:
        await hub.to_channel(channel(room_id), _state(room))
    else:
        # Только прямой ответ на сверку, без записи в комнату и рассылки другим участникам.
        state = _state(room)
        if transport >= 2 and isinstance(pause_check, str) and re.fullmatch(r"[A-Za-z0-9-]{1,64}", pause_check):
            state["pause_check"] = pause_check
        await conn.send(state)


async def _on_op(conn: Conn, con: sqlite3.Connection, hub: Hub, room_id: str, op: dict,
                 client_rev: int | None = None) -> None:
    compatible = True
    if op["type"] == "speed.set":
        peers = hub.channels.get(channel(room_id), ())
        compatible = conn in peers and all(peer.room_transport.get(channel(room_id), 1) >= 2 for peer in peers)
    blend_peers = None
    if op["type"] in room_blend.OPS:
        group = channel(room_id)
        peers = hub.channels.get(group, ())
        if conn not in peers or conn.room_transport.get(group, 1) < 3:
            await conn.send(_error(room_id, "incompatible"))
            return
        # В v1 одно подтверждение на участника. Две активные сессии не могут ответить друг за друга.
        users = {peer.user_id for peer in peers}
        if len(users) == len(peers) and all(peer.room_transport.get(group, 1) >= 3 for peer in peers):
            blend_peers = users
        elif op["type"] == "blend.ready" and op["ready"] and sum(p.user_id == conn.user_id for p in peers) > 1:
            await conn.send(_error(room_id, "incompatible"))
            return
    room, err = apply(con, room_id, conn.user_id, op, client_rev=client_rev,
                      speed_supported=compatible, blend_peers=blend_peers)
    # После пропуска смены ведущего или отзыва прав вернём старому пульту новый состав.
    role_ops = ("queue.add", "queue.remove", "queue.move", "seek", "next", "prev", "jump", "speed.set", "leader.set")
    check_rights = err == "forbidden" and op["type"] in role_ops and type(client_rev) is int and client_rev > 0
    if err in ("stale", "incompatible") or check_rights:
        await conn.send(_error(room_id, err))
        snapshot = load(con, room_id)
        me = F.user_row(con, conn.user_id)
        if snapshot and me and _is_member(snapshot, me["username"]):
            if not check_rights or client_rev < snapshot["rev"]:
                await conn.send(_state(snapshot))
        return
    if room is None:
        if err != "noop":    # «ничего не поменялось» — молча
            await conn.send(_error(room_id, err or "forbidden"))
        return
    await publish(hub, room, left=conn.user_id if op["type"] == "leave" else None, reply=conn)


async def _on_suggest(conn: Conn, con: sqlite3.Connection, hub: Hub, room_id: str, ref: str) -> None:
    room, me = load(con, room_id), F.user_row(con, conn.user_id)
    if room is None or me is None or not _is_member(room, me["username"]):
        await conn.send(_error(room_id, "not_member"))
        return
    if room["closed"]:
        await conn.send(_error(room_id, "closed"))
        return
    to = {m["username"] for m in room["members"] if can_edit_queue(room, m["username"])} - {me["username"]}
    await hub.to_users(_ids(con, to).values(), {"type": "room.suggested", "room": room_id, "by": me["username"], "ref": ref})


async def handle(conn: Conn, msg: dict) -> None:
    """`room.join | room.leave | room.op | room.suggest` с `room` = id комнаты (хаб `live.py`)."""
    room_id = msg.get("room")
    if not isinstance(room_id, str) or not room_id or len(room_id) > 100:
        return
    st = conn.ws.app.state
    con, hub, kind = st.con, st.hub, msg["type"]
    if kind == "room.join":
        version = msg.get("transport_version")
        await _on_join(conn, con, hub, room_id, version if type(version) is int and version >= 2 else 1,
                       msg.get("pause_check"))
    elif kind == "room.leave":
        await _on_op(conn, con, hub, room_id, {"type": "leave"})
    elif kind == "room.suggest" or kind == "room.op":
        op = {"type": "suggest", "ref": _ref(msg.get("ref"))} if kind == "room.suggest" else parse_op(msg.get("op"))
        if op is None or (op["type"] == "suggest" and op["ref"] is None):
            if isinstance(msg.get("op"), dict) and msg["op"].get("type") == "speed.set":
                await conn.send(_error(room_id, "bad_speed"))
            if isinstance(msg.get("op"), dict) and msg["op"].get("type") in room_blend.OPS:
                await conn.send(_error(room_id, "bad_plan"))
            return
        if throttled(hub, room_id, conn.user_id):
            return      # слишком часто — молча
        if op["type"] == "suggest":
            await _on_suggest(conn, con, hub, room_id, op["ref"])
        else:
            await _on_op(conn, con, hub, room_id, op, client_rev=msg.get("client_rev"))


async def on_leave(conn: Conn) -> None:
    """Соединение оборвалось — это не выход из комнаты (клиент переподключится и пришлёт `room.join`), но если у хоста
    больше нет ни одного соединения в комнате, начинается отсчёт `HOST_GRACE_S`."""
    st = conn.ws.app.state
    for r in st.con.execute("SELECT id FROM rooms WHERE host_id = ? AND closed_at IS NULL", (conn.user_id,)).fetchall():
        watch(st.con, st.hub, r["id"])
