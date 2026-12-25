import asyncio
import os
import sqlite3
import time

import pytest

from sonar import backup_jobs
from sonar.backup_archive import BackupError, BackupMetadata
from sonar.backup_store import BackupStoreError
from sonar.config import Settings
from sonar.db import kv_get, kv_set


def test_jobs_upload_only_after_successful_encryption(tmp_path, monkeypatch):
    settings = Settings(data_dir=tmp_path, backup_remote="backup:sonar", backup_recipients=("fixture",))
    operations = []

    class Store:
        def __init__(self, remote, config):
            pass

        def upload(self, path):
            operations.append("upload")
            assert path.read_bytes() == b"ciphertext"

        def prune(self, *, uploaded_name):
            operations.append("prune")
            raise BackupStoreError("Test failure")

    def encrypt(db_path, data_dir, output, recipients):
        operations.append("encrypt")
        output.write_bytes(b"ciphertext")
        return BackupMetadata(1, 0.1, {}, 0, 10, "sha")

    monkeypatch.setattr(backup_jobs, "BackupStore", Store)
    monkeypatch.setattr(backup_jobs, "create_archive", encrypt)
    assert not backup_jobs.run_backup(settings).retention_ok
    assert operations == ["encrypt", "upload", "prune"]
    assert not list(tmp_path.iterdir())

    def fails(*args):
        raise BackupError("encrypt_failed")

    monkeypatch.setattr(backup_jobs, "create_archive", fails)
    with pytest.raises(BackupError, match="encrypt_failed"):
        backup_jobs.run_backup(settings)
    assert operations == ["encrypt", "upload", "prune"]
    assert not list(tmp_path.iterdir())


def test_no_configuration_notifies_once_and_never_opens_storage(con, tmp_path, monkeypatch):
    async def exercise():
        reports = []

        async def alert(state, message):
            reports.append(state)

        def cannot_backup(*args):
            pytest.fail("Backup should require configuration")

        monkeypatch.setattr(backup_jobs, "run_backup", cannot_backup)
        settings = Settings(data_dir=tmp_path)
        await backup_jobs.backup_loop(con, settings, alert)
        await backup_jobs.backup_loop(con, settings, alert)
        assert reports == ["unconfigured"]
        assert kv_get(con, backup_jobs.LAST) is None

    asyncio.run(exercise())


def _loop_settings(tmp_path):
    return Settings(data_dir=tmp_path, backup_remote="backup:sonar", backup_recipients=("fixture",))


async def _run_loop(con, settings, notify, duration=0.4):
    task = asyncio.create_task(backup_jobs.backup_loop(con, settings, notify, check_every_s=0.05))
    await asyncio.sleep(duration)
    assert not task.done(), "backup_loop must keep running"
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task


def _ok_result():
    return backup_jobs.BackupResult(BackupMetadata(1, 0.1, {}, 0, 10, "sha"), retention_ok=True, verified_at=5)


def test_retry_delay_grows_to_four_hours():
    assert [backup_jobs.retry_delay(n) for n in (1, 2, 3, 4, 50)] == [600, 3600, 14400, 14400, 14400]


def test_failed_cycle_waits_with_growing_delay_and_success_resets(con, tmp_path, monkeypatch):
    async def exercise():
        calls = []
        reports = []
        outcomes = [BackupStoreError("x"), BackupStoreError("x"), _ok_result()]

        async def alert(state, message):
            reports.append(state)

        def run(settings):
            calls.append(time.time())
            outcome = outcomes.pop(0)
            if isinstance(outcome, Exception):
                raise outcome
            return outcome

        monkeypatch.setattr(backup_jobs, "run_backup", run)
        settings = _loop_settings(tmp_path)
        await _run_loop(con, settings, alert)
        assert len(calls) == 1  # вторая попытка ждёт 10 минут, а не 50 мс
        assert kv_get(con, backup_jobs.FAILURES) == "1"
        assert 590 < float(kv_get(con, backup_jobs.RETRY_AT)) - time.time() <= 600

        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert len(calls) == 2
        assert kv_get(con, backup_jobs.FAILURES) == "2"
        assert 3590 < float(kv_get(con, backup_jobs.RETRY_AT)) - time.time() <= 3600

        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert len(calls) == 3
        assert kv_get(con, backup_jobs.FAILURES) == "0" and kv_get(con, backup_jobs.RETRY_AT) == "0"
        assert kv_get(con, backup_jobs.LAST) is not None
        assert reports == ["upload_failed", "ok"]

    asyncio.run(exercise())


