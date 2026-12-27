import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import threading
import time
import zipfile
from contextlib import closing
from types import SimpleNamespace

import pytest

from sonar import backup_archive, db, sync
from sonar.backup_archive import BackupError, create_archive, verify_restore
from sonar.bot import restore


@pytest.fixture
def age_keys(tmp_path):
    if not shutil.which("age") or not shutil.which("age-keygen"):
        pytest.skip("age and age-keygen are required for an encrypted round trip")
    # age 1.4 switched the default to PQ; Sonar currently supports classic X25519 recipients.
    help_text = subprocess.run(["age-keygen", "--help"], check=False, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True).stdout
    keygen = ["age-keygen", "-pq=false"] if "-pq=false" in help_text else ["age-keygen"]
    identities = [tmp_path / "identity-a", tmp_path / "identity-b", tmp_path / "identity-other"]
    recipients = []
    for identity in identities:
        subprocess.run([*keygen, "-o", str(identity)], check=True, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL)
        recipient = subprocess.check_output(["age-keygen", "-y", str(identity)], text=True).strip()
        assert backup_archive.RECIPIENT.fullmatch(recipient), "Expected a classic X25519 age recipient"
        recipients.append(recipient)
    return identities, tuple(recipients)


def _insert_user(con, name, number):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (name, number, name, name, name, db.now_ms()))


@pytest.fixture
def source(tmp_path):
    root = tmp_path / "source"
    root.mkdir()
    database = root / "sonar.db"
    con = db.connect(database)
    _insert_user(con, "listener", 1)
    sync.put(con, "listener", "playlist", "album", {"name": "Album"}, 1)
    sync.put(con, "listener", "playlist_item", "entry", {"playlist_id": "album", "ref": "sc:1"}, 1)
    sync.put(con, "listener", "like", "sc:1", {"ref": "sc:1"}, 1)
    try:
        yield root, database, con
    finally:
        con.close()


def _add_attachment(source, *, path=None, file_id="0123456789abcdef", active=True):
    root, _, con = source
    directory = root / "support_files"
    directory.mkdir(exist_ok=True)
    name = f"{file_id}.png"
    image = directory / name
    image.write_bytes(b"fixture image")
    now = db.now_ms()
    con.execute(
        "INSERT INTO support_files (id, user_id, name, mime, size, path, token, created_at, expires_at) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (file_id, "listener", name, "image/png", image.stat().st_size, str(path or image),
         f"fixture-{file_id}", now - 100, now + 60_000 if active else now - 1),
    )
    return image


def test_real_age_round_trip_with_two_recipients(source, tmp_path, age_keys):
    root, database, con = source
    image = _add_attachment(source)
    stale = _add_attachment(source, file_id="0123456789abcdeb", active=False)
    (root / "fernet.key").write_text("outside-backup")
    (root / ".env").write_text("outside-backup")
    (root / "logs").mkdir()
    (root / "logs" / "sonar.log").write_text("outside-backup")
    identities, recipients = age_keys
    encrypted = tmp_path / "backup.age"
    exported = tmp_path / "restore"
    result = create_archive(database, root, encrypted, recipients[:2])
    assert result.archive_sha256 == hashlib.sha256(encrypted.read_bytes()).hexdigest()
    assert encrypted.stat().st_mode & 0o777 == 0o600
    assert result.counts["playlists"] == result.counts["playlist_items"] == result.counts["likes"] == 1
    assert result.attachment_count == 1
    for index, identity in enumerate(identities[:2]):
        checked = verify_restore(encrypted, identity, exported if index else None)
        assert checked.archive_sha256 == result.archive_sha256
        assert checked.counts == result.counts and checked.created_at_ms == result.created_at_ms
    assert (exported / "support_files" / image.name).read_bytes() == image.read_bytes()
    assert not (exported / "support_files" / stale.name).exists()
    assert set(p.name for p in exported.iterdir()) == {"sonar.db", "support_files"}
    with sqlite3.connect(exported / "sonar.db") as restored:
        assert restored.execute("SELECT path FROM support_files").fetchall() == [
            (str(exported / "support_files" / image.name),)
        ]
    assert con.execute("SELECT count(*) FROM support_files").fetchone()[0] == 2
    assert not list(root.glob(".backup-*"))
    assert not list(tmp_path.glob(".restore-*"))


