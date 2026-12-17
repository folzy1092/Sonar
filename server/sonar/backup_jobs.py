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

from .backup_archive import RUN_PREFIX, BackupError, BackupMetadata, create_archive, remove_stale_workdirs
from .backup_store import BackupStore, BackupStoreError, backup_name
from .config import Settings
from .db import kv_get, kv_set, tx

log = logging.getLogger("sonar.backup")
MSK = timezone(timedelta(hours=3))
BACKUP_EVERY_S = 24 * 3600
LAST = "backup:encrypted:last"
DURATION = "backup:encrypted:duration"
# Отдельно: фактический статус для панели и последний статус, обработанный уведомлением.
CURRENT_STATE = "backup:encrypted:current_state"
STATE = "backup:encrypted:state"
VERIFIED = "backup:encrypted:verified"
FAILURES = "backup:encrypted:failures"
RETRY_AT = "backup:encrypted:retry_at"
# Пауза после 1-й, 2-й и следующих подряд неудач: 10 минут, час, 4 часа.
RETRY_DELAYS_S = (600, 3600, 4 * 3600)
STALE_AFTER_S = 26 * 3600
# Проверка восстановления раз в неделю; ещё сутки на возраст выбранной копии и ежедневное обновление списка.
VERIFICATION_MAX_AGE_DAYS = 8


def last_backup_slot(now: float) -> float:
    local = datetime.fromtimestamp(now, MSK)
    slot = local.replace(hour=4, minute=0, second=0, microsecond=0)
    if slot > local:
        slot -= timedelta(days=1)
    return slot.timestamp()


def retry_delay(failures: int) -> int:
    return RETRY_DELAYS_S[min(max(failures, 1), len(RETRY_DELAYS_S)) - 1]


def _kv_number(con: sqlite3.Connection, key: str) -> float:
    try:
        return float(kv_get(con, key) or 0)
    except ValueError:
        return 0


@dataclass(frozen=True)
class BackupResult:
    metadata: BackupMetadata
    retention_ok: bool
    verified_at: float | None = None


def run_backup(settings: Settings) -> BackupResult:
    store = BackupStore(settings.backup_remote, config=settings.backup_rclone_config)
    with tempfile.TemporaryDirectory(prefix=RUN_PREFIX, dir=settings.data_dir) as temporary:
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
        kv_set(con, CURRENT_STATE, state)
        previous = kv_get(con, STATE)
        if previous != state and (state != "ok" or previous is not None):
            if state == "ok":
                log.info("%s", message)
            else:
                log.warning("%s", message)
            try:
                await notify(state, message)
            except Exception as error:  # уведомление не доставлено — оставляем старую отметку, чтобы сохранить повтор
                log.warning("Уведомление о резервной копии не отправлено: %s", type(error).__name__)
                return
        kv_set(con, STATE, state)

    async def failed(state: str, message: str, last: float) -> None:
        failures = int(_kv_number(con, FAILURES)) + 1
        with tx(con):
            kv_set(con, FAILURES, str(failures))
            kv_set(con, RETRY_AT, str(time.time() + retry_delay(failures)))
        if last > 0 and time.time() - last > STALE_AFTER_S:
            # Одно состояние на всё время простоя: смена причины не шлёт новое уведомление.
            state, message = "stale", f"Нет успешной копии больше 26 часов. {message}"
        await report(state, message)

    await asyncio.to_thread(remove_stale_workdirs, settings.data_dir)
    if not settings.backup_remote or not settings.backup_recipients:
        await report("unconfigured", "Не заданы внешнее хранилище и открытые ключи резервных копий.")
        return
    while True:
        now = time.time()
        slot = last_backup_slot(now)
        last = _kv_number(con, LAST)
        if last < slot and now >= _kv_number(con, RETRY_AT):
            started = time.monotonic()
            try:
                result = await asyncio.to_thread(run_backup, settings)
            except BackupError as error:
                await failed("archive_failed", f"Не удалось создать зашифрованную копию ({error.code}).", last)
            except BackupStoreError:
                await failed("upload_failed", "Внешнее хранилище не приняло зашифрованную копию.", last)
            except OSError:
                await failed("disk_failed", "Не удалось записать временные файлы резервной копии.", last)
            except Exception as error:
                # Текст исключения может содержать данные из базы: в журнал только тип.
                log.error("Резервная копия: неожиданная ошибка %s", type(error).__name__)
                await failed(
                    "archive_failed", f"Не удалось создать зашифрованную копию (unexpected_{type(error).__name__}).", last
                )
            else:
                with tx(con):
                    kv_set(con, LAST, str(time.time()))
                    kv_set(con, DURATION, f"{time.monotonic() - started:.2f}")
                    kv_set(con, FAILURES, "0")
                    kv_set(con, RETRY_AT, "0")
                    if result.retention_ok:
                        kv_set(con, VERIFIED, str(result.verified_at or 0))
                if result.retention_ok:
                    await report("ok", "Резервное копирование восстановлено.")
                else:
                    await report("retention_failed", "Копия сохранена. Не удалось завершить очистку старых копий.")
        until_slot = last_backup_slot(time.time()) + BACKUP_EVERY_S - time.time()
        await asyncio.sleep(max(0.05, min(check_every_s, until_slot)))