def test_unexpected_exception_reports_and_does_not_kill_loop(con, tmp_path, monkeypatch, caplog):
    async def exercise():
        reports = []
        messages = []

        async def alert(state, message):
            reports.append(state)
            messages.append(message)

        def run(settings):
            raise sqlite3.OperationalError("secret user row")

        monkeypatch.setattr(backup_jobs, "run_backup", run)
        await _run_loop(con, _loop_settings(tmp_path), alert)
        assert reports == ["archive_failed"]
        assert kv_get(con, backup_jobs.FAILURES) == "1"
        assert "secret" not in messages[0]

    with caplog.at_level("ERROR", logger="sonar.backup"):
        asyncio.run(exercise())
    assert "OperationalError" in caplog.text and "secret" not in caplog.text


def test_long_failure_becomes_single_stale_alert(con, tmp_path, monkeypatch):
    async def exercise():
        reports = []

        async def alert(state, message):
            reports.append(state)

        def run(settings):
            raise BackupStoreError("x")

        monkeypatch.setattr(backup_jobs, "run_backup", run)
        kv_set(con, backup_jobs.LAST, str(time.time() - backup_jobs.STALE_AFTER_S - 60))
        settings = _loop_settings(tmp_path)
        await _run_loop(con, settings, alert)
        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert reports == ["stale"]

    asyncio.run(exercise())


@pytest.mark.parametrize("with_symlink", [False, True])
def test_loop_start_removes_only_stale_backup_workdirs(con, tmp_path, with_symlink):
    async def exercise():
        async def alert(state, message):
            pass

        old = time.time() - 3 * 3600
        stale = [tmp_path / ".sonar-backup-abc", tmp_path / ".backup-xyz"]
        for directory in stale:
            directory.mkdir()
            (directory / "sonar.db").write_bytes(b"plain")
            os.utime(directory, (old, old))
        fresh = tmp_path / ".backup-fresh"
        fresh.mkdir()
        other = tmp_path / "support_files"
        other.mkdir()
        os.utime(other, (old, old))
        similar = tmp_path / "backup-old"
        similar.mkdir()
        os.utime(similar, (old, old))
        outside = tmp_path / "outside"
        outside.mkdir()
        (outside / "keep").write_text("x")
        os.utime(outside, (old, old))
        link = tmp_path / ".backup-link"
        if with_symlink:
            try:
                link.symlink_to(outside, target_is_directory=True)
            except OSError as err:
                if getattr(err, "winerror", None) != 1314:
                    raise
                pytest.skip("creating symlinks requires Windows Developer Mode or the symlink privilege")
        regular = tmp_path / ".backup-file"
        regular.write_text("x")

        await backup_jobs.backup_loop(con, Settings(data_dir=tmp_path), alert)
        assert not any(directory.exists() for directory in stale)
        assert fresh.exists() and other.exists() and similar.exists()
        assert (outside / "keep").exists() and regular.exists()
        if with_symlink:
            assert link.is_symlink()

    asyncio.run(exercise())


