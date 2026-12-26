import hashlib
from datetime import UTC, datetime, timedelta
from pathlib import Path
from shutil import which
import subprocess

import pytest

from sonar import backup_cli
from sonar.backup_archive import BackupError, BackupMetadata
from sonar.backup_store import BackupStore, BackupStoreError, backup_name


START = datetime(2026, 12, 16, 5, tzinfo=UTC)


def _archive(directory: Path, days: int = 0) -> Path:
    filename = directory / backup_name(START - timedelta(days=days))
    filename.write_bytes(b"fixture ciphertext only\n")
    return filename


class FixtureStore(BackupStore):
    def __init__(self):
        super().__init__("backup:sonar")
        self.files = set()
        self.operations = []
        self.fail_upload = False

    def _run(self, *args, error):
        self.operations.append(args)
        if args[0] == "copyto":
            if self.fail_upload:
                raise BackupStoreError(error)
            self.files.add(args[-1].rsplit("/", 1)[-1])
        elif args[0] == "lsf":
            return "\n".join(sorted(self.files)).encode()
        elif args[0] == "deletefile":
            self.files.remove(args[1].rsplit("/", 1)[-1])
        else:
            raise AssertionError(args[0])
        return b""


def test_failed_upload_never_starts_cleanup(tmp_path):
    encrypted = _archive(tmp_path)
    store = FixtureStore()
    store.fail_upload = True
    with pytest.raises(BackupStoreError, match="отправить"):
        store.upload(encrypted)
    with pytest.raises(BackupStoreError, match="после успешной"):
        store.prune(uploaded_name=encrypted.name)
    assert [op[0] for op in store.operations] == ["copyto"]


def test_no_cleanup_without_present_verified_archive(tmp_path):
    encrypted, old = _archive(tmp_path), _archive(tmp_path, 120)
    store = FixtureStore()
    store.files.update({old.name, _archive(tmp_path, 121).name + ".verified"})
    store.upload(encrypted)
    assert store.prune(uploaded_name=encrypted.name) == []
    assert old.name in store.files
    assert [op[0] for op in store.operations] == ["copyto", "lsf"]


def test_cleanup_keeps_daily_weekly_last_verified_and_unknown_files(tmp_path):
    encrypted = _archive(tmp_path)
    daily = [_archive(tmp_path, n).name for n in range(1, 7)]
    older_daily = _archive(tmp_path, 7).name
    weekly = [_archive(tmp_path, n).name for n in (10, 17, 24, 31)]
    expiry = _archive(tmp_path, 38).name
    latest_verified = _archive(tmp_path, 100).name
    obsolete_verified = _archive(tmp_path, 107).name
    store = FixtureStore()
    store.files.update([*daily, older_daily, *weekly, expiry, latest_verified, latest_verified + ".verified",
                        obsolete_verified, obsolete_verified + ".verified", "readme.txt"])
    store.upload(encrypted)
    assert set(store.prune(uploaded_name=encrypted.name)) == {older_daily, expiry, obsolete_verified}
    assert store.files == {
        encrypted.name, *daily, *weekly, latest_verified, latest_verified + ".verified", "readme.txt",
    }


@pytest.mark.parametrize("remote", ["", "/tmp/file", "backup:", "backup:/", "backup:foo/../outside", "-bad:x",
                                    "backup:root\nother", "backup://root"])
def test_only_dedicated_remote_folder_allowed(remote):
    with pytest.raises(BackupStoreError, match="remote:path"):
        BackupStore(remote)


def test_rclone_failure_does_not_report_paths_or_command_output(tmp_path, monkeypatch):
    encrypted = _archive(tmp_path)
    store = BackupStore("backup:private-folder")

    def fail(*args, **kwargs):
        raise subprocess.CalledProcessError(1, ["rclone", "private-folder"], stderr=b"private diagnostics")

    monkeypatch.setattr(subprocess, "run", fail)
    with pytest.raises(BackupStoreError) as caught:
        store.upload(encrypted)
    assert "private" not in str(caught.value)
    assert caught.value.__suppress_context__