def test_wrong_key_and_corrupt_ciphertext_leave_no_output(source, tmp_path, age_keys):
    root, database, _ = source
    identities, recipients = age_keys
    encrypted = tmp_path / "backup.age"
    untouched = tmp_path / "last-verified.age"
    untouched.write_bytes(b"prior verified archive")
    output = tmp_path / "restore"
    create_archive(database, root, encrypted, recipients[:1])
    with pytest.raises(BackupError, match="^decrypt_failed$"):
        verify_restore(encrypted, identities[-1], output)
    cipher = bytearray(encrypted.read_bytes())
    cipher[-1] ^= 0x80
    encrypted.write_bytes(cipher)
    with pytest.raises(BackupError, match="^decrypt_failed$"):
        verify_restore(encrypted, identities[0], output)
    assert not output.exists() and not list(tmp_path.glob(".restore-*"))
    assert untouched.read_bytes() == b"prior verified archive"


def test_snapshot_is_consistent_during_wal_writes(source, tmp_path):
    root, database, con = source
    assert con.execute("PRAGMA journal_mode").fetchone()[0] == "wal"
    stop, ready = threading.Event(), threading.Event()
    errors = []

    def write():
        try:
            with sqlite3.connect(database, isolation_level=None) as separate:
                for number in range(2, 20_000):
                    if stop.is_set():
                        return
                    name = f"listener-{number}"
                    with db.tx(separate):
                        _insert_user(separate, name, number)
                        sync.put(separate, name, "playlist", "album", {"name": "Album"}, 1)
                    ready.set()
        except Exception as error:
            errors.append(error)

    worker = threading.Thread(target=write)
    worker.start()
    stage = tmp_path / "snapshot"
    stage.mkdir()
    try:
        assert ready.wait(2)
        counts = backup_archive._pack(stage, database, root, db.now_ms())
    finally:
        stop.set()
        worker.join(timeout=5)
    assert not worker.is_alive() and not errors
    assert counts["playlists"] == counts["users"] > 1
    # Новый ZIP оставляет прежний способ выборочного импорта и ничего не пишет в живую БД при просмотре.
    decoded = restore.extract_db(stage / "archive.zip", tmp_path)
    result = restore.preview(con, "listener", decoded)
    assert result["backup"] == result["live_now"] == 1 and result["restore"] == 0


@pytest.mark.skipif(not all(hasattr(os, flag) for flag in ("O_DIRECTORY", "O_NOFOLLOW", "O_NONBLOCK"))
                    or os.open not in os.supports_dir_fd, reason="requires POSIX descriptor-relative attachment reads")
def test_missing_file_from_gc_is_skipped_but_live_loss_aborts(source, tmp_path, monkeypatch):
    root, database, con = source
    image = _add_attachment(source)
    stage = tmp_path / "snapshot"
    stage.mkdir()
    original = backup_archive._attachment_open

    def removed(directory, name):
        con.execute("DELETE FROM support_files")
        image.unlink()
        return original(directory, name)

    monkeypatch.setattr(backup_archive, "_attachment_open", removed)
    assert backup_archive._pack(stage, database, root, db.now_ms())["support_files"] == 0
    monkeypatch.setattr(backup_archive, "_attachment_open", original)
    image = _add_attachment(source)
    image.unlink()
    stage = tmp_path / "missing"
    stage.mkdir()
    with pytest.raises(BackupError, match="^missing_attachment$"):
        backup_archive._pack(stage, database, root, db.now_ms())


@pytest.mark.parametrize("symlink", [False, True])
def test_rejects_attachment_outside_allowlist(source, tmp_path, symlink):
    root, database, _ = source
    outside = tmp_path / "outside.png"
    outside.write_bytes(b"must remain outside backups")
    image = _add_attachment(source, path=None if symlink else outside)
    if symlink:
        image.unlink()
        try:
            image.symlink_to(outside)
        except OSError as err:
            if getattr(err, "winerror", None) != 1314:
                raise
            pytest.skip("creating symlinks requires Windows Developer Mode or the symlink privilege")
    stage = tmp_path / "snapshot"
    stage.mkdir()
    with pytest.raises(BackupError, match="^invalid_attachment$"):
        backup_archive._pack(stage, database, root, db.now_ms())


def test_refuses_untrusted_archive_path_before_extraction(tmp_path):
    zipped = tmp_path / "invalid.zip"
    with zipfile.ZipFile(zipped, "w") as archive:
        archive.writestr("support_files/../../escapes", b"do not extract")
    stage = tmp_path / "snapshot"
    stage.mkdir()
    with pytest.raises(BackupError, match="invalid_"):
        backup_archive._unpack(zipped, stage, None)
    assert not (tmp_path / "escapes").exists() and not list(stage.iterdir())


