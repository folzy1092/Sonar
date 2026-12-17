"""Расписание и состояние зашифрованных резервных копий."""
from __future__ import annotations

import asyncio
import logging
import sqlite3
import tempfile
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Awaitable, Callable

from .backup_archive import BackupError, BackupMetadata, create_archive
from .backup_store import BackupStore, BackupStoreError, backup_name
from .config import Settings
from .db import kv_get, kv_set, tx

log = logging.getLogger("sonar.backup")
MSK = timezone(timedelta(hours=3))
BACKUP_EVERY_S = 24 * 3600
LAST = "backup:encrypted:last"
DURATION = "backup:encrypted:duration"
STATE = "backup:encrypted:state"
VERIFIED = "backup:encrypted:verified"


def last_backup_slot(now: float) -> float:
    local = datetime.fromtimestamp(now, MSK)
    slot = local.replace(hour=4, minute=0, second=0, microsecond=0)
    if slot > local:
        slot -= timedelta(days=1)
    return slot.timestamp()


@dataclass(frozen=True)
class BackupResult:
    metadata: BackupMetadata
    retention_ok: bool
    verified_at: float | None = None


def run_backup(settings: Settings) -> BackupResult:
    store = BackupStore(settings.backup_remote, config=settings.backup_rclone_config)
    with tempfile.TemporaryDirectory(prefix=".sonar-backup-", dir=settings.data_dir) as temporary:
        output = Path(temporary) / backup_name()
        metadata = create_archive(settings.db_path, settings.data_dir, output, settings.backup_recipients)
        store.upload(output)
        try:
            store.prune(uploaded_name=output.name)
        except BackupStoreError:
            return BackupResult(metadata, retention_ok=False)
    return BackupResult(metadata, retention_ok=True, verified_at=store.last_verified_at)


async def backup_loop(
    con: sqlite3.Connection, settings: Settings,
    notify: Callable[[str, str], Awaitable[None]], check_every_s: int = 600,
) -> None:
    async def report(state: str, message: str) -> None:
        previous = kv_get(con, STATE)
        kv_set(con, STATE, state)
        if previous != state and (state != "ok" or previous is not None):
            if state == "ok":
                log.info("%s", message)
            else:
                log.warning("%s", message)
            await notify(state, message)

    if not settings.backup_remote or not settings.backup_recipients:
        await report("unconfigured", "Не заданы внешнее хранилище и открытые ключи резервных копий.")
        return
    while True:
        now = time.time()
        slot = last_backup_slot(now)
        try:
            last = float(kv_get(con, LAST) or 0)
        except ValueError:
            last = 0
        if last < slot:
            started = time.monotonic()
            try:
                result = await asyncio.to_thread(run_backup, settings)
            except BackupError as error:
                await report("archive_failed", f"Не удалось создать зашифрованную копию ({error.code}).")
            except BackupStoreError:
                await report("upload_failed", "Внешнее хранилище не приняло зашифрованную копию.")
            except OSError:
                await report("disk_failed", "Не удалось записать временные файлы резервной копии.")
            else:
                with tx(con):
                    kv_set(con, LAST, str(time.time()))
                    kv_set(con, DURATION, f"{time.monotonic() - started:.2f}")
                    if result.retention_ok:
                        kv_set(con, VERIFIED, str(result.verified_at or 0))
                if result.retention_ok:
                    await report("ok", "Резервное копирование восстановлено.")
                else:
                    await report("retention_failed", "Копия сохранена. Не удалось завершить очистку старых копий.")
        until_slot = last_backup_slot(time.time()) + BACKUP_EVERY_S - time.time()
        await asyncio.sleep(max(0.05, min(check_every_s, until_slot)))
