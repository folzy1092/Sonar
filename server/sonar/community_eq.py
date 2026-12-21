"""Каталог снимков эквалайзера (docs/COMMUNITY_EQ.md). Личные настройки сюда не пишутся."""
from __future__ import annotations

import json
import re
import sqlite3
import unicodedata
from uuid import uuid4

from .db import now_ms, tx

BANDS = 12
MAX_DB = 12
MAX_NAME = 24
USER_CAP = 50
PAGE_SIZE = 24
MAX_PAGE_SIZE = 50
_VERSION = 1
_CURSOR = re.compile(r"([0-9]{1,19})\.([0-9a-f]{32})")
_BIDI = frozenset("\u061c\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069")


class InvalidPreset(ValueError):
    pass


class PresetLimit(ValueError):
    pass


def _clean(data: dict) -> tuple[str, list[float]]:
    if set(data) != {"name", "gains"} or not isinstance(data["name"], str):
        raise InvalidPreset("Нужны только поля name и gains")
    name = unicodedata.normalize("NFC", data["name"].strip())
    if not 1 <= len(name) <= MAX_NAME or any(
            unicodedata.category(c) in {"Cc", "Cs", "Zl", "Zp"} or c in _BIDI for c in name):
        raise InvalidPreset(f"Название: от 1 до {MAX_NAME} знаков без переносов строк и управляющих символов")
    gains = data["gains"]
    # Проверка диапазона заодно отсекает бесконечность и NaN без преобразования гигантских int в float.
    if not isinstance(gains, list) or len(gains) != BANDS or any(
            type(g) not in (int, float) or not -MAX_DB <= g <= MAX_DB for g in gains):
        raise InvalidPreset(f"Кривая: ровно {BANDS} чисел от −{MAX_DB} до +{MAX_DB} дБ")
    return name, gains


def parse_cursor(cursor: str) -> tuple[int, str]:
    match = _CURSOR.fullmatch(cursor)
    if not match or int(match[1]) > 2**63 - 1:
        raise ValueError("bad cursor")
    return int(match[1]), match[2]


def _item(row: sqlite3.Row, viewer: str) -> dict:
    return {"id": row["id"], "name": row["name"], "gains": json.loads(row["gains_json"]),
            "version": row["version"], "author_display_name": row["display_name"],
            "is_mine": row["author_id"] == viewer, "created_at": row["created_at"]}


_VISIBLE = """
SELECT p.id, p.name, p.gains_json, p.version, p.created_at, p.author_id, u.display_name
FROM community_eq_presets p JOIN users u ON u.id = p.author_id
WHERE u.banned = 0
AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE b.user_id = p.author_id AND b.blocked_id = :viewer)
AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE b.user_id = :viewer AND b.blocked_id = p.author_id)
"""


def page(con: sqlite3.Connection, viewer: str, limit: int, before: tuple[int, str] | None) -> dict:
    sql = _VISIBLE
    params = {"viewer": viewer, "limit": limit + 1}
    if before is not None:
        sql += " AND (p.created_at, p.id) < (:at, :id)"
        params.update(at=before[0], id=before[1])
    rows = con.execute(sql + " ORDER BY p.created_at DESC, p.id DESC LIMIT :limit", params).fetchall()
    items = [_item(row, viewer) for row in rows[:limit]]
    next_before = f"{items[-1]['created_at']}.{items[-1]['id']}" if len(rows) > limit else None
    return {"items": items, "next_before": next_before}


def get(con: sqlite3.Connection, viewer: str, preset_id: str) -> dict | None:
    row = con.execute(_VISIBLE + " AND p.id = :id", {"viewer": viewer, "id": preset_id}).fetchone()
    return _item(row, viewer) if row is not None else None


def publish(con: sqlite3.Connection, author: str, data: dict) -> dict | None:
    name, gains = _clean(data)
    with tx(con):
        account = con.execute("SELECT display_name FROM users WHERE id = ? AND banned = 0", (author,)).fetchone()
        if account is None:
            return None
        if con.execute("SELECT COUNT(*) FROM community_eq_presets WHERE author_id = ?", (author,)).fetchone()[0] >= USER_CAP:
            raise PresetLimit
        pid, at = uuid4().hex, now_ms()
        con.execute("INSERT INTO community_eq_presets (id, author_id, name, gains_json, version, created_at) "
                    "VALUES (?, ?, ?, ?, ?, ?)", (pid, author, name, json.dumps(gains, allow_nan=False), _VERSION, at))
    return {"id": pid, "name": name, "gains": gains, "version": _VERSION, "created_at": at,
            "author_display_name": account["display_name"], "is_mine": True}


def unpublish(con: sqlite3.Connection, author: str, preset_id: str) -> bool:
    return bool(con.execute("DELETE FROM community_eq_presets WHERE id = ? AND author_id = ?",
                            (preset_id, author)).rowcount)