@pytest.mark.skipif(not hasattr(os, "fchmod"), reason="requires POSIX file permissions on the encrypted staging file")
def test_ciphertext_never_published_when_age_fails(source, tmp_path, monkeypatch):
    root, database, _ = source
    encrypted = tmp_path / "backup.age"
    recipient = "age1" + "q" * 58

    def age_fails(*args, **kwargs):
        kwargs["stdout"].write(b"partial output")
        return subprocess.CompletedProcess(args, 1)

    monkeypatch.setattr(backup_archive.subprocess, "run", age_fails)
    with pytest.raises(BackupError, match="^encrypt_failed$"):
        create_archive(database, root, encrypted, (recipient,))
    assert not encrypted.exists() and not list(root.glob(".backup-*"))
    assert not list(tmp_path.glob(".backup-publish-*"))


def test_disk_full_and_foreign_key_errors_are_specific(source, tmp_path, monkeypatch):
    root, database, con = source
    output = tmp_path / "backup.age"
    recipient = "age1" + "q" * 58
    monkeypatch.setattr(backup_archive.shutil, "disk_usage", lambda _: SimpleNamespace(free=0))
    with pytest.raises(BackupError, match="^no_space$"):
        create_archive(database, root, output, (recipient,))
    assert not output.exists()
    con.execute("PRAGMA foreign_keys = OFF")
    con.execute("INSERT INTO sync_rows VALUES ('ghost', 'like', 'sc:1', '{}', 100, 1)")
    with pytest.raises(BackupError, match="^sqlite_foreign_keys$"):
        create_archive(database, root, output, (recipient,))


def test_snapshot_drops_caches_and_monitoring_but_keeps_user_data(source, tmp_path):
    root, database, con = source
    con.execute("INSERT INTO public_lyrics_cache (key, plain, at) VALUES ('a|b', 'text', 1)")
    con.execute("INSERT INTO lyrics_translations (text_hash, lang, json, at) VALUES ('h', 'en', '[]', 1)")
    con.execute("INSERT INTO status_checks (ts, item, state) VALUES (1, 'api', 'ok')")
    con.execute("INSERT INTO client_checks (user_id, service, ok, at) VALUES ('listener', 'yandex', 1, 1)")
    con.execute("INSERT INTO monitoring_samples (at, resources_json, traffic_json) VALUES (1, '{}', '{}')")
    con.execute("INSERT INTO monitoring_alerts (kind, active, changed_at) VALUES ('disk', 1, 1)")
    con.execute("INSERT INTO lyrics_misses (ref, first_at, last_at) VALUES ('sc:9', 1, 1)")
    stage = tmp_path / "stage"
    stage.mkdir()
    counts = backup_archive._pack(stage, database, root, db.now_ms())
    with zipfile.ZipFile(stage / "archive.zip") as archive:
        archive.extract("sonar.db", tmp_path / "unpacked")
    with sqlite3.connect(tmp_path / "unpacked" / "sonar.db") as restored:
        for table in backup_archive.TRANSIENT_TABLES:
            assert restored.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == 0, table
        assert restored.execute("SELECT count(*) FROM users").fetchone()[0] == 1
        assert restored.execute("SELECT count(*) FROM lyrics_misses").fetchone()[0] == 1
    assert counts["likes"] == 1
    # Живая база не тронута.
    assert con.execute("SELECT count(*) FROM public_lyrics_cache").fetchone()[0] == 1


def test_remove_stale_workdirs_respects_age_prefix_and_symlinks(tmp_path):
    old = time.time() - 3 * 3600
    stale = tmp_path / ".backup-old"
    stale.mkdir()
    (stale / "sonar.db").write_bytes(b"x")
    fresh = tmp_path / ".sonar-backup-fresh"
    fresh.mkdir()
    foreign = tmp_path / "builds"
    foreign.mkdir()
    for directory in (stale, foreign):
        os.utime(directory, (old, old))
    assert backup_archive.remove_stale_workdirs(tmp_path) == 1
    assert not stale.exists() and fresh.exists() and foreign.exists()
    assert backup_archive.remove_stale_workdirs(tmp_path / "missing") == 0


