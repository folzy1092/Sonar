"""Доставка уже сохраненного локального архива в существующую тему Data.
Не заменяет локальное хранилище и не меняет отметку о восстановлении.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import os
import sqlite3
import stat
import time
from collections.abc import Awaitable, Callable
from datetime import datetime, timedelta, timezone
from pathlib import Path

from .backup_archive import verify_restore
from .backup_store import LocalBackupStore, _archive_time
from .config import Settings
from .db import kv_get, kv_set, tx

log = logging.getLogger("sonar.backup")
LAST_SENT = "backup:telegram:last_slot"
RETRY_AT = "backup:telegram:retry_at"
WARNED = "backup:telegram:warned_slot"
RETRY_S = 600
# Public Telegram Bot API accepts documents up to 50 MB. Leave a margin.
MAX_BYTES = 49_000_000
MSK = timezone(timedelta(hours=3))


class DeliveryError(RuntimeError):
    """Fixed safe message, never raw Telegram or file content."""


def _number(con: sqlite3.Connection, key: str) -> float:
    try:
        return float(kv_get(con, key) or 0)
    except ValueError:
        return 0


def _prepare(settings: Settings, slot: float, now: float) -> tuple[Path, str]:
    directory = LocalBackupStore(settings.backup_directory).directory
    candidates = []
    for path in directory.iterdir():
        instant = _archive_time(path.name)
        if (instant is None or not slot <= instant.timestamp() <= now
                or path.name.endswith(".age") != settings.backup_encryption):
            continue
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            continue
        candidates.append((instant, path))
    if not candidates:
        raise DeliveryError("Сегодняшний локальный архив не найден в защищенном каталоге.")
    instant, path = max(candidates)
    size = path.stat().st_size
    if not 0 < size <= MAX_BYTES:
        raise DeliveryError("Архив превышает безопасный предел Telegram (49 МБ); полная копия осталась на сервере.")
    if settings.backup_encryption:
        # Encrypted files cannot be restored without an offline private key.
        with path.open("rb") as source:
            digest = hashlib.file_digest(source, "sha256").hexdigest()
        check = "БД проверена при создании; восстановление требует ключа age."
    else:
        meta = verify_restore(path)
        if meta.size_bytes != size:
            raise DeliveryError("Размер архива изменился во время проверки.")
        digest = meta.archive_sha256
        check = "Проверка БД и вложений: успешно."
    caption = (f"🗄 Бекап Sonar\n{instant.astimezone(MSK):%d.%m.%Y %H:%M} МСК\n"
               f"{check}\nРазмер: {size:,} Б\nSHA-256: {digest}\n"
               "База и вложения; без .env и файлов ключей. Содержит личные данные.")
    return path, caption


async def deliver_local_backup(con: sqlite3.Connection, settings: Settings, slot: float, last: float,
                               send: Callable[[Path, str], Awaitable[None]],
                               notify: Callable[[str, str], Awaitable[None]]) -> None:
    now = time.time()
    if not settings.backup_local or last < slot or _number(con, LAST_SENT) >= slot:
        return
    if now < _number(con, RETRY_AT):
        return
    # Persist the retry deadline before I/O, so a restart doesn't immediately
    # repeat an ambiguous upload. A confirmed receipt completes the daily slot.
    kv_set(con, RETRY_AT, str(now + RETRY_S))
    try:
        path, caption = await asyncio.to_thread(_prepare, settings, slot, now)
        await send(path, caption)
    except Exception as error:
        message = str(error) if isinstance(error, DeliveryError) else "Telegram не подтвердил доставку архива в тему Data."
        log.warning("Резервная копия в Telegram: %s (%s)", message, type(error).__name__)
        if _number(con, WARNED) < slot:
            try:
                await notify("telegram_failed", message + " Локальная копия сохранена.")
            except Exception:
                log.warning("Не удалось отправить статус доставки архива в Telegram")
            else:
                kv_set(con, WARNED, str(slot))
        return
    with tx(con):
        kv_set(con, LAST_SENT, str(slot))
        kv_set(con, RETRY_AT, "0")
    log.info("Резервная копия доставлена в тему Data.")