def test_unconfigured_notice_retries_real_operator_path_without_restart(con, tmp_path, monkeypatch):
    from sonar.logs import ERROR_TOPIC, LogGroup

    class Bot:
        def __init__(self):
            self.sent = []
            self.retry, self.accept = asyncio.Event(), asyncio.Event()

        async def send_message(self, **kw):
            self.sent.append(kw)
            if len(self.sent) == 1:
                raise ConnectionError("telegram down")
            self.retry.set()
            await self.accept.wait()

    async def exercise():
        bot = Bot()
        kv_set(con, f"topic:-100:{ERROR_TOPIC}", "8")
        kv_set(con, backup_jobs.LEGACY_STATE, "unconfigured")  # прежняя отметка не доказывала доставку
        monkeypatch.setattr(backup_jobs, "NOTICE_RETRY_S", 0.06)
        settings = Settings(data_dir=tmp_path, backup_remote="not-to-be-printed:private")
        notices = LogGroup(bot, con, -100).backup_notice
        task = asyncio.create_task(backup_jobs.backup_loop(con, settings, notices))
        await asyncio.wait_for(bot.retry.wait(), 2)
        assert kv_get(con, backup_jobs.CURRENT_STATE) == "unconfigured"
        assert kv_get(con, backup_jobs.STATE) is None
        bot.accept.set()
        await asyncio.wait_for(task, 2)
        await backup_jobs.backup_loop(con, settings, notices)
        assert kv_get(con, backup_jobs.STATE) == "unconfigured"
        assert len(bot.sent) == 2
        for item in bot.sent:
            assert item["chat_id"] == -100 and item["message_thread_id"] == 8
            assert "SONAR_BACKUP_RECIPIENTS" in item["text"] and "SONAR_BACKUP_REMOTE" not in item["text"]
            assert "private" not in item["text"]

    asyncio.run(exercise())


def test_refused_recovery_retried_after_restart_without_second_archive(con, tmp_path, monkeypatch):
    attempts, archives = [], []
    kv_set(con, backup_jobs.STATE, "upload_failed")

    async def alert(state, message):
        attempts.append(state)
        if len(attempts) == 1:
            raise ConnectionError

    def run(settings):
        archives.append(1)
        return _ok_result()

    async def exercise():
        monkeypatch.setattr(backup_jobs, "run_backup", run)
        settings = _loop_settings(tmp_path)
        await _run_loop(con, settings, alert, duration=.15)
        assert kv_get(con, backup_jobs.CURRENT_STATE) == "ok"
        assert kv_get(con, backup_jobs.STATE) == "upload_failed"
        assert kv_get(con, backup_jobs.PENDING_NOTICE)
        assert 590 < float(kv_get(con, backup_jobs.NOTICE_RETRY_AT)) - time.time() <= 600
        await _run_loop(con, settings, alert, duration=.1)
        assert attempts == ["ok"]
        kv_set(con, backup_jobs.NOTICE_RETRY_AT, "0")
        await _run_loop(con, settings, alert, duration=.15)
        assert attempts == ["ok", "ok"] and archives == [1]
        assert kv_get(con, backup_jobs.STATE) == "ok" and not kv_get(con, backup_jobs.PENDING_NOTICE)

    asyncio.run(exercise())


def test_changed_missing_setting_updates_pending_text_without_resetting_backoff(con, tmp_path):
    async def exercise():
        due = str(time.time() + 600)
        kv_set(con, backup_jobs.CURRENT_STATE, "unconfigured")
        kv_set(con, backup_jobs.PENDING_NOTICE, "Предыдущая причина")
        kv_set(con, backup_jobs.NOTICE_RETRY_AT, due)

        async def alert(*args):
            pytest.fail("Retry delay must survive restart")

        task = asyncio.create_task(backup_jobs.backup_loop(con, Settings(data_dir=tmp_path, backup_recipients=("x",)), alert))
        try:
            async with asyncio.timeout(2):
                while kv_get(con, backup_jobs.PENDING_NOTICE) == "Предыдущая причина":
                    await asyncio.sleep(.01)
            pending = kv_get(con, backup_jobs.PENDING_NOTICE)
            assert "SONAR_BACKUP_REMOTE" in pending and "SONAR_BACKUP_RECIPIENTS" not in pending
            assert kv_get(con, backup_jobs.NOTICE_RETRY_AT) == due
        finally:
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task

    asyncio.run(exercise())


def test_upload_result_and_pending_status_commit_together(con, tmp_path, monkeypatch):
    kv_set(con, backup_jobs.STATE, "upload_failed")
    kv_set(con, backup_jobs.CURRENT_STATE, "upload_failed")
    original = backup_jobs.kv_set

    def stop(con, key, value):
        if key == backup_jobs.PENDING_NOTICE:
            raise sqlite3.OperationalError("simulated write failure")
        return original(con, key, value)

    async def no_send(*args):
        pytest.fail("Uncommitted notification must not be sent")

    monkeypatch.setattr(backup_jobs, "kv_set", stop)
    monkeypatch.setattr(backup_jobs, "run_backup", lambda _: _ok_result())
    with pytest.raises(sqlite3.OperationalError, match="simulated write failure"):
        asyncio.run(backup_jobs.backup_loop(con, _loop_settings(tmp_path), no_send))
    assert kv_get(con, backup_jobs.LAST) is None
    assert kv_get(con, backup_jobs.CURRENT_STATE) == "upload_failed"