def test_cli_verify_runs_only_local_restore(tmp_path, monkeypatch, capsys):
    encrypted = _archive(tmp_path)
    identity = tmp_path / "identity"
    output = tmp_path / "restored"

    def verified(archive, key, *, output):
        assert archive == encrypted and key == identity and output.name == "restored"
        return BackupMetadata(1, 0.1, {"likes": 2}, 0, 100, "1" * 64)

    def unexpected_remote(*args, **kwargs):
        pytest.fail("verify contacted rclone")

    monkeypatch.setattr(backup_cli, "verify_restore", verified)
    monkeypatch.setattr(backup_cli, "BackupStore", unexpected_remote)
    assert backup_cli.main(["verify", str(encrypted), "--identity", str(identity), "--output", str(output)]) == 0
    result = capsys.readouterr()
    assert '"verified_marker": false' in result.out
    assert str(output) not in result.out and not result.err


def test_cli_checks_archive_before_marking(tmp_path, monkeypatch, capsys):
    encrypted = _archive(tmp_path)
    identity = tmp_path / "identity"

    def corrupt(*args, **kwargs):
        raise BackupError("decrypt_failed")

    def unexpected_remote(*args, **kwargs):
        pytest.fail("mark-verified contacted rclone despite verification failure")

    monkeypatch.setattr(backup_cli, "verify_restore", corrupt)
    monkeypatch.setattr(BackupStore, "_run", unexpected_remote)
    assert backup_cli.main(["mark-verified", str(encrypted), "--identity", str(identity),
                            "--remote", "backup:sonar"]) == 1
    error = capsys.readouterr().err
    assert "decrypt_failed" in error and str(identity) not in error


@pytest.mark.skipif(which("rclone") is None, reason="rclone не установлен")
def test_rclone_local_remote_checks_exact_ciphertext_before_marking(tmp_path):
    config = tmp_path / "rclone.conf"
    config.write_text("[backup]\ntype = local\n", encoding="ascii")
    remote = tmp_path / "offsite"
    remote.mkdir()
    store = BackupStore(f"backup:{remote}", config)
    local = _archive(tmp_path)

    store.upload(local)
    assert (remote / local.name).read_bytes() == local.read_bytes()
    expected = hashlib.sha256(local.read_bytes()).hexdigest()
    local.write_bytes(b"same name, different content")
    with pytest.raises(BackupStoreError, match="изменился после проверки"):
        store.mark_verified(local, expected_sha256=expected)
    with pytest.raises(BackupStoreError, match="отличается"):
        store.mark_verified(local, expected_sha256=hashlib.sha256(local.read_bytes()).hexdigest())
    marker = remote / (local.name + ".verified")
    assert not marker.exists()
    local.write_bytes((remote / local.name).read_bytes())
    store.mark_verified(local, expected_sha256=expected)
    assert len(marker.read_text().strip()) == 64


def test_cli_mark_verified_passes_restore_duration(tmp_path, monkeypatch, capsys):
    encrypted = _archive(tmp_path)
    saved = {}

    monkeypatch.setattr(backup_cli, "verify_restore", lambda *a, **k: BackupMetadata(1, 3.456, {}, 0, 100, "1" * 64))
    monkeypatch.setattr(BackupStore, "mark_verified", lambda self, path, **kwargs: saved.update(kwargs))
    assert backup_cli.main(["mark-verified", str(encrypted), "--identity", str(tmp_path / "id"),
                            "--remote", "backup:sonar"]) == 0
    assert saved == {"expected_sha256": "1" * 64, "duration_s": 3.456}


