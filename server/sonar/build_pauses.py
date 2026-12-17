"""Паузы распространения сборок (таблица `build_pauses`, docs/RELIABILITY_7.md п. 4).

Строка на каждую паузу; действующая — `resumed_at IS NULL`, уникальный индекс не даёт поставить вторую на ту же сборку,
поэтому повтор и гонка двух процессов безопасны. Возобновление не стирает строку: по ней видно, что сборку уже
возобновляли вручную (сторож после этого сам больше не ставит паузу)."""
from __future__ import annotations

import json
import sqlite3

from .db import tx


def pause(con: sqlite3.Connection, build_id: int, *, by: str, reason: dict, now: int) -> bool:
    """Ставит паузу. True — пауза новая; False — у сборки уже есть действующая (повтор или гонка)."""
    with tx(con):
        cursor = con.execute(
            "INSERT OR IGNORE INTO build_pauses (build_id, paused_at, paused_by, reason_json) VALUES (?, ?, ?, ?)",
            (build_id, now, by, json.dumps(reason, ensure_ascii=False, sort_keys=True, separators=(",", ":"))))
        return cursor.rowcount == 1


def resume(con: sqlite3.Connection, build_id: int, *, by: str, now: int) -> bool:
    """Снимает действующую паузу. False — паузы не было."""
    with tx(con):
        cursor = con.execute("UPDATE build_pauses SET resumed_at = ?, resumed_by = ? WHERE build_id = ? AND resumed_at IS NULL",
                             (now, by, build_id))
        return cursor.rowcount == 1


def active(con: sqlite3.Connection, build_id: int) -> dict | None:
    """Действующая пауза: `{"paused_at", "paused_by", "reason"}` или None."""
    row = con.execute("SELECT paused_at, paused_by, reason_json FROM build_pauses WHERE build_id = ? AND resumed_at IS NULL",
                      (build_id,)).fetchone()
    if row is None:
        return None
    return {"paused_at": row["paused_at"], "paused_by": row["paused_by"], "reason": json.loads(row["reason_json"])}


def was_resumed(con: sqlite3.Connection, build_id: int) -> bool:
    """Паузу этой сборки хоть раз снимали вручную."""
    return con.execute("SELECT 1 FROM build_pauses WHERE build_id = ? AND resumed_at IS NOT NULL LIMIT 1",
                       (build_id,)).fetchone() is not None
