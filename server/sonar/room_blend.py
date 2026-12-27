"""R6. Согласованный переход двух дек. В протоколе только вхождения, время и коэффициенты."""
from __future__ import annotations

import json
import math
import re
import sqlite3

from . import feature_flags, subs

OPS = ("blend.offer", "blend.ready", "blend.start", "blend.cancel", "blend.finish")
# С запасом на доставку подтверждения. Сами потоки к этому моменту уже открыты у участников.
LEAD_MS = 1500
FIELDS = ("a", "b", "a_end_ms", "b_in_ms", "b_end_ms", "duration_ms", "version")


def parse(raw: dict, maximum: int) -> dict | None:
    kind = raw.get("type")
    if kind not in OPS:
        return None
    if kind == "blend.offer":
        if set(raw) != {"type", *FIELDS}:
            return None
        for key in ("a", "b"):
            if not isinstance(raw[key], str) or not re.fullmatch(r"[rql][0-9]{1,20}", raw[key]):
                return None
        if any(type(raw[k]) is not int or not 0 <= raw[k] <= maximum for k in FIELDS[2:]):
            return None
        length = raw["duration_ms"]
        if (raw["version"] != 1 or raw["a"] == raw["b"] or not 500 <= length <= 30_000
                or raw["a_end_ms"] < length or raw["b_in_ms"] + length >= raw["b_end_ms"]):
            return None
    else:
        fields = {"type", "id"}
        if kind == "blend.ready":
            fields.add("ready")
            if not isinstance(raw.get("ready"), bool):
                return None
        if set(raw) != fields or not isinstance(raw["id"], str) or not re.fullmatch(r"b[1-9][0-9]{0,18}", raw["id"]):
            return None
    return dict(raw)


def authorized(con: sqlite3.Connection, host_id: str, now: int) -> bool:
    # Общий режим не должен включать отключённый на одной из платформ эффект.
    return host_id in subs.deep_ids(con, [host_id], now) and not any(
        feature_flags.is_disabled(con, "blend", platform, now=now)
        for platform in feature_flags.REGISTRY["blend"].platforms
    )


def pair(room: dict) -> tuple:
    return tuple(q.get("entry_id") for q in room["queue"][room["pos"]:room["pos"] + 2])


def change(room: dict, by: str, op: dict, now: int, position: int) -> tuple[dict | None, str | None]:
    """Вернуть только изменение снимка. Роль, право и ревизия проверены в транзакции комнаты."""
    current = room.get("blend")
    kind = op["type"]
    if kind == "blend.offer":
        if current and current["stage"] == "armed":
            return None, "busy"
        if room["speed"] != 1 or pair(room) != (op["a"], op["b"]):
            return None, "incompatible"
        cue = op["a_end_ms"] - op["duration_ms"]
        if cue - position < LEAD_MS:
            return None, "late"
        # Версия 1 — исходный темп, равная мощность. Все устройства интерполируют одни узлы.
        plan = {k: op[k] for k in FIELDS}
        plan.update(id=f'b{room["rev"] + 1}', stage="preparing", ready=[], a_out_ms=cue,
                    gains=[[round(math.cos(i * math.pi / 64), 7), round(math.sin(i * math.pi / 64), 7)]
                           for i in range(33)], rates=[1, 1], start_ms=None)
        return {"blend": plan}, None
    if not current or current["id"] != op["id"]:
        return None, "stale"
    if kind == "blend.cancel":
        return {"blend": None}, None
    if kind == "blend.finish":
        if current["stage"] != "armed" or not room["playing"] or position < current["a_end_ms"]:
            return None, "early"
        # Запоздавшее подтверждение не перематывает B к началу. rev исключает второй переход.
        offset = current["b_in_ms"] + position - current["a_out_ms"]
        return {"blend": None, "pos": room["pos"] + 1,
                "anchor": {"server_ts_ms": now, "position_ms": min(offset, current["b_end_ms"])}}, None
    if current["stage"] != "preparing":
        return None, "stale"
    if kind == "blend.ready":
        if not op["ready"]:
            return {"blend": {**current, "stage": "unavailable", "ready": []}}, None
        if by in current["ready"]:
            return None, "noop"
        return {"blend": {**current, "ready": sorted([*current["ready"], by])}}, None
    if set(current["ready"]) != {m["username"] for m in room["members"]}:
        return None, "not_ready"
    if not room["playing"] or current["a_out_ms"] - position < LEAD_MS:
        return None, "late"
    return {"blend": {**current, "stage": "armed"}}, None


def reconcile(new: dict, patch: dict) -> None:
    """Время B следует за A. Личная пауза гостя не меняет серверный якорь."""
    plan = new.get("blend")
    if not plan:
        new.pop("blend", None)
        return
    if new["closed"] or new["speed"] != 1 or pair(new) != (plan["a"], plan["b"]) or "pos" in patch:
        new.pop("blend", None)
        return
    users = {m["username"] for m in new["members"]}
    if plan["stage"] == "armed":
        anchor = new["anchor"]
        start = anchor["server_ts_ms"] + plan["a_out_ms"] - anchor["position_ms"] if new["playing"] else None
        plan = {**plan, "start_ms": start}
    if any(name not in users for name in plan["ready"]):
        plan = {**plan, "ready": [name for name in plan["ready"] if name in users]}
    new["blend"] = plan


def decode(plan: str | None) -> dict:
    return {"blend": json.loads(plan)} if plan else {}


def save(con: sqlite3.Connection, old: dict, new: dict) -> None:
    if old.get("blend") == new.get("blend"):
        return
    if "blend" not in new:
        con.execute("DELETE FROM room_blends WHERE room_id=?", (new["id"],))
    else:
        con.execute("INSERT OR REPLACE INTO room_blends(room_id,plan) VALUES(?,?)",
                    (new["id"], json.dumps(new["blend"], separators=(",", ":"), allow_nan=False)))
