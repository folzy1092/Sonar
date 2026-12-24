"""Хранение зашифрованных копий вне сервера через rclone."""

from __future__ import annotations

import hashlib
import re
import secrets
import subprocess
from datetime import UTC, datetime
from pathlib import Path
from tempfile import TemporaryDirectory

ARCHIVE_NAME = re.compile(r"sonar-backup-(\d{8}T\d{6}Z)-[0-9a-f]{12}\.zip(?:\.age)?")
REMOTE_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
VERIFIED = ".verified"
DAILY = 7
WEEKLY = 4
RCLONE_TIMEOUT = 30 * 60


# Only these locally defined labels and an integer exit status reach logs or chat.
_PHASES = {
    "config": "настройка", "copyto": "отправка", "lsf": "список",
    "deletefile": "очистка", "hashsum": "сверка",
}
_REASONS = {
    "invalid_config": "Проверь SONAR_BACKUP_REMOTE и конфигурацию rclone.",
    "rclone_missing": "rclone не найден в PATH запущенного сервера.",
    "rclone_unavailable": "Не удалось запустить rclone. Проверь права запуска и PATH.",
    "auth": "Хранилище отклонило авторизацию. Проверь учетные данные rclone.",
    "permission": "Отказано в доступе. Проверь права записи и чтения каталога.",
    "quota": "Похоже, исчерпана квота или свободное место. Проверь сервер и хранилище.",
    "network": "Ошибка связи с хранилищем. Проверь DNS и доступ сервера к нему.",
    "timeout": "Истекло время ожидания хранилища.",
    "not_visible": "Новая копия отсутствует в списке хранилища.",
    "invalid_listing": "Не удалось прочитать список файлов хранилища.",
    "unknown": "Точную причину rclone определить не удалось.",
}


def _failure_reason(stderr: bytes | None) -> str:
    # Not an output sanitizer: source text is never interpolated into a message.
    # Restrict classification to stable error phrases and HTTP status contexts.
    message = (stderr or b"")[-16384:].lower()
    if any(x in message for x in (b"quota exceeded", b"storage quota", b"storagequotaexceeded",
                                  b"insufficient storage", b"no space left on device",
                                  b"disk quota exceeded", b"storagefull")) or re.search(rb"\b(?:http(?: status)?|status(?: code)?|error)[: =]+507\b", message):
        return "quota"
    if any(x in message for x in (b"didn't find section in config file", b"config file not found",
                                  b"failed to load config", b"couldn't find backend",
                                  b"couldn't decrypt configuration", b"config file is encrypted",
                                  b"unknown remote")):
        return "invalid_config"
    if any(x in message for x in (b"invalid_grant", b"invalid_client", b"invalid_token",
                                  b"expired token", b"token has been expired", b"unauthorized",
                                  b"authentication failed", b"invalid access token")) or re.search(rb"\b(?:http(?: status)?|status(?: code)?|error)[: =]+401\b", message):
        return "auth"
    if any(x in message for x in (b"permission denied", b"access denied", b"accessdenied",
                                  b"forbidden", b"insufficient permissions", b"insufficientpermissions")) or re.search(rb"\b(?:http(?: status)?|status(?: code)?|error)[: =]+403\b", message):
        return "permission"
    if any(x in message for x in (b"i/o timeout", b"connection timed out", b"deadline exceeded",
                                  b"tls handshake timeout", b"request timeout")):
        return "timeout"
    if any(x in message for x in (b"connection refused", b"connection reset", b"no such host",
                                  b"network is unreachable", b"temporary failure in name resolution",
                                  b"certificate signed by unknown authority", b"tls: failed to verify certificate",
                                  b"no route to host")):
        return "network"
    # An unrecognized exit status alone is not proof of a particular cause.
    return "unknown"