@pytest.mark.skipif(not backup_archive._restore_cleanup_available(), reason="needs POSIX flock and fd-based rmtree")
def test_restore_cleanup_only_removes_old_unlocked_sonar_workdirs(tmp_path):
    module = backup_archive
    deadline = time.time() - module.STALE_WORKDIR_S - 60

    def workdir(name, old=True, marked=True):
        stage = tmp_path / name
        stage.mkdir(mode=0o700)
        if marked:
            marker = stage / module.RESTORE_WORK_LEASE
            marker.write_bytes(module.RESTORE_WORK_MARK)
            marker.chmod(0o600)
        (stage / "scratch.zip").write_bytes(b"fixture")
        if old:
            os.utime(stage, (deadline, deadline))
        return stage

    keep = workdir("restored")
    with module._restore_workdir(tmp_path) as active:
        os.utime(active, (deadline, deadline))
        prefix = module.RESTORE_WORK_PREFIX
        abandoned = workdir(prefix + "abandoned")
        fresh = workdir(prefix + "fresh", old=False)
        unmarked = workdir(prefix + "unmarked", marked=False)
        legacy = workdir(".restore-legacy")
        symlink = tmp_path / (prefix + "symlink")
        symlink.symlink_to(keep, target_is_directory=True)
        marker_link = workdir(prefix + "marker-link", marked=False)
        (marker_link / module.RESTORE_WORK_LEASE).symlink_to(keep / module.RESTORE_WORK_LEASE)
        os.utime(marker_link, (deadline, deadline))
        assert module._remove_abandoned_restore_workdirs(tmp_path) == 1
        assert not abandoned.exists()
        assert all(candidate.exists() for candidate in (active, keep, fresh, unmarked, legacy, marker_link))
        assert symlink.is_symlink() and (keep / "scratch.zip").read_bytes() == b"fixture"
    assert not active.exists()


def test_verify_restore_failed_attempt_leaves_no_new_workdir(tmp_path, monkeypatch):
    def decrypt_failed(*args):
        raise BackupError("decrypt_failed")

    monkeypatch.setattr(backup_archive, "_read_identities", lambda _: b"fixture")
    monkeypatch.setattr(backup_archive, "_decrypt", decrypt_failed)
    destination = tmp_path / "restored"
    with pytest.raises(BackupError, match="decrypt_failed"):
        verify_restore(tmp_path / "copy", tmp_path / "identity", destination)
    assert not destination.exists()
    assert not list(tmp_path.glob(".restore-*"))


@pytest.mark.skipif(shutil.which("rclone") is None, reason="rclone required for local storage smoke")
def test_job_to_offsite_to_operator_cli_restore(source, tmp_path, age_keys, capsys):
    """Full supported path; throwaway keys, real age/rclone, synthetic SQLite, no network."""
    from sonar import backup_cli, backup_jobs
    from sonar.config import Settings

    root, _, _ = source
    attachment = _add_attachment(source)
    identities, recipients = age_keys
    destination = tmp_path / "fake-offsite"
    config = tmp_path / "fixture-rclone"
    config.write_text("[fixture]\ntype = local\n")
    remote = f"fixture:{destination}"
    settings = Settings(data_dir=root, backup_remote=remote, backup_rclone_config=str(config),
                        backup_recipients=recipients[:1])
    job = backup_jobs.run_backup(settings)
    assert job.retention_ok and job.verified_at is None
    archive, = destination.glob("*.zip.age")
    restored = tmp_path / "restored-offsite"
    args = [str(archive), "--identity", str(identities[0])]
    assert backup_cli.main(["verify", *args, "--output", str(restored)]) == 0
    assert (restored / "support_files" / attachment.name).read_bytes() == attachment.read_bytes()
    with sqlite3.connect(restored / "sonar.db") as con:
        assert con.execute("SELECT id FROM users").fetchall() == [("listener",)]
        assert set(con.execute("SELECT type, key FROM sync_rows WHERE value_json IS NOT NULL")) == {
            ("playlist", "album"), ("playlist_item", "entry"), ("like", "sc:1")}
    assert backup_cli.main(["mark-verified", *args, "--remote", remote, "--rclone-config", str(config)]) == 0
    assert (destination / (archive.name + ".verified")).is_file()
    assert not list(root.glob(".sonar-backup-*"))
    assert str(identities[0]) not in capsys.readouterr().out


