"""Локальный снимок Sonar и зашифрованный архив age. Сетевой транспорт находится снаружи."""
from __future__ import annotations

import errno
import hashlib
import json
import os
import re
import shutil
import sqlite3
import stat
import subprocess
import time
import zipfile
import zlib
from contextlib import ExitStack, closing, contextmanager
from dataclasses import dataclass
from pathlib import Path
from tempfile import TemporaryDirectory, gettempdir

try:
    import fcntl
except ImportError:  # Windows: обычная очистка TemporaryDirectory, без удаления брошенных каталогов.
    fcntl = None

from .support_store import EXT_MIME, FOLDER, MAX_FILE_BYTES, ORPHAN_TTL_MS

DB_NAME = "sonar.db"
MANIFEST_NAME = "manifest.json"
CHUNK_SIZE = 1024 * 1024
MAX_DB_BYTES = 16 * 1024**3
MAX_ARCHIVE_BYTES = 256 * 1024**3
MAX_FILES = 100_000
MAX_MANIFEST_BYTES = 32 * 1024**2
TIMEOUT_SECONDS = 900
RECIPIENT = re.compile(r"age1[02-9ac-hj-np-z]{58}")
IDENTITY = re.compile(rb"AGE-SECRET-KEY-1[02-9AC-HJ-NP-Z]{58}")
ATTACHMENT_ID = re.compile(r"[0-9a-f]{16}")
DIGEST = re.compile(r"[0-9a-f]{64}")
LIVE_ATTACHMENTS = "expires_at > ? AND (ticket_id IS NOT NULL OR created_at > ?)"
RUN_PREFIX = ".sonar-backup-"
WORK_PREFIX = ".backup-"
RESTORE_WORK_PREFIX = ".restore-sonar-"
RESTORE_WORK_LEASE = ".sonar-restore-lease"
RESTORE_WORK_MARK = b"sonar-restore-v1\n"
STALE_WORKDIR_S = 2 * 3600
# Кэши и данные мониторинга: после восстановления наполняются заново, в копию не входят.
TRANSIENT_TABLES = (
    "public_lyrics_cache", "lyrics_translations", "status_checks", "client_checks",
    "monitoring_samples", "monitoring_alerts",
)