class BackupStoreError(RuntimeError):
    """Короткая причина, пригодная для журнала и уведомления владельцу."""

    def __init__(self, message: str, *, reason: str | None = None,
                 phase: str = "", returncode: int | None = None):
        super().__init__(message)
        self.reason = reason if reason in _REASONS else None
        self.phase = phase if phase in _PHASES else ""
        self.returncode = returncode if type(returncode) is int else None

    @property
    def diagnostic(self) -> str:
        if self.reason is None:
            return ""
        phase = _PHASES.get(self.phase, "неизвестный этап")
        status = f"; код выхода rclone: {self.returncode}" if self.returncode is not None else ""
        return f"Диагностика: {phase}; {_REASONS[self.reason]}{status}"


class BackupNotVisible(BackupStoreError):
    """Отправка не подтверждена: хранилище не перечислило только что записанный объект."""


def backup_name(instant: datetime | None = None, *, encrypted: bool = True) -> str:
    if instant is not None and instant.tzinfo is None:
        raise ValueError("Для даты копии нужен часовой пояс")
    now = datetime.now(UTC) if instant is None else instant.astimezone(UTC)
    return f"sonar-backup-{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(6)}.zip" + (".age" if encrypted else "")


def _archive_time(name: str) -> datetime | None:
    match = ARCHIVE_NAME.fullmatch(name)
    if not match:
        return None
    try:
        return datetime.strptime(match[1], "%Y%m%dT%H%M%SZ").replace(tzinfo=UTC)
    except ValueError:
        return None


def _retained(archives: dict[str, datetime], verified: set[str], uploaded: str) -> set[str]:
    latest = sorted(archives, key=lambda name: (archives[name], name), reverse=True)
    keep = {uploaded, next(name for name in latest if name in verified)}
    daily = {}
    for name in latest:
        date = archives[name].date()
        if date not in daily:
            daily[date] = name
            if len(daily) == DAILY:
                break
    keep.update(daily.values())
    daily_weeks = {date.isocalendar()[:2] for date in daily}
    weekly = {}
    for name in latest:
        week = archives[name].date().isocalendar()[:2]
        if week not in daily_weeks and week not in weekly:
            weekly[week] = name
            if len(weekly) == WEEKLY:
                break
    keep.update(weekly.values())
    return keep