def test_plain_backup_round_trip_without_age(source, tmp_path, monkeypatch):
    root, database, _ = source
    attachment = _add_attachment(source)
    (root / ".env").write_text("outside-backup")
    (root / "fernet.key").write_text("outside-backup")
    monkeypatch.setattr(backup_archive, "_age", lambda *a, **k: pytest.fail("age must not run"))
    archive = tmp_path / "backup.zip"
    meta = create_archive(database, root, archive, (), encrypted=False)
    assert archive.stat().st_mode & 0o777 == 0o600
    assert meta.archive_sha256 == hashlib.sha256(archive.read_bytes()).hexdigest()
    with zipfile.ZipFile(archive) as zipped:
        assert set(zipped.namelist()) == {"sonar.db", "manifest.json", "support_files/" + attachment.name}
    restored = tmp_path / "restored-plain"
    checked = verify_restore(archive, output=restored)
    assert checked.archive_sha256 == meta.archive_sha256
    assert checked.counts == meta.counts
    assert (restored / "support_files" / attachment.name).read_bytes() == attachment.read_bytes()
    with sqlite3.connect(restored / "sonar.db") as con:
        assert con.execute("SELECT id FROM users").fetchall() == [("listener",)]
    assert not list(root.glob(".backup-*"))
    with pytest.raises(BackupError, match="invalid_recipients"):
        create_archive(database, root, tmp_path / "default.zip.age", ())
    with pytest.raises(BackupError, match="identity_required"):
        verify_restore(tmp_path / "default.zip.age")


@pytest.mark.skipif(shutil.which("rclone") is None, reason="rclone required for local storage smoke")
def test_plain_job_to_offsite_to_operator_cli_restore(source, tmp_path, monkeypatch):
    from sonar import backup_cli, backup_jobs
    from sonar.config import Settings

    root, _, _ = source
    monkeypatch.setattr(backup_archive, "_age", lambda *a, **k: pytest.fail("age must not run"))
    destination = tmp_path / "fake-offsite"
    config = tmp_path / "fixture-rclone"
    config.write_text("[fixture]\ntype = local\n")
    remote = f"fixture:{destination}"
    settings = Settings(data_dir=root, backup_remote=remote,
                        backup_rclone_config=config, backup_encryption=False)
    assert settings.backup_missing == []
    job = backup_jobs.run_backup(settings)
    assert job.retention_ok
    archive, = destination.glob("*.zip")
    assert not list(destination.glob("*.age"))
    assert backup_cli.main(["verify", str(archive)]) == 0
    assert backup_cli.main(["mark-verified", str(archive), "--remote", remote, "--rclone-config", str(config)]) == 0
    assert (destination / (archive.name + ".verified")).is_file()
    assert not list(root.glob(".sonar-backup-*"))