def test_plain_and_encrypted_retention_are_independent(tmp_path):
    store = FixtureStore()
    old_encrypted = _archive(tmp_path, 120).name
    old_plain = backup_name(START - timedelta(days=120), encrypted=False)
    verified_plain = backup_name(START - timedelta(days=100), encrypted=False)
    daily_names = [backup_name(START - timedelta(days=n), encrypted=False) for n in range(1, 7)]
    weekly_names = [backup_name(START - timedelta(days=n), encrypted=False) for n in (10, 17, 24, 31)]
    new = tmp_path / backup_name(START, encrypted=False)
    new.write_bytes(b"fixture zip")
    store.files.update({old_encrypted, old_encrypted + ".verified", old_plain,
                        *daily_names, *weekly_names, verified_plain, verified_plain + ".verified"})
    store.upload(new)
    assert store.prune(uploaded_name=new.name) == [old_plain]
    assert old_encrypted in store.files and old_encrypted + ".verified" in store.files
    assert verified_plain in store.files


@pytest.mark.parametrize(("stderr", "reason"), [
    (b"didn't find section in config file (secret-path)", "invalid_config"),
    (b"oauth error: invalid_grant secret-token", "auth"),
    (b"HTTP status 401 token=secret", "auth"),
    (b"Error 403: storageQuotaExceeded, secret", "quota"),
    (b"403 Forbidden secret-folder", "permission"),
    (b"mkdir: permission denied secret-folder", "permission"),
    (b"dial tcp: lookup secret-host: no such host", "network"),
    (b"i/o timeout secret-host", "timeout"),
    (b"unrecognized secret diagnostics\xff", "unknown"),
])
def test_failure_reason_is_bounded_and_never_exposes_diagnostics(tmp_path, monkeypatch, stderr, reason):
    store = BackupStore("backup:secret-folder")
    local = _archive(tmp_path)

    def fail(*args, **kwargs):
        assert kwargs["stderr"] == subprocess.PIPE
        raise subprocess.CalledProcessError(1, ["rclone", "secret-folder"], stderr=stderr)

    monkeypatch.setattr(subprocess, "run", fail)
    with pytest.raises(BackupStoreError) as caught:
        store.upload(local)
    assert caught.value.reason == reason
    assert caught.value.phase == "copyto"
    assert caught.value.returncode == 1
    assert "код выхода rclone: 1" in caught.value.diagnostic
    assert "secret" not in caught.value.diagnostic + str(caught.value)
    assert caught.value.__suppress_context__
    assert store._uploaded is None


@pytest.mark.parametrize(("exception", "reason"), [
    (FileNotFoundError("secret executable"), "rclone_missing"),
    (PermissionError("secret executable"), "rclone_unavailable"),
    (subprocess.TimeoutExpired(["secret"], 1800, stderr=b"secret"), "timeout"),
])
def test_launch_failure_and_timeout_are_distinguished(tmp_path, monkeypatch, exception, reason):
    store = BackupStore("backup:secret-folder")
    local = _archive(tmp_path)

    def fail(*args, **kwargs):
        raise exception

    monkeypatch.setattr(subprocess, "run", fail)
    with pytest.raises(BackupStoreError) as caught:
        store.upload(local)
    assert caught.value.reason == reason
    assert "secret" not in caught.value.diagnostic + str(caught.value)
    assert caught.value.returncode is None


def test_invalid_config_has_pre_archive_phase():
    with pytest.raises(BackupStoreError) as caught:
        BackupStore("secret-invalid")
    assert caught.value.reason == "invalid_config"
    assert caught.value.phase == "config"
    assert "secret" not in caught.value.diagnostic


def test_local_store_refuses_symlink_and_public_directory(tmp_path):
    from sonar.backup_store import LocalBackupStore
    directory = tmp_path / "public"
    directory.mkdir(mode=0o755)
    directory.chmod(0o755)
    with pytest.raises(BackupStoreError, match="Небезопасный"):
        LocalBackupStore(directory)
    directory.chmod(0o700)
    link = tmp_path / "link"
    link.symlink_to(directory, target_is_directory=True)
    with pytest.raises(BackupStoreError, match="Небезопасный"):
        LocalBackupStore(link)


