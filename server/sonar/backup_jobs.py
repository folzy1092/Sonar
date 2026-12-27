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

from .backup_telegram import deliver_local_backup
from .backup_archive import RUN_PREFIX, BackupError, BackupMetadata, create_archive, remove_stale_workdirs
from .backup_store import BackupNotVisible, BackupStore, LocalBackupStore, BackupStoreError, backup_name
from .config import Settings
from .db import kv_get, kv_set, tx

log = logging.getLogger("sonar.backup")
MSK = timezone(timedelta(hours=3))
BACKUP_EVERY_S = 24 * 3600
LAST = "backup:encrypted:last"
STORAGE_MODE = "backup:storage_mode"
DURATION = "backup:encrypted:duration"
# Отдельно: фактический статус для панели и последний статус, обработанный уведомлением.
CURRENT_STATE = "backup:encrypted:current_state"
# В старых версиях отправитель мог молча вернуть управление после отказа Telegram.
LEGACY_STATE = "backup:encrypted:state"
STATE = "backup:encrypted:notified_state_v2"
PENDING_NOTICE = "backup:encrypted:pending_notice"
NOTICE_RETRY_AT = "backup:encrypted:notice_retry_at"
# One diagnostic follow-up for an incident already announced by an older build.
DETAIL_NOTIFIED = "backup:encrypted:detail_notified"
NOTICE_RETRY_S = 600
VERIFIED = "backup:encrypted:verified"
FAILURES = "backup:encrypted:failures"
RETRY_AT = "backup:encrypted:retry_at"
# Пауза после 1-й, 2-й и следующих подряд неудач: 10 минут, час, 4 часа.
RETRY_DELAYS_S = (600, 3600, 4 * 3600)
STALE_AFTER_S = 26 * 3600
# Проверка восстановления раз в неделю; ещё сутки на возраст выбранной копии и ежедневное обновление списка.
VERIFICATION_MAX_AGE_DAYS = 8


# В уведомление попадают только заранее известные подсказки, без путей и вывода утилит.
_ARCHIVE_HINTS = {
    "no_space": "Проверь свободное место и квоту диска для временных файлов.",
    "filesystem": "Проверь доступ процесса к каталогу данных и временным файлам.",
    "age_unavailable": "Проверь установку age и PATH процесса сервера.",
    "age_timeout": "Слишком долгое шифрование. Проверь нагрузку на сервер.",
    "invalid_recipients": "Проверь формат открытых ключей в SONAR_BACKUP_RECIPIENTS.",
    "encrypt_failed": "Проверь запуск age и открытые ключи получателей.",
    "sqlite_timeout": "Снимок базы не завершился вовремя. Проверь нагрузку на базу.",
    "sqlite_snapshot": "Проверь доступ к базе и место для снимка.",
    "sqlite_integrity": "Проверь целостность базы SQLite на отдельной копии.",
    "sqlite_foreign_keys": "Проверь связи между таблицами на отдельной копии базы.",
    "sqlite_playlist": "Проверь данные плейлистов на отдельной копии базы.",
    "missing_attachment": "Не найдено вложение обращения. Проверь наличие файлов поддержки.",
    "invalid_attachment": "Проверь размер и доступность вложений обращений.",
    "output_exists": "Имя архива уже занято. Проверь каталог временных копий.",
    "archive_limit": "Превышен лимит архива. Проверь размеры базы и вложений.",
}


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
    verification_failed: bool = False


def run_backup(settings: Settings) -> BackupResult:
    store = (LocalBackupStore(settings.backup_directory) if settings.backup_local
             else BackupStore(settings.backup_remote, config=settings.backup_rclone_config))
    with tempfile.TemporaryDirectory(prefix=RUN_PREFIX, dir=settings.data_dir) as temporary:
        if settings.backup_encryption:
            output = Path(temporary) / backup_name()
            metadata = create_archive(settings.db_path, settings.data_dir, output, settings.backup_recipients)
        else:
            output = Path(temporary) / backup_name(encrypted=False)
            metadata = create_archive(settings.db_path, settings.data_dir, output, (), encrypted=False)
        store.upload(output)
        try:
            store.prune(uploaded_name=output.name)
        except BackupNotVisible:
            raise  # Не обновлять LAST и не считать это только сбоем очистки.
        except BackupStoreError as error:
            return BackupResult(metadata, retention_ok=False,
                                verification_failed=settings.backup_local and error.phase == "hashsum")
    return BackupResult(metadata, retention_ok=True, verified_at=store.last_verified_at)