def test_no_stale_failure_notice_if_status_recovers_before_retry(con, tmp_path, monkeypatch):
    kv_set(con, backup_jobs.STATE, "ok")
    kv_set(con, backup_jobs.CURRENT_STATE, "archive_failed")
    kv_set(con, backup_jobs.PENDING_NOTICE, "Старый статус")
    kv_set(con, backup_jobs.NOTICE_RETRY_AT, "0")

    async def alert(state, message):
        pytest.fail("A superseded problem must not be announced")

    monkeypatch.setattr(backup_jobs, "run_backup", lambda _: _ok_result())
    asyncio.run(_run_loop(con, _loop_settings(tmp_path), alert, duration=.15))
    assert kv_get(con, backup_jobs.STATE) == "ok" and not kv_get(con, backup_jobs.PENDING_NOTICE)


def test_configuration_restored_before_next_slot_retires_pending_warning(con, tmp_path, monkeypatch):
    kv_set(con, backup_jobs.LAST, str(time.time()))
    kv_set(con, backup_jobs.STATE, "ok")
    kv_set(con, backup_jobs.CURRENT_STATE, "unconfigured")
    kv_set(con, backup_jobs.PENDING_NOTICE, "Старый статус")

    async def alert(*args):
        pytest.fail("A corrected configuration is not an incident")

    monkeypatch.setattr(backup_jobs, "run_backup", lambda *_: pytest.fail("Not due"))
    asyncio.run(_run_loop(con, _loop_settings(tmp_path), alert, duration=.15))
    assert kv_get(con, backup_jobs.CURRENT_STATE) == "scheduled"
    assert kv_get(con, backup_jobs.STATE) == "ok" and not kv_get(con, backup_jobs.PENDING_NOTICE)