def test_local_store_retains_verified_and_never_overwrites(tmp_path):
    from sonar.backup_store import LocalBackupStore
    store = LocalBackupStore(tmp_path / "private")
    recent, old, verified = (_archive(tmp_path, n) for n in (0, 100, 107))
    for file in (old, verified):
        store.upload(file)
    store.mark_verified(verified, expected_sha256=hashlib.sha256(verified.read_bytes()).hexdigest())
    store.upload(recent)
    assert store.prune(uploaded_name=recent.name) == []  # weekly slots have room
    old_bytes = (store.directory / recent.name).read_bytes()
    recent.write_bytes(b"unexpected replacement")
    with pytest.raises(BackupStoreError):
        store.upload(recent)
    assert (store.directory / recent.name).read_bytes() == old_bytes
    with pytest.raises(BackupStoreError):
        store.prune(uploaded_name=recent.name)
    assert not list(store.directory.glob(".partial-*"))


@pytest.mark.parametrize("corrupt", ["archive", "marker"])
def test_local_retention_rechecks_latest_verified_before_deleting_older_copy(tmp_path, corrupt):
    from sonar.backup_store import LocalBackupStore

    store = LocalBackupStore(tmp_path / "private")

    def upload(days, *, verified=False):
        archive = tmp_path / backup_name(START - timedelta(days=days), encrypted=False)
        archive.write_bytes(f"archive-{days}".encode())
        store.upload(archive)
        if verified:
            store.mark_verified(archive, expected_sha256=hashlib.sha256(archive.read_bytes()).hexdigest())
        return store.directory / archive.name

    # Обе отмеченные копии вне обычных дневных и недельных слотов.
    old = upload(107, verified=True)
    newer = upload(100, verified=True)
    for age in (31, 24, 17, 10, 6, 5, 4, 3, 2, 1):
        upload(age)
    latest = upload(0)
    if corrupt == "archive":
        newer.write_bytes(b"damaged-100")
    else:
        newer.with_suffix(".zip.verified").write_bytes(b"")
    before = set(store.directory.iterdir())
    with pytest.raises(BackupStoreError) as error:
        store.prune(uploaded_name=latest.name)
    assert error.value.phase == "hashsum"
    assert store.last_verified_at is None
    assert old.read_bytes() == b"archive-107"
    assert set(store.directory.iterdir()) == before

    # После проверки новой копии очистка снова доступна.
    store.mark_verified(latest, expected_sha256=hashlib.sha256(latest.read_bytes()).hexdigest())
    assert set(store.prune(uploaded_name=latest.name)) == {old.name, newer.name}
    assert store.last_verified_at == START.timestamp()
    assert latest.read_bytes() == b"archive-0"


@pytest.mark.parametrize("bad_marker", [b"\xff\xfe\x00", b"x" * 8192, b"\x00" * 64])
def test_repeat_verification_rejects_invalid_local_marker_without_replacement(tmp_path, bad_marker):
    from sonar.backup_store import LocalBackupStore, VERIFIED
    store = LocalBackupStore(tmp_path / "private")
    source = _archive(tmp_path)
    expected = hashlib.sha256(source.read_bytes()).hexdigest()
    store.upload(source)
    marker = store.directory / (source.name + VERIFIED)
    marker.write_bytes(bad_marker)
    with pytest.raises(BackupStoreError):
        store.mark_verified(source, expected_sha256=expected, duration_s=2.5)
    assert marker.read_bytes() == bad_marker
    assert (store.directory / source.name).read_bytes() == source.read_bytes()
    with pytest.raises(BackupStoreError):
        store.prune(uploaded_name=source.name)


def test_repeat_verification_preserves_first_duration_and_digest(tmp_path):
    from sonar.backup_store import LocalBackupStore, VERIFIED
    store = LocalBackupStore(tmp_path / "private")
    source = _archive(tmp_path)
    expected = hashlib.sha256(source.read_bytes()).hexdigest()
    store.upload(source)
    store.mark_verified(source, expected_sha256=expected, duration_s=2.5)
    store.mark_verified(source, expected_sha256=expected, duration_s=4)
    marker = store.directory / (source.name + VERIFIED)
    assert marker.read_text("ascii") == expected + "\nduration_s=2.50\n"
    assert store.prune(uploaded_name=source.name) == []