class BackupStore:
    def __init__(self, remote: str, config: str | Path | None = None):
        name, sep, path = remote.strip().partition(":")
        # Выделенная папка remote:path нужна, чтобы не выполнять чистку на корне хранилища.
        path = path.rstrip("/")
        if (not sep or not REMOTE_NAME.fullmatch(name) or not path or "\\" in path or path.startswith("//")
                or any(segment in ("", ".", "..") for segment in path.removeprefix("/").split("/"))
                or any(ord(char) < 32 or ord(char) == 127 for char in path) or ":" in path):
            raise BackupStoreError("Для копий укажи отдельную папку rclone remote:path",
                                   reason="invalid_config", phase="config")
        self.remote = f"{name}:{path}"
        self.config = Path(config) if config else None
        self._uploaded: str | None = None
        self.last_verified_at: float | None = None

    def _object(self, name: str) -> str:
        return f"{self.remote}/{name}"

    def _run(self, *args: str, error: str) -> bytes:
        command = ["rclone", "--retries", "2", "--low-level-retries", "2"]
        if self.config is not None:
            command.extend(["--config", str(self.config)])
        try:
            result = subprocess.run(
                [*command, *args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, timeout=RCLONE_TIMEOUT, check=True,
            )
        except subprocess.CalledProcessError as exc:
            raise BackupStoreError(error, reason=_failure_reason(exc.stderr),
                                   phase=args[0], returncode=exc.returncode) from None
        except subprocess.TimeoutExpired:
            raise BackupStoreError(error, reason="timeout", phase=args[0]) from None
        except FileNotFoundError:
            raise BackupStoreError(error, reason="rclone_missing", phase=args[0]) from None
        except (OSError, subprocess.SubprocessError):
            raise BackupStoreError(error, reason="rclone_unavailable", phase=args[0]) from None
        return result.stdout

    def upload(self, encrypted: Path) -> None:
        self._uploaded = None
        encrypted = Path(encrypted)
        if _archive_time(encrypted.name) is None or not encrypted.is_file():
            raise BackupStoreError("Не найден файл резервной копии")
        self._run(
            "copyto", "--immutable", str(encrypted.resolve()), self._object(encrypted.name),
            error="Не удалось отправить резервную копию",
        )
        self._uploaded = encrypted.name

    def prune(self, *, uploaded_name: str) -> list[str]:
        """Удаляет старые архивы только после подтверждённой отправки и проверки хотя бы одной копии."""
        if self._uploaded != uploaded_name:
            raise BackupStoreError("Чистка доступна только после успешной отправки копии")
        try:
            raw = self._run("lsf", "--files-only", "--max-depth", "1", self.remote, error="Не удалось перечислить копии")
            names = set(raw.decode("utf-8").splitlines())
        except BackupStoreError as exc:
            raise BackupNotVisible("Не удалось проверить наличие новой копии в хранилище",
                                   reason=exc.reason or "unknown", phase="lsf",
                                   returncode=exc.returncode) from None
        except UnicodeDecodeError:
            raise BackupNotVisible("Не удалось проверить наличие новой копии в хранилище",
                                   reason="invalid_listing", phase="lsf") from None
        # Never let a verified plain ZIP authorize deletion of old encrypted backups (or vice versa).
        encrypted_mode = uploaded_name.endswith(".age")
        archives = {name: date for name in names if name.endswith(".age") == encrypted_mode
                    and (date := _archive_time(name)) is not None}
        verified = {name for name in archives if name + VERIFIED in names}
        self.last_verified_at = max((archives[name].timestamp() for name in verified), default=None)
        if uploaded_name not in archives:
            raise BackupNotVisible("Хранилище не подтвердило наличие новой копии",
                                   reason="not_visible", phase="lsf")
        if not verified:
            return []
        keep = _retained(archives, verified, uploaded_name)
        deleted = []
        for name in sorted(archives.keys() - keep):
            self._run("deletefile", self._object(name), error="Не удалось удалить просроченную копию")
            deleted.append(name)
            if name in verified:
                self._run("deletefile", self._object(name + VERIFIED), error="Не удалось обновить отметки о проверке")
        return deleted

    def mark_verified(self, encrypted: Path, *, expected_sha256: str, duration_s: float | None = None) -> None:
        """Вызывать после локальной проверки восстановления того же файла."""
        encrypted = Path(encrypted)
        if _archive_time(encrypted.name) is None:
            raise BackupStoreError("Неверное имя проверенной копии")
        try:
            with encrypted.open("rb") as source:
                digest = hashlib.file_digest(source, "sha256").hexdigest()
        except OSError:
            raise BackupStoreError("Не удалось прочитать проверенную копию") from None
        if digest != expected_sha256:
            raise BackupStoreError("Файл изменился после проверки восстановления")

        result = self._run(
            "hashsum", "sha256", "--download", self._object(encrypted.name),
            error="Не удалось сверить удалённую копию",
        )
        lines = result.splitlines()
        actual = lines[0].split(maxsplit=1) if len(lines) == 1 else []
        if len(actual) != 2 or actual[0] != digest.encode("ascii"):
            raise BackupStoreError("Удалённый файл отличается от проверенной копии")
        try:
            with TemporaryDirectory(prefix="sonar-verified-") as directory:
                marker = Path(directory) / "verified"
                note = "" if duration_s is None else f"duration_s={duration_s:.2f}\n"
                marker.write_text(digest + "\n" + note, encoding="ascii")
                self._run(
                    "copyto", "--immutable", str(marker), self._object(encrypted.name + VERIFIED),
                    error="Не удалось сохранить отметку о проверке",
                )
        except OSError:
            raise BackupStoreError("Не удалось создать отметку о проверке") from None
