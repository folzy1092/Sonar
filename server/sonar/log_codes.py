"""Коды журнала `SN-XXXXX` (docs/WEB_ACCOUNT.md Э6): человек присылает журнал из приложения, получает короткий код и
называет его в поддержке — владелец по коду находит сообщение с файлом в лог-группе.

Сам журнал сервер не хранит: в базе только код, кто и с какого устройства прислал, и ссылка на сообщение в Telegram.
Хранение — `RETENTION_MS` (30 дней), чистка — раз в час при выдаче кода (как у `dm.maybe_prune`).
"""
from __future__ import annotations

import re
import secrets
import sqlite3
import time

from .db import now_ms, tx

PREFIX = "SN-"
LENGTH = 5
# без похожих знаков: 0 / O, 1 / I / L — код диктуют голосом и переписывают со скриншота
ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
RETENTION_MS = 30 * 86_400_000
PRUNE_EVERY_S = 3600
ATTEMPTS = 20                    # повторов при коллизии; при 31^5 кодах и 30 днях хранения до них не доходит
_last_prune = 0.0
_BODY = re.compile(rf"[{ALPHABET}]{{{LENGTH}}}")


def _generate() -> str:
    return PREFIX + "".join(secrets.choice(ALPHABET) for _ in range(LENGTH))


def issue(con: sqlite3.Connection, user_id: str | None, device_id: str | None, platform: str | None,
          version: str | None, now: int | None = None) -> str:
    """Новый уникальный код. Строку без ссылки на сообщение пишем сразу: подпись с кодом уходит в Telegram раньше,
    чем известен номер сообщения (его допишет `attach_message`)."""
    now = now if now is not None else now_ms()
    _maybe_prune(con, now)
    for _ in range(ATTEMPTS):
        code = _generate()
        try:
            with tx(con):
                con.execute("INSERT INTO log_codes (code, user_id, device_id, platform, version, created_at)"
                            " VALUES (?, ?, ?, ?, ?, ?)", (code, user_id, device_id, platform, version, now))
        except sqlite3.IntegrityError:
            if user_id is not None and con.execute("SELECT 1 FROM users WHERE id = ?", (user_id,)).fetchone() is None:
                raise                       # коллизия кода тут ни при чём — нет такого пользователя
            continue
        return code
    raise RuntimeError("не удалось выбрать свободный код журнала")


def attach_message(con: sqlite3.Connection, code: str, chat_id: int, message_id: int) -> None:
    with tx(con):
        con.execute("UPDATE log_codes SET chat_id = ?, message_id = ? WHERE code = ?", (chat_id, message_id, code))


def discard(con: sqlite3.Connection, code: str) -> None:
    """Отправка в Telegram не удалась — код никому не отдан, строка не нужна."""
    with tx(con):
        con.execute("DELETE FROM log_codes WHERE code = ?", (code,))


def normalize(raw) -> str | None:
    """«sn-7k4qx», « SN 7K4QX », «7k4qx» → «SN-7K4QX»; на код не похоже — None."""
    if not isinstance(raw, str):
        return None
    s = re.sub(r"[\s-]+", "", raw).upper()
    if len(s) == LENGTH + 2 and s.startswith("SN"):
        s = s[2:]
    return PREFIX + s if _BODY.fullmatch(s) else None


def lookup(con: sqlite3.Connection, raw, now: int | None = None) -> sqlite3.Row | None:
    """Код старше `RETENTION_MS` — как будто его нет: чистка ленивая и могла ещё не дойти."""
    code = normalize(raw)
    if code is None:
        return None
    since = (now or now_ms()) - RETENTION_MS
    return con.execute("SELECT * FROM log_codes WHERE code = ? AND created_at >= ?", (code, since)).fetchone()


def link(row) -> str | None:
    """Ссылка на сообщение с журналом в лог-группе. Для темы форума формат тот же. Сообщение в личке владельца
    (положительный chat_id) или ещё не записанное — ссылки нет."""
    if row is None or row["chat_id"] is None or row["message_id"] is None:
        return None
    chat = str(row["chat_id"])
    if not chat.startswith("-100") or len(chat) <= 4:
        return None
    return f"https://t.me/c/{chat[4:]}/{row['message_id']}"


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть коды старше 30 дней."""
    cutoff = (now if now is not None else now_ms()) - RETENTION_MS
    with tx(con):
        return con.execute("DELETE FROM log_codes WHERE created_at < ?", (cutoff,)).rowcount


def _maybe_prune(con: sqlite3.Connection, now: int) -> None:
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con, now)
