"""Одноразовые коды входа на сайт с бота (docs/WEB_ACCOUNT.md Э8): «Профиль» в боте открывает `/account?t=<код>`.

Код живёт `TTL_S` (5 минут), привязан к Telegram-аккаунту, у которого бот его выдал, и срабатывает один раз.
В базе — только sha256 кода: утечка базы входа не даёт. Код в логи не пишем.
"""
from __future__ import annotations

import hashlib
import secrets
import sqlite3
from typing import NamedTuple

from .db import now_ms, tx

TTL_S = 300
CODE_BYTES = 24          # token_urlsafe(24) — 32 знака, ~192 бита


class Grant(NamedTuple):
    user_id: str
    tg_id: int


def _hash(code: str) -> str:
    return hashlib.sha256(code.encode("utf-8")).hexdigest()


def issue(con: sqlite3.Connection, user_id: str, tg_id: int, now: int | None = None) -> str:
    """Новый код для пользователя; заодно чистим просроченные."""
    now = now if now is not None else now_ms()
    code = secrets.token_urlsafe(CODE_BYTES)
    with tx(con):
        con.execute("DELETE FROM web_login_codes WHERE expires_at <= ?", (now,))
        con.execute("INSERT INTO web_login_codes (code_hash, user_id, tg_id, created_at, expires_at) VALUES (?,?,?,?,?)",
                    (_hash(code), user_id, tg_id, now, now + TTL_S * 1000))
    return code


def consume(con: sqlite3.Connection, code: str, now: int | None = None) -> Grant | None:
    """Одна попытка: строка удаляется при любом исходе (и просроченная тоже). Верный и живой код → кому он выдан."""
    now = now if now is not None else now_ms()
    with tx(con):
        row = con.execute("SELECT user_id, tg_id, expires_at FROM web_login_codes WHERE code_hash = ?",
                          (_hash(code),)).fetchone()
        if row is None:
            return None
        con.execute("DELETE FROM web_login_codes WHERE code_hash = ?", (_hash(code),))
    return Grant(row["user_id"], row["tg_id"]) if row["expires_at"] > now else None
