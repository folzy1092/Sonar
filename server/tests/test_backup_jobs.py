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


def test_failed_notification_is_retried_on_next_cycle(con, tmp_path):
    async def exercise():
        attempts = []

        async def alert(state, message):
            attempts.append(state)
            if len(attempts) == 1:
                raise ConnectionError("telegram down")

        settings = Settings(data_dir=tmp_path)
        await backup_jobs.backup_loop(con, settings, alert)
        assert kv_get(con, backup_jobs.STATE) is None
        await backup_jobs.backup_loop(con, settings, alert)
        await backup_jobs.backup_loop(con, settings, alert)
        assert attempts == ["unconfigured", "unconfigured"]
        assert kv_get(con, backup_jobs.STATE) == "unconfigured"

    asyncio.run(exercise())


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

        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert reports == ["stale", "stale"]
        assert kv_get(con, backup_jobs.STATE) == "stale"

        kv_set(con, backup_jobs.RETRY_AT, "0")
        await _run_loop(con, settings, alert)
        assert reports == ["stale", "stale"]  # доставленный статус больше не шлём

    asyncio.run(exercise())