async def backup_loop(
    con: sqlite3.Connection, settings: Settings,
    notify: Callable[[str, str], Awaitable[None]], check_every_s: int = 600, *,
    startup_missing_logged: bool = False, startup_missing_sent: bool = False,
    startup_missing_group_explicit: bool = True,
    send_archive: Callable[[Path, str], Awaitable[None]] | None = None,
) -> None:
    def record(state: str, message: str, *, logged: bool = False, detailed: bool = False) -> None:
        current, previous = kv_get(con, CURRENT_STATE), kv_get(con, STATE)
        pending = kv_get(con, PENDING_NOTICE)
        with tx(con):
            kv_set(con, CURRENT_STATE, state)
            # Первый штатный успех не анонсируем. Учитываем прежнюю аварию при обновлении.
            first_ok = previous is None and state == "ok" and kv_get(con, LEGACY_STATE) in (None, "ok")
            if state != current:
                kv_set(con, DETAIL_NOTIFIED, "")
            refresh = detailed and previous == state and not kv_get(con, DETAIL_NOTIFIED)
            if (previous == state and not refresh) or first_ok:
                kv_set(con, STATE, state)
                if pending:
                    kv_set(con, PENDING_NOTICE, "")
                    kv_set(con, NOTICE_RETRY_AT, "0")
            elif state != current or not pending:
                kv_set(con, PENDING_NOTICE, message)
                kv_set(con, NOTICE_RETRY_AT, "0")
                if not logged:
                    (log.info if state == "ok" else log.warning)("%s", message)
            elif message != pending:
                kv_set(con, PENDING_NOTICE, message)  # после перезапуска причина могла уточниться

    async def deliver() -> None:
        message = kv_get(con, PENDING_NOTICE)
        if not message or time.time() < _kv_number(con, NOTICE_RETRY_AT):
            return
        state = kv_get(con, CURRENT_STATE)
        try:
            await notify(state, message)
        except Exception as error:
            log.warning("Уведомление о резервной копии не отправлено: %s", type(error).__name__)
            kv_set(con, NOTICE_RETRY_AT, str(time.time() + NOTICE_RETRY_S))
        else:
            with tx(con):
                kv_set(con, STATE, state)
                if state in ("upload_failed", "stale") and "Диагностика: " in message:
                    kv_set(con, DETAIL_NOTIFIED, "1")
                kv_set(con, PENDING_NOTICE, "")
                kv_set(con, NOTICE_RETRY_AT, "0")

    def failed(state: str, message: str, last: float, *, detailed: bool = False) -> None:
        failures = int(_kv_number(con, FAILURES)) + 1
        if last > 0 and time.time() - last > STALE_AFTER_S:
            # Одно состояние на всё время простоя: смена причины не шлёт новое уведомление.
            state, message = "stale", f"Нет успешной копии больше 26 часов. {message}"
        with tx(con):
            kv_set(con, FAILURES, str(failures))
            kv_set(con, RETRY_AT, str(time.time() + retry_delay(failures)))
            record(state, message, detailed=detailed)

    await asyncio.to_thread(remove_stale_workdirs, settings.data_dir)
    if missing := settings.backup_missing:
        if startup_missing_sent or not startup_missing_group_explicit:
            # Either the consolidated report already arrived, or the effective
            # operator group is unavailable/invalid. Runtime alerts are unchanged.
            if not startup_missing_sent and not startup_missing_logged:
                log.warning("Для резервных копий не заданы: %s.", ", ".join(missing))
            with tx(con):
                kv_set(con, CURRENT_STATE, "unconfigured")
                if startup_missing_sent:
                    kv_set(con, STATE, "unconfigured")
                kv_set(con, PENDING_NOTICE, "")
                kv_set(con, NOTICE_RETRY_AT, "0")
            return
        record("unconfigured", "Для резервных копий не заданы: " + ", ".join(missing) + ".",
               logged=startup_missing_logged)
        while kv_get(con, PENDING_NOTICE):
            await deliver()
            if kv_get(con, PENDING_NOTICE):
                await asyncio.sleep(max(0.05, _kv_number(con, NOTICE_RETRY_AT) - time.time()))
        return
    mode = "local" if settings.backup_local else "remote"
    previous_mode = kv_get(con, STORAGE_MODE) or "remote"
    if previous_mode != mode:
        # Do not present an old remote success as a new local copy or carry its retry delay.
        with tx(con):
            for key in (LAST, DURATION, VERIFIED, FAILURES, RETRY_AT, NOTICE_RETRY_AT):
                kv_set(con, key, "0")
            for key in (STATE, LEGACY_STATE, PENDING_NOTICE, DETAIL_NOTIFIED):
                kv_set(con, key, "")
            kv_set(con, CURRENT_STATE, "scheduled")
            kv_set(con, STORAGE_MODE, mode)
    elif not kv_get(con, STORAGE_MODE):
        kv_set(con, STORAGE_MODE, mode)
    if kv_get(con, CURRENT_STATE) == "unconfigured":
        # Конфигурацию уже вернули: не отправляем прежнюю ошибку и не обещаем успех до загрузки.
        with tx(con):
            kv_set(con, CURRENT_STATE, "scheduled")
            kv_set(con, PENDING_NOTICE, "")
            kv_set(con, NOTICE_RETRY_AT, "0")
    while True:
        now = time.time()
        slot = last_backup_slot(now)
        last = _kv_number(con, LAST)
        if last < slot and now >= _kv_number(con, RETRY_AT):
            started = time.monotonic()
            try:
                result = await asyncio.to_thread(run_backup, settings)
            except BackupError as error:
                hint = _ARCHIVE_HINTS.get(error.code, "Причина неизвестна. Проверь доступ к базе и временной папке, затем журнал сервера.")
                failed("archive_failed", f"Не удалось создать резервную копию. {hint}", last)
            except BackupStoreError as error:
                message = ("Хранилище не подтвердило наличие новой копии. Проверь доступ к списку файлов."
                           if isinstance(error, BackupNotVisible)
                           else "Резервная копия не создана: проверь настройки хранилища." if error.phase == "config"
                           else "Не удалось сохранить локальную резервную копию." if settings.backup_local
                           else "Не удалось отправить резервную копию во внешнее хранилище.")
                diagnostic = error.diagnostic
                if diagnostic:
                    message += "\n" + diagnostic
                    # Log every failed attempt even if the notification state hasn't changed.
                    log.warning("Резервная копия: %s", diagnostic)
                failed("upload_failed", message, last, detailed=bool(diagnostic))
            except OSError:
                failed("disk_failed", "Не удалось записать временные файлы резервной копии.", last)
            except Exception as error:
                # Текст исключения может содержать данные из базы: в журнал только тип.
                log.error("Резервная копия: неожиданная ошибка %s", type(error).__name__)
                failed(
                    "archive_failed", f"Не удалось создать резервную копию (unexpected_{type(error).__name__}).", last
                )
            else:
                with tx(con):
                    kv_set(con, LAST, str(time.time()))
                    kv_set(con, DURATION, f"{time.monotonic() - started:.2f}")
                    kv_set(con, FAILURES, "0")
                    kv_set(con, RETRY_AT, "0")
                    if result.retention_ok:
                        kv_set(con, VERIFIED, str(result.verified_at or 0))
                        record("ok", "Локальная резервная копия сохранена. Скачай ее отдельно от сервера."
                               if settings.backup_local else "Резервное копирование восстановлено.")
                        if settings.backup_local:
                            log.info("Локальная резервная копия сохранена; файл проверен по SHA-256.")
                    elif result.verification_failed:
                        kv_set(con, VERIFIED, "0")
                        record("retention_failed", "Копия сохранена. Сверка ранее проверенного архива не прошла. "
                               "Старые копии сохранены. Проверь восстановление новой копии.")
                    else:
                        record("retention_failed", "Копия сохранена. Не удалось завершить очистку старых копий.")
        await deliver()
        if send_archive is not None:
            await deliver_local_backup(con, settings, last_backup_slot(time.time()),
                                       _kv_number(con, LAST), send_archive, notify)
        until_slot = last_backup_slot(time.time()) + BACKUP_EVERY_S - time.time()
        until_notice = (_kv_number(con, NOTICE_RETRY_AT) - time.time()
                        if kv_get(con, PENDING_NOTICE) else check_every_s)
        await asyncio.sleep(max(0.05, min(check_every_s, until_slot, until_notice)))