class BackupError(Exception):
    """Код причины для уведомлений без текста исключения, локального пути и секрета."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


@dataclass(frozen=True)
class BackupMetadata:
    created_at_ms: int
    duration_s: float
    counts: dict[str, int]
    attachment_count: int
    size_bytes: int
    archive_sha256: str


def _read_only(path: Path) -> sqlite3.Connection:
    con = sqlite3.connect(path.absolute().as_uri() + "?mode=ro", uri=True, timeout=5)
    con.execute("PRAGMA trusted_schema = OFF")
    return con


def _error_code(error: OSError) -> str:
    return "no_space" if error.errno in {errno.ENOSPC, errno.EDQUOT} else "filesystem"


def _snapshot(source: Path, destination: Path) -> None:
    deadline = time.monotonic() + TIMEOUT_SECONDS

    def progress(_status: int, _remaining: int, _total: int) -> None:
        if time.monotonic() > deadline:
            raise BackupError("sqlite_timeout")

    with closing(_read_only(source)) as live, closing(sqlite3.connect(destination)) as copy:
        # Фиксируем read transaction в WAL. Параллельная запись не перезапускает копирование страниц.
        live.execute("BEGIN")
        live.execute("SELECT count(*) FROM sqlite_schema").fetchone()
        live.backup(copy, pages=256, progress=progress)
        copy.execute("PRAGMA journal_mode = DELETE")


def _check_database(con: sqlite3.Connection) -> None:
    if con.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
        raise BackupError("sqlite_integrity")
    if con.execute("PRAGMA foreign_key_check").fetchone() is not None:
        raise BackupError("sqlite_foreign_keys")


def _counts(con: sqlite3.Connection) -> dict[str, int]:
    tables = ("users", "tickets", "support_messages", "support_files")
    counts = {table: con.execute(f"SELECT count(*) FROM {table}").fetchone()[0] for table in tables}
    for kind, name in (("like", "likes"), ("playlist", "playlists"), ("playlist_item", "playlist_items")):
        rows = con.execute(
            "SELECT value_json FROM sync_rows WHERE type = ? AND value_json IS NOT NULL", (kind,)
        )
        count = 0
        for (value,) in rows:
            if kind != "like":
                # Читаем содержимое плейлистов тем же JSON-форматом, что и sync.
                if not isinstance(json.loads(value), dict):
                    raise BackupError("sqlite_playlist")
            count += 1
        counts[name] = count
    return counts


def _attachment_name(file_id: str, stored: str) -> str:
    base = Path(stored).name
    stem, sep, ext = base.partition(".")
    if ATTACHMENT_ID.fullmatch(file_id) is None or stem != file_id or not sep or ext not in EXT_MIME:
        raise BackupError("invalid_attachment")
    return f"{FOLDER}/{base}"


def _attachment_open(directory: Path, name: str):
    parent = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        descriptor = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
    finally:
        os.close(parent)
    try:
        if not stat.S_ISREG(os.fstat(descriptor).st_mode):
            raise BackupError("invalid_attachment")
        return os.fdopen(descriptor, "rb")
    except BaseException:
        os.close(descriptor)
        raise


def _copy_and_hash(source, destination, limit: int) -> dict[str, int | str]:
    count = 0
    digest = hashlib.sha256()
    while chunk := source.read(CHUNK_SIZE):
        count += len(chunk)
        if count > limit:
            raise BackupError("archive_limit")
        digest.update(chunk)
        if destination is not None:
            destination.write(chunk)
    return {"size": count, "sha256": digest.hexdigest()}


def _collect_attachments(snapshot: sqlite3.Connection, source: Path, data_dir: Path, archive: zipfile.ZipFile,
                         created: int) -> dict[str, dict[str, int | str]]:
    snapshot.execute(
        f"DELETE FROM support_files WHERE NOT ({LIVE_ATTACHMENTS})", (created, created - ORPHAN_TTL_MS)
    )
    files = {}
    total = 0
    with closing(_read_only(source)) as live:
        rows = snapshot.execute("SELECT id, path, size FROM support_files ORDER BY id LIMIT ?", (MAX_FILES,)).fetchall()
        if len(rows) >= MAX_FILES - 1:
            raise BackupError("archive_limit")
        for file_id, stored, size in rows:
            archive_name = _attachment_name(file_id, stored)
            expected = data_dir.absolute() / archive_name
            if Path(stored).absolute() != expected or not 0 < size <= MAX_FILE_BYTES:
                raise BackupError("invalid_attachment")
            try:
                infile = _attachment_open(expected.parent, expected.name)
            except FileNotFoundError:
                now = time.time_ns() // 1_000_000
                if live.execute(
                    f"SELECT 1 FROM support_files WHERE id = ? AND {LIVE_ATTACHMENTS}",
                    (file_id, now, now - ORPHAN_TTL_MS),
                ).fetchone():
                    raise BackupError("missing_attachment") from None
                snapshot.execute("DELETE FROM support_files WHERE id = ?", (file_id,))
                continue
            except OSError as error:
                if error.errno in {errno.ELOOP, errno.ENOTDIR}:
                    raise BackupError("invalid_attachment") from None
                raise
            with infile, archive.open(archive_name, "w") as target:
                meta = _copy_and_hash(infile, target, size)
            if meta["size"] != size:
                raise BackupError("invalid_attachment")
            files[archive_name] = meta
            total += size
            if total > MAX_ARCHIVE_BYTES:
                raise BackupError("archive_limit")
            snapshot.execute("UPDATE support_files SET path = ? WHERE id = ?", (archive_name, file_id))
    return files


def _clear_transient(snapshot: sqlite3.Connection) -> None:
    existing = {name for (name,) in snapshot.execute("SELECT name FROM sqlite_schema WHERE type = 'table'")}
    for table in TRANSIENT_TABLES:
        if table in existing:
            snapshot.execute(f"DELETE FROM {table}")


def remove_stale_workdirs(data_dir: Path, max_age_s: float = STALE_WORKDIR_S) -> int:
    """Удаляет рабочие каталоги копии, оставшиеся после убитого процесса: в них лежит незашифрованная база.

    Только настоящие каталоги с точным префиксом прямо в data_dir; символические ссылки не трогаем и не проходим.
    """
    removed = 0
    deadline = time.time() - max_age_s
    try:
        entries = list(os.scandir(data_dir))
    except OSError:
        return 0
    for entry in entries:
        if not entry.name.startswith((RUN_PREFIX, WORK_PREFIX)):
            continue
        try:
            if entry.is_symlink() or not entry.is_dir(follow_symlinks=False):
                continue
            if entry.stat(follow_symlinks=False).st_mtime > deadline:
                continue
            shutil.rmtree(entry.path)
            removed += 1
        except OSError:
            continue
    return removed


def _file_metadata(path: Path, limit: int) -> dict[str, int | str]:
    with path.open("rb") as stream:
        return _copy_and_hash(stream, None, limit)


def _pack(stage: Path, source: Path, data_dir: Path, created: int) -> dict[str, int]:
    db = stage / DB_NAME
    _snapshot(source, db)
    with zipfile.ZipFile(stage / "archive.zip", "x", allowZip64=True) as archive:
        with closing(sqlite3.connect(db)) as con, con:
            con.execute("PRAGMA trusted_schema = OFF")
            _check_database(con)
            _clear_transient(con)
            attachments = _collect_attachments(con, source, data_dir, archive, created)
            counts = _counts(con)
        files = {DB_NAME: _file_metadata(db, MAX_DB_BYTES), **attachments}
        if sum(int(meta["size"]) for meta in files.values()) > MAX_ARCHIVE_BYTES:
            raise BackupError("archive_limit")
        archive.write(db, DB_NAME, compress_type=zipfile.ZIP_DEFLATED, compresslevel=3)
        archive.writestr(MANIFEST_NAME, json.dumps(
            {"format": 1, "created_at_ms": created, "counts": counts, "files": files},
            ensure_ascii=True, separators=(",", ":"), sort_keys=True,
        ))
    return counts


def _age(args: list[str], failure: str, output: Path, source=subprocess.DEVNULL) -> None:
    try:
        with output.open("xb") as handle:
            os.fchmod(handle.fileno(), 0o600)
            result = subprocess.run(
                ["age", *args], stdout=handle, stderr=subprocess.DEVNULL, stdin=source,
                timeout=TIMEOUT_SECONDS, start_new_session=True, check=False,
            )
            if result.returncode or handle.tell() <= 0:
                raise BackupError(failure)
            handle.flush()
            os.fsync(handle.fileno())
    except FileNotFoundError:
        raise BackupError("age_unavailable") from None
    except subprocess.TimeoutExpired:
        raise BackupError("age_timeout") from None


def _fsync_directory(directory: Path) -> None:
    descriptor = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


def create_archive(db_path: Path, data_dir: Path, output: Path, recipients: tuple[str, ...],
                   *, encrypted: bool = True) -> BackupMetadata:
    """Create a private snapshot; only an explicit opt-out permits a plain ZIP."""
    started = time.monotonic()
    created = time.time_ns() // 1_000_000
    if encrypted and (not recipients or len(recipients) > 16 or any(RECIPIENT.fullmatch(r) is None for r in recipients)):
        raise BackupError("invalid_recipients")
    if output.exists() or output.is_symlink():
        raise BackupError("output_exists")
    try:
        with TemporaryDirectory(prefix=WORK_PREFIX, dir=data_dir) as work:
            stage = Path(work)
            counts = _pack(stage, db_path, data_dir, created)
            with TemporaryDirectory(prefix=".backup-publish-", dir=output.parent) as pending:
                safe = Path(pending) / ("backup.age" if encrypted else "backup.zip")
                args = [flag for recipient in recipients for flag in ("-r", recipient)]
                archive = stage / "archive.zip"
                if shutil.disk_usage(output.parent).free < archive.stat().st_size:
                    raise BackupError("no_space")
                if encrypted:
                    _age([*args, str(archive.absolute())], "encrypt_failed", safe)
                else:
                    with archive.open("rb") as source, safe.open("xb") as target:
                        os.fchmod(target.fileno(), 0o600)
                        _copy_and_hash(source, target, MAX_ARCHIVE_BYTES)
                        target.flush()
                        os.fsync(target.fileno())
                archive_meta = _file_metadata(safe, MAX_ARCHIVE_BYTES)
                os.link(safe, output)
                _fsync_directory(output.parent)
    except FileExistsError:
        raise BackupError("output_exists") from None
    except sqlite3.Error as error:
        code = getattr(error, "sqlite_errorcode", 0) & 0xFF
        raise BackupError("no_space" if code == sqlite3.SQLITE_FULL else "sqlite_snapshot") from None
    except (TypeError, ValueError):
        raise BackupError("sqlite_snapshot") from None
    except OSError as error:
        raise BackupError(_error_code(error)) from None
    return BackupMetadata(created, time.monotonic() - started, counts, counts["support_files"],
                          int(archive_meta["size"]), str(archive_meta["sha256"]))


def _zip_entries(archive: zipfile.ZipFile) -> dict[str, zipfile.ZipInfo]:
    members = archive.infolist()
    if len(members) > MAX_FILES or sum(entry.file_size for entry in members) > MAX_ARCHIVE_BYTES:
        raise BackupError("archive_limit")
    entries = {}
    for entry in members:
        name = entry.filename
        if name in entries or entry.is_dir() or stat.S_ISLNK(entry.external_attr >> 16):
            raise BackupError("invalid_archive")
        if name == DB_NAME:
            limit = MAX_DB_BYTES
        elif name == MANIFEST_NAME:
            limit = MAX_MANIFEST_BYTES
        elif name.startswith(FOLDER + "/") and name == _attachment_name(Path(name).stem, name):
            limit = MAX_FILE_BYTES
        else:
            raise BackupError("invalid_archive")
        if not 0 < entry.file_size <= limit:
            raise BackupError("archive_limit")
        entries[name] = entry
    if DB_NAME not in entries or MANIFEST_NAME not in entries:
        raise BackupError("invalid_archive")
    return entries


def _unpack(zipped: Path, destination: Path, restored_path: Path | None) -> tuple[int, dict[str, int]]:
    with zipfile.ZipFile(zipped) as archive:
        entries = _zip_entries(archive)
        manifest_entry = entries.pop(MANIFEST_NAME)
        record = json.loads(archive.read(manifest_entry))
        if (not isinstance(record, dict) or type(record.get("format")) is not int or record["format"] != 1
                or type(record.get("created_at_ms")) is not int or record["created_at_ms"] <= 0
                or not isinstance(files := record.get("files"), dict) or files.keys() != entries.keys()):
            raise BackupError("invalid_manifest")
        if len(entries) > 1:
            (destination / FOLDER).mkdir(mode=0o700)
        for name, entry in entries.items():
            description = files[name]
            if (not isinstance(description, dict) or type(description.get("size")) is not int
                    or description["size"] != entry.file_size
                    or DIGEST.fullmatch(str(description.get("sha256"))) is None):
                raise BackupError("invalid_manifest")
            with archive.open(entry) as source, (destination / name).open("xb") as target:
                if _copy_and_hash(source, target, entry.file_size) != description:
                    raise BackupError("archive_checksum")
                if restored_path is not None:
                    target.flush()
                    os.fsync(target.fileno())
    db = destination / DB_NAME
    with closing(_read_only(db)) as checked:
        _check_database(checked)
        counts = _counts(checked)
        known_counts = record.get("counts")
        if (not isinstance(known_counts, dict) or any(type(value) is not int for value in known_counts.values())
                or counts != known_counts):
            raise BackupError("archive_counts")
        attachments = {}
        for file_id, stored, size in checked.execute("SELECT id, path, size FROM support_files"):
            archive_name = _attachment_name(file_id, stored)
            if stored != archive_name or archive_name in attachments:
                raise BackupError("invalid_attachment")
            attachments[archive_name] = size
        if attachments != {name: meta["size"] for name, meta in files.items() if name != DB_NAME}:
            raise BackupError("archive_counts")
    if restored_path is not None:
        with closing(sqlite3.connect(db)) as con, con:
            con.execute("PRAGMA trusted_schema = OFF")
            con.executemany("UPDATE support_files SET path = ? WHERE path = ?",
                            [(str(restored_path / name), name) for name in attachments])
    return record["created_at_ms"], counts


def _read_identities(path: Path) -> bytes:
    with path.open("rb") as stream:
        raw = stream.read(8193)
    if len(raw) > 8192:
        raise BackupError("invalid_identity")
    keys = [line.strip() for line in raw.splitlines() if line.strip() and not line.lstrip().startswith(b"#")]
    if not keys or len(keys) > 16 or any(IDENTITY.fullmatch(key) is None for key in keys):
        raise BackupError("invalid_identity")
    return b"\n".join(keys) + b"\n"


def _decrypt(encrypted: Path, key: Path, zipped: Path) -> dict[str, int | str]:
    with encrypted.open("rb") as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode):
            raise BackupError("invalid_archive")
        meta = _copy_and_hash(stream, None, MAX_ARCHIVE_BYTES)
        stream.seek(0)
        _age(["-d", "-i", str(key.absolute())], "decrypt_failed", zipped, source=stream)
        after = os.fstat(stream.fileno())
        if (before.st_size != after.st_size or before.st_ctime_ns != after.st_ctime_ns
                or before.st_mtime_ns != after.st_mtime_ns):
            raise BackupError("archive_changed")
        return meta


def _restore_cleanup_available() -> bool:
    # Не подменяем файловую блокировку эвристикой по PID или возрасту, если платформа её не поддерживает.
    return fcntl is not None and shutil.rmtree.avoids_symlink_attacks


def _remove_abandoned_restore_workdirs(parent: Path, max_age_s: float = STALE_WORKDIR_S) -> int:
    """Чистим только приватные каталоги нашего формата с маркером и свободной блокировкой."""
    if not _restore_cleanup_available():
        return 0
    removed = 0
    deadline = time.time() - max_age_s
    try:
        parent_fd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY)
    except OSError:
        return 0
    try:
        scope = os.fstat(parent_fd)
        # В чужом родителе без защиты нельзя надёжно привязать имя к проверенному каталогу.
        if scope.st_uid not in (0, os.geteuid()) or (scope.st_mode & 0o022 and not scope.st_mode & stat.S_ISVTX):
            return 0
        for name in os.listdir(parent_fd):
            if not name.startswith(RESTORE_WORK_PREFIX):
                continue
            try:
                entry = os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
                if (not stat.S_ISDIR(entry.st_mode) or entry.st_uid != os.geteuid() or entry.st_mode & 0o077
                        or entry.st_mtime > deadline):
                    continue
                work_fd = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent_fd)
                try:
                    if not os.path.samestat(os.fstat(work_fd), entry):
                        continue
                    lease_fd = os.open(RESTORE_WORK_LEASE, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=work_fd)
                    with os.fdopen(lease_fd, "rb") as lease:
                        marker = os.fstat(lease.fileno())
                        if (not stat.S_ISREG(marker.st_mode) or marker.st_uid != os.geteuid() or marker.st_mode & 0o077
                                or lease.read(len(RESTORE_WORK_MARK) + 1) != RESTORE_WORK_MARK):
                            continue
                        fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        if not os.path.samestat(os.stat(name, dir_fd=parent_fd, follow_symlinks=False), entry):
                            continue
                        shutil.rmtree(name, dir_fd=parent_fd)
                        removed += 1
                finally:
                    os.close(work_fd)
            except OSError:
                continue  # нет маркера, идёт восстановление или каталог уже исчез
    except OSError:
        pass  # уборка не должна мешать проверке самой копии
    finally:
        os.close(parent_fd)
    return removed


@contextmanager
def _restore_workdir(parent: Path):
    _remove_abandoned_restore_workdirs(parent)
    # Временный каталог убирается раньше закрытия файла блокировки.
    with ExitStack() as leases, TemporaryDirectory(prefix=RESTORE_WORK_PREFIX, dir=parent) as work:
        stage = Path(work)
        if _restore_cleanup_available():
            try:
                fd = os.open(stage / RESTORE_WORK_LEASE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                lease = leases.enter_context(os.fdopen(fd, "wb", buffering=0))
                fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
                lease.write(RESTORE_WORK_MARK)
            except OSError:
                pass  # без целой метки автоматическая очистка никогда не возьмёт этот каталог
        yield stage


def verify_restore(encrypted: Path, identity: Path | None = None, output: Path | None = None) -> BackupMetadata:
    """Проверяет и при необходимости восстанавливает в новый каталог. Не запускает приложение и не ходит в сеть."""
    started = time.monotonic()
    if output is not None and (output.exists() or output.is_symlink()):
        raise BackupError("output_exists")
    try:
        parent = output.parent if output is not None else Path(gettempdir())
        with _restore_workdir(parent) as stage:
            zipped = stage / "backup.zip"
            if identity is None:
                if encrypted.suffix.lower() != ".zip":
                    raise BackupError("identity_required")
                with encrypted.open("rb") as source, zipped.open("xb") as target:
                    before = os.fstat(source.fileno())
                    if not stat.S_ISREG(before.st_mode):
                        raise BackupError("invalid_archive")
                    os.fchmod(target.fileno(), 0o600)
                    encrypted_meta = _copy_and_hash(source, target, MAX_ARCHIVE_BYTES)
                    after = os.fstat(source.fileno())
                    if (before.st_size != after.st_size or before.st_ctime_ns != after.st_ctime_ns
                            or before.st_mtime_ns != after.st_mtime_ns):
                        raise BackupError("archive_changed")
            else:
                key = stage / "identity"
                fd = os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(fd, "wb") as stream:
                    stream.write(_read_identities(identity))
                try:
                    encrypted_meta = _decrypt(encrypted, key, zipped)
                finally:
                    key.unlink(missing_ok=True)
            restore = stage / "data"
            restore.mkdir(mode=0o700)
            created, counts = _unpack(zipped, restore, output.absolute() if output is not None else None)
            if output is not None:
                if output.exists() or output.is_symlink():
                    raise BackupError("output_exists")
                if (restore / FOLDER).is_dir():
                    _fsync_directory(restore / FOLDER)
                _fsync_directory(restore)
                restore.rename(output)
                _fsync_directory(output.parent)
    except sqlite3.Error as error:
        code = getattr(error, "sqlite_errorcode", 0) & 0xFF
        raise BackupError("no_space" if code == sqlite3.SQLITE_FULL else "invalid_archive") from None
    except (ValueError, TypeError, zipfile.BadZipFile, EOFError, RuntimeError, zlib.error):
        raise BackupError("invalid_archive") from None
    except OSError as error:
        raise BackupError(_error_code(error)) from None
    return BackupMetadata(created, time.monotonic() - started, counts, counts["support_files"],
                          int(encrypted_meta["size"]), str(encrypted_meta["sha256"]))