def test_local_job_and_cli_restore_without_external_tools(source, tmp_path, monkeypatch, capsys):
    from sonar import backup_cli, backup_jobs
    from sonar.config import Settings

    from sonar import list_shares

    attachment = _add_attachment(source)
    root, database, original = source
    snapshot = {"kind": "playlist", "source": "pl:album", "name": "Album",
                "tracks": [{"ref": "sc:1", "title": "Сигнал", "artist": "Тест"}]}
    closed = list_shares.create(original, "listener", snapshot)
    assert list_shares.retire(original, "listener", closed, "closed")
    active = list_shares.create(original, "listener", {**snapshot, "publish": True})
    # 2 000 отдельных записей, включая повторы одного трека.
    with db.tx(original):
        for index in range(2, 2001):
            sync.put(original, "listener", "playlist_item", f"entry-{index}",
                     {"playlist_id": "album", "ref": "sc:1", "position": index}, index)
    rows = "SELECT type, key, value_json, rev, client_ts FROM sync_rows ORDER BY rev"
    expected = [tuple(row) for row in original.execute(rows)]
    monkeypatch.setattr(backup_archive, "_age", lambda *a, **k: pytest.fail("age must not run"))
    monkeypatch.setattr(subprocess, "run", lambda *a, **k: pytest.fail("no external command"))
    settings = Settings(data_dir=root, backup_remote="local", backup_encryption=False)
    assert settings.backup_missing == []
    result = backup_jobs.run_backup(settings)
    assert result.retention_ok
    archive, = settings.backup_directory.glob("*.zip")
    assert archive.stat().st_mode & 0o777 == 0o600
    assert settings.backup_directory.stat().st_mode & 0o777 == 0o700
    restored = tmp_path / "restored-local"
    assert backup_cli.main(["verify", str(archive), "--output", str(restored)]) == 0
    report = json.loads(capsys.readouterr().out)
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    assert report["archive_sha256"] == digest == result.metadata.archive_sha256
    assert report["duration_s"] >= 0 and not report["verified_marker"]
    assert report["counts"] == result.metadata.counts == {
        "users": 1, "tickets": 0, "support_messages": 0, "support_files": 1,
        "playlists": 1, "playlist_items": 2000, "likes": 1,
    }
    assert not (restored / "sonar.db").samefile(database)
    with closing(sqlite3.connect(restored / "sonar.db")) as con:
        assert con.execute("SELECT id FROM users").fetchall() == [("listener",)]
        assert con.execute("PRAGMA integrity_check").fetchone() == ("ok",)
        assert con.execute("PRAGMA foreign_key_check").fetchall() == []
        assert con.execute(rows).fetchall() == expected
        assert con.execute("SELECT path FROM support_files").fetchone() == (str(restored / "support_files" / attachment.name),)
    # Повторное открытие через штатную миграцию тоже не должно вернуть отозванную ссылку.
    with closing(db.connect(restored / "sonar.db")) as migrated:
        assert list_shares.get(migrated, closed) is None
        assert list_shares.unavailable(migrated, closed) == (403, "share_closed")
        assert list_shares.get(migrated, active)["tracks"][0]["ref"] == "sc:1"
        assert [tuple(row) for row in migrated.execute(rows)] == expected
    assert (restored / "support_files" / attachment.name).read_bytes() == attachment.read_bytes()
    assert backup_cli.main(["mark-verified", str(archive), "--remote", "local",
                            "--local-dir", str(settings.backup_directory)]) == 0
    marked = json.loads(capsys.readouterr().out)
    assert marked["verified_marker"] and marked["archive_sha256"] == digest
    marker = settings.backup_directory / (archive.name + ".verified")
    assert marker.read_text("ascii").splitlines() == [digest, f"duration_s={marked['duration_s']:.2f}"]
    assert not list(settings.backup_directory.glob(".partial-*"))
    assert not list(root.glob(".sonar-backup-*"))


def test_restore_reports_sqlite_full_and_leaves_no_partial_database(source, tmp_path, monkeypatch):
    root, database, _ = source
    _add_attachment(source)
    archive = tmp_path / "snapshot.zip"
    create_archive(database, root, archive, (), encrypted=False)
    output = tmp_path / "restored"
    connect = sqlite3.connect

    class FullDisk(sqlite3.Connection):
        def executemany(self, sql, parameters):
            if sql.startswith("UPDATE support_files"):
                exc = sqlite3.OperationalError("disk full")
                exc.sqlite_errorcode = sqlite3.SQLITE_FULL
                raise exc
            return super().executemany(sql, parameters)

    with monkeypatch.context() as patch:
        patch.setattr(sqlite3, "connect", lambda *a, **kw: connect(*a, factory=FullDisk, **kw))
        with pytest.raises(BackupError, match="no_space"):
            verify_restore(archive, output=output)
    assert not output.exists()
    assert not list(tmp_path.glob(".restore-sonar-*"))
    assert verify_restore(archive, output=output).attachment_count == 1


@pytest.mark.parametrize("damage,code", [("attachment", "archive_checksum"), ("counts", "archive_counts")])
def test_restore_rejects_inconsistent_manifest_without_output(source, tmp_path, damage, code):
    root, database, _ = source
    attachment = _add_attachment(source)
    archive = tmp_path / "snapshot.zip"
    create_archive(database, root, archive, (), encrypted=False)
    damaged = tmp_path / "damaged.zip"
    # ZIP корректен, включая CRC. Ошибку можно заметить только при сверке манифеста.
    with zipfile.ZipFile(archive) as src, zipfile.ZipFile(damaged, "w") as dst:
        for name in src.namelist():
            data = src.read(name)
            if damage == "attachment" and name == "support_files/" + attachment.name:
                data = bytes([data[0] ^ 1]) + data[1:]
            if damage == "counts" and name == "manifest.json":
                manifest = json.loads(data)
                manifest["counts"]["playlist_items"] += 1
                data = json.dumps(manifest).encode()
            dst.writestr(name, data)
    output = tmp_path / "restored"
    with pytest.raises(BackupError, match=code):
        verify_restore(damaged, output=output)
    assert not output.exists()
    assert not list(tmp_path.glob(".restore-sonar-*"))
