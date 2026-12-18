"""Порядок снимков одного авторизованного потока, без сравнения часов устройств."""
from __future__ import annotations

import sqlite3

from .db import tx
from .sessions import Session

GENERATION_HEADER = "X-Sonar-Player-Generation"
SEQUENCE_HEADER = "X-Sonar-Player-Seq"
MAX_COUNTER = (1 << 63) - 1


class StreamConflict(Exception):
    """Владелец потока сменился; пересоздавать за спиной нового потока нельзя."""


def _read(con: sqlite3.Connection, s: Session) -> sqlite3.Row:
    row = con.execute(
        "SELECT COALESCE(p.generation, 0) AS generation, p.nonce FROM sessions s"
        " LEFT JOIN player_streams p ON p.session_id = s.id"
        " WHERE s.id = ? AND s.user_id = ? AND s.device_id = ?",
        (s.id, s.user_id, s.device_id),
    ).fetchone()
    if row is None:
        raise StreamConflict()
    return row


def generation(con: sqlite3.Connection, s: Session) -> int:
    return _read(con, s)["generation"]


def open_stream(con: sqlite3.Connection, s: Session, expected: int, nonce: str) -> int:
    with tx(con):
        row = _read(con, s)
        current = row["generation"]
        if current == expected + 1 and row["nonce"] == nonce:
            return current  # ответ потерялся; seq уже принятых снимков не обнуляется
        if expected != current or current >= MAX_COUNTER:
            raise StreamConflict()
        con.execute(
            "INSERT INTO player_streams(session_id, generation, nonce) VALUES (?, ?, ?)"
            " ON CONFLICT(session_id) DO UPDATE SET generation = excluded.generation, nonce = excluded.nonce, seq = 0",
            (s.id, current + 1, nonce),
        )
        return current + 1


def advance(con: sqlite3.Connection, s: Session, generation: int, seq: int) -> bool:
    """Только внутри той же транзакции, что пишет PlayerState, чтобы откат не поглощал seq."""
    assert con.in_transaction
    updated = con.execute(
        "UPDATE player_streams SET seq = ? WHERE session_id = ? AND generation = ? AND seq < ?"
        " AND EXISTS (SELECT 1 FROM sessions WHERE id = ? AND user_id = ? AND device_id = ?)",
        (seq, s.id, generation, seq, s.id, s.user_id, s.device_id),
    ).rowcount
    if not updated and _read(con, s)["generation"] != generation:
        raise StreamConflict()
    return bool(updated)
