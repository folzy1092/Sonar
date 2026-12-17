import asyncio

import pytest

from sonar import backup_jobs
from sonar.backup_archive import BackupError, BackupMetadata
from sonar.backup_store import BackupStoreError
from sonar.config import Settings
from sonar.db import kv_get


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