def test_stale_status_updates_during_notification_failure_with_retry_and_dedup(con, tmp_path, monkeypatch):
    async def exercise():
        reports = []

        async def alert(state, message):
            reports.append(state)
            if len(reports) == 1:
                raise ConnectionError("notification unavailable")

        def run(settings):
            raise BackupStoreError("upload unavailable")

        monkeypatch.setattr(backup_jobs, "run_backup", run)
        kv_set(con, backup_jobs.LAST, str(time.time() - backup_jobs.STALE_AFTER_S - 60))
        kv_set(con, backup_jobs.STATE, "ok")
        settings = _loop_settings(tmp_path)

        await _run_loop(con, settings, alert)
        assert kv_get(con, backup_jobs.CURRENT_STATE) == "stale"
        assert kv_get(con, backup_jobs.STATE) == "ok"
        assert reports == ["stale"]

        await _run_loop(con, settings, alert)
        assert reports == ["stale"]  # окно повтора ещё не истекло

        kv_set(con, backup_jobs.NOTICE_RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert reports == ["stale", "stale"]
        assert kv_get(con, backup_jobs.STATE) == "stale"

        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert reports == ["stale", "stale"]  # доставленный статус больше не шлём

    asyncio.run(exercise())


@pytest.mark.parametrize("listing", ["absent", "unavailable", "unreadable"])
def test_successful_copy_missing_from_remote_listing_is_not_reported_saved(con, tmp_path, monkeypatch, listing):
    from sonar.backup_store import BackupStore
    events, notices = [], []

    def store_run(self, *args, error):
        events.append(args[0])
        if args[0] == "copyto":
            return b""
        assert args[0] == "lsf"
        if listing == "unavailable":
            raise BackupStoreError("simulated list failure")
        return b"" if listing == "absent" else b"\xff"

    def fake_archive(db_path, data_dir, output, recipients):
        output.write_bytes(b"fixture only")
        return _ok_result().metadata

    async def notify(state, message):
        notices.append(state)

    monkeypatch.setattr(BackupStore, "_run", store_run)
    monkeypatch.setattr(backup_jobs, "create_archive", fake_archive)
    asyncio.run(_run_loop(con, _loop_settings(tmp_path), notify, duration=.15))
    assert notices == ["upload_failed"]
    assert kv_get(con, backup_jobs.LAST) is None
    assert float(kv_get(con, backup_jobs.RETRY_AT)) > time.time()
    assert events == ["copyto", "lsf"]


def test_existing_generic_incident_gets_one_detailed_notice_then_no_repeat(con, tmp_path, monkeypatch, caplog):
    import subprocess
    notices = []
    calls = []

    def fake_archive(db_path, data_dir, output, recipients):
        output.write_bytes(b"fixture only")
        return _ok_result().metadata

    def fail(cmd, **kwargs):
        calls.append(cmd)
        raise subprocess.CalledProcessError(1, cmd, stderr=b"HTTP status 401 token=secret")

    async def notify(state, message):
        notices.append((state, message))

    monkeypatch.setattr(backup_jobs, "create_archive", fake_archive)
    monkeypatch.setattr(subprocess, "run", fail)
    # A prior version already delivered the generic upload_failed state.
    kv_set(con, backup_jobs.CURRENT_STATE, "upload_failed")
    kv_set(con, backup_jobs.STATE, "upload_failed")
    kv_set(con, backup_jobs.FAILURES, "1")
    kv_set(con, backup_jobs.RETRY_AT, str(time.time() + 3600))
    settings = _loop_settings(tmp_path)

    asyncio.run(_run_loop(con, settings, notify, duration=.15))
    assert not calls and not notices  # startup cannot manufacture a new upload
    kv_set(con, backup_jobs.RETRY_AT, "0")  # simulate next scheduled attempt
    asyncio.run(_run_loop(con, settings, notify, duration=.15))
    assert len(calls) == 1 and len(notices) == 1
    assert notices[0][0] == "upload_failed"
    assert "отправка" in notices[0][1] and "авторизацию" in notices[0][1]
    assert "secret" not in notices[0][1] + caplog.text
    assert kv_get(con, backup_jobs.DETAIL_NOTIFIED) == "1"
    assert kv_get(con, backup_jobs.LAST) is None
    assert kv_get(con, backup_jobs.FAILURES) == "2"
    assert 3590 < float(kv_get(con, backup_jobs.RETRY_AT)) - time.time() <= 3600
    kv_set(con, backup_jobs.RETRY_AT, "0")
    asyncio.run(_run_loop(con, settings, notify, duration=.15))
    assert len(calls) == 2 and len(notices) == 1
    assert kv_get(con, backup_jobs.FAILURES) == "3"
    assert 14390 < float(kv_get(con, backup_jobs.RETRY_AT)) - time.time() <= 14400
    assert caplog.text.count("отклонило авторизацию") >= 2


def test_invalid_remote_is_reported_as_config_before_archive(con, tmp_path, monkeypatch):
    notices = []
    monkeypatch.setattr(backup_jobs, "create_archive", lambda *a, **k: pytest.fail("invalid config reached archive"))

    async def notify(state, message):
        notices.append((state, message))

    settings = Settings(data_dir=tmp_path, backup_remote="secret-invalid", backup_recipients=("fixture",))
    asyncio.run(_run_loop(con, settings, notify, duration=.15))
    assert notices[0][0] == "upload_failed"
    assert "настройка" in notices[0][1]
    assert "SONAR_BACKUP_REMOTE" in notices[0][1]
    assert "secret" not in notices[0][1]
    assert kv_get(con, backup_jobs.LAST) is None


def test_listing_failure_keeps_precise_stage_and_cannot_update_last(con, tmp_path, monkeypatch):
    import subprocess
    notices = []
    calls = []

    def fake_archive(db_path, data_dir, output, recipients):
        output.write_bytes(b"fixture only")
        return _ok_result().metadata

    def run(cmd, **kwargs):
        if "copyto" in cmd:
            calls.append("copyto")
            return subprocess.CompletedProcess(cmd, 0, stdout=b"")
        assert "lsf" in cmd
        calls.append("lsf")
        raise subprocess.CalledProcessError(1, cmd, stderr=b"HTTP status 403 secret")

    async def notify(state, message):
        notices.append((state, message))

    monkeypatch.setattr(backup_jobs, "create_archive", fake_archive)
    monkeypatch.setattr(subprocess, "run", run)
    asyncio.run(_run_loop(con, _loop_settings(tmp_path), notify, duration=.15))
    assert calls == ["copyto", "lsf"]
    assert notices[0][0] == "upload_failed"
    assert "не подтвердило наличие" in notices[0][1] and "список" in notices[0][1]
    assert "Отказано в доступе" in notices[0][1]
    assert "secret" not in notices[0][1]
    assert kv_get(con, backup_jobs.LAST) is None


def test_switch_to_local_resets_remote_success_and_retry(con, tmp_path, monkeypatch):
    async def exercise():
        calls = []
        reports = []
        async def alert(state, message):
            reports.append((state, message))
        def run(settings):
            calls.append(settings.backup_local)
            return _ok_result()
        monkeypatch.setattr(backup_jobs, "run_backup", run)
        kv_set(con, backup_jobs.LAST, str(time.time()))
        kv_set(con, backup_jobs.RETRY_AT, str(time.time() + 9999))
        kv_set(con, backup_jobs.VERIFIED, "1234")
        kv_set(con, backup_jobs.STATE, "ok")
        settings = Settings(data_dir=tmp_path, backup_remote="local", backup_encryption=False)
        await _run_loop(con, settings, alert)
        assert calls == [True]
        assert kv_get(con, backup_jobs.STORAGE_MODE) == "local"
        assert kv_get(con, backup_jobs.VERIFIED) == "5"
        assert any("Локальная резервная копия сохранена" in message for _, message in reports)
        await _run_loop(con, settings, alert)
        assert calls == [True]
    asyncio.run(exercise())


@pytest.mark.parametrize("code, hint", [
    ("no_space", "свободное место"),
    ("age_unavailable", "PATH"),
    ("invalid_recipients", "SONAR_BACKUP_RECIPIENTS"),
    ("sqlite_integrity", "целостность"),
    ("missing_attachment", "вложение"),
    ("unknown-private-fixture", "журнал"),
])
def test_archive_failure_gives_operator_a_safe_next_step(con, tmp_path, monkeypatch, caplog, code, hint):
    notices = []

    async def notify(state, message):
        notices.append((state, message))

    def fail(settings):
        raise BackupError(code)

    monkeypatch.setattr(backup_jobs, "run_backup", fail)
    asyncio.run(_run_loop(con, _loop_settings(tmp_path), notify, duration=.2))
    assert len(notices) == 1 and notices[0][0] == "archive_failed"
    assert hint in notices[0][1]
    assert "private-fixture" not in notices[0][1] + caplog.text
    assert kv_get(con, backup_jobs.LAST) is None
    assert float(kv_get(con, backup_jobs.RETRY_AT)) > time.time()


def test_local_damaged_verified_copy_clears_date_and_stops_retention(con, tmp_path):
    from sonar import backup_store, db

    settings = Settings(data_dir=tmp_path, backup_remote="local", backup_encryption=False)
    db.connect(settings.db_path).close()
    store = backup_store.LocalBackupStore(settings.backup_directory)
    saved = settings.backup_directory / backup_store.backup_name(encrypted=False)
    saved.write_bytes(b"changed")
    saved.with_suffix(".zip.verified").write_text("0" * 64 + "\n", encoding="ascii")
    kv_set(con, backup_jobs.STORAGE_MODE, "local")
    kv_set(con, backup_jobs.VERIFIED, "1234")
    reports = []

    async def exercise():
        notified = asyncio.Event()

        async def alert(state, message):
            reports.append((state, message))
            notified.set()

        task = asyncio.create_task(backup_jobs.backup_loop(con, settings, alert))
        try:
            await asyncio.wait_for(notified.wait(), timeout=10)
        finally:
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task

    asyncio.run(exercise())
    assert saved.read_bytes() == b"changed"
    assert len(list(store.directory.glob("*.zip"))) == 2
    assert float(kv_get(con, backup_jobs.LAST)) > 0
    assert kv_get(con, backup_jobs.VERIFIED) == "0"
    assert kv_get(con, backup_jobs.CURRENT_STATE) == "retention_failed"
    assert len(reports) == 1 and "Проверь восстановление" in reports[0][1]
