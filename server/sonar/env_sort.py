"""Conservative startup ordering of the hosting dotenv file; never report values."""
from __future__ import annotations

import io
import os
import re
import stat
import tempfile
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path

from dotenv.parser import parse_stream

GROUPS = (
    ("Бот и группы", ("SONAR_BOT_TOKEN", "SONAR_OWNER_TG_ID", "SONAR_LOG_CHAT_ID", "SUPPORT_GROUP_ID",
                     "SONAR_DEEP_CHAT_ID", "SONAR_CHANNEL", "SONAR_CHAT_URL", "SONAR_DEV_USERS")),
    ("Сервер и сайт", ("SONAR_PUBLIC_URL", "SONAR_SITE_URL", "PORT", "SERVER_PORT", "SONAR_HTTP_HOST",
                      "SONAR_DATA_DIR", "SONAR_SITE_DIR", "SONAR_FERNET_KEY", "SONAR_TRUSTED_PROXIES",
                      "SONAR_SUPPORT_FILES_MAX_GB", "SONAR_DISK_QUOTA_MB")),
    ("Резервные копии", ("SONAR_BACKUP_REMOTE", "SONAR_BACKUP_ENCRYPTION", "SONAR_BACKUP_RECIPIENTS", "SONAR_BACKUP_RCLONE_CONFIG", "age", "rclone")),
    ("Оплата", ("PAYMENTS_ENABLED", "PLATEGA_MERCHANT_ID", "PLATEGA_SECRET", "PLATEGA_BASE_URL", "PLATEGA_METHODS",
                 "PLATEGA_SBP_BUYER_FEE_PERCENT",
                 "SONAR_TEST_TOPUP_ENABLED", "SONAR_PROMOTIONS_ENABLED", "SONAR_PROMO_METHOD_MINIMUMS")),
    ("Сборки и обновления", ("SONAR_REPO", "SONAR_BRANCH", "GITHUB_TOKEN", "SONAR_CI_TOKEN",
                              "SONAR_UPDATE_CI_PUBLIC_KEYS", "SONAR_UPDATE_DECISION_KEY_FILE", "SONAR_ROLLOUT_GUARD")),
    ("Админка", ("SONAR_ADMIN_HOST", "SONAR_ADMIN_PATH", "SONAR_ADMIN_ACCESS_TEAM", "SONAR_ADMIN_ACCESS_AUD", "SONAR_ADMIN_TZ")),
    ("Мониторинг", ("SONAR_MONITOR_ENABLED", "SONAR_LAUNCH_TELEMETRY_ENABLED", "SONAR_LAUNCH_TELEMETRY_HMAC_KEY")),
    ("Музыкальные сервисы", ("SONAR_YOUTUBE_API_KEY", "SONAR_GROQ_KEY", "SONAR_CHECK_YM", "YANDEX_TOKEN")),
)
HEADER = "# Sonar: группы переменных (автоматическая сортировка)"
GROUP_PREFIX = "# ── Sonar · "
MAX_BYTES = 1024 * 1024
ASSIGNMENT = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=")
BY_NAME = {name: title for title, names in GROUPS for name in names}


def group_name(name: str) -> str:
    return BY_NAME.get(name, "Прочее")


@dataclass(frozen=True)
class Result:
    status: str
    count: int = 0
    groups: int = 0

    def message(self) -> str:
        if self.status in ("changed", "sorted"):
            prefix = ".env упорядочен" if self.status == "changed" else ".env уже упорядочен"
            backup = "; защищенная копия .env.sonar-sort.bak" if self.status == "changed" else ""
            return f"{prefix}: {self.count} строк в {self.groups} группах{backup}. Значения не менялись."
        return {
            "missing": ".env отсутствует; используются переменные панели хостинга. Панель не изменена.",
            "local": "Сортировка файла выполняется только при размещении на хостинге.",
            "empty": ".env пуст или содержит только комментарии. Файл не менялся.",
            "unsupported": ".env содержит сложный синтаксис или слишком большой. Файл не менялся.",
            "conflict": ".env изменился параллельно либо небезопасен для записи. Сортировка отменена.",
            "error": "Не удалось упорядочить .env. Значения не выводятся.",
        }.get(self.status, "Сортировка .env не выполнена.")


def _parsed(text: str):
    """The two real loaders use different rules; compare parsed values per key."""
    result = defaultdict(list)
    for binding in parse_stream(io.StringIO(text)):
        if binding.error or (binding.key is not None and binding.value is None):
            raise ValueError
        if binding.key is not None:
            result[binding.key].append(binding.value)
    return dict(result)


def _sort(text: str) -> tuple[str, int, int]:
    # Only single-line KEY=VALUE is compatible with deploy/sync.py's loader.
    # Expansion can be order-dependent. Never attempt to reorder it.
    parsed = _parsed(text)
    records = defaultdict(list)
    pending = []
    generated = {HEADER, *(GROUP_PREFIX + title for title, _ in GROUPS), GROUP_PREFIX + "Прочее"}
    raw_by_name = defaultdict(list)
    for line in text.split("\n"):
        if not line.strip():
            continue
        if line.lstrip().startswith("#"):
            if line not in generated:
                pending.append(line)
            continue
        match = ASSIGNMENT.match(line)
        if not match or "${" in line:
            raise ValueError
        # Verify that this exact physical line represents one complete assignment.
        key = match.group(1)
        one = _parsed(line)
        if set(one) != {key} or len(one[key]) != 1:
            raise ValueError
        records[key].append([*pending, line])
        raw_by_name[key].append(one[key][0])
        pending = []
    if dict(raw_by_name) != parsed:
        raise ValueError
    if not records:
        return text, 0, 0
    parts = [HEADER, ""]
    groups = 0
    for title, names in (*GROUPS, ("Прочее", tuple(sorted(set(records) - BY_NAME.keys())))):
        lines = [line for name in names for block in records.get(name, ()) for line in block]
        if lines:
            parts.extend((GROUP_PREFIX + title, *lines, ""))
            groups += 1
    if pending:
        parts.extend(pending)
    output = "\n".join(parts).rstrip("\n") + "\n"
    if _parsed(output) != parsed:
        raise ValueError
    return output, sum(map(len, records.values())), groups


def _signature(info):
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def _safe_existing(path: Path) -> bool:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return True
    return stat.S_ISREG(info.st_mode) and info.st_uid == os.getuid() and info.st_nlink == 1


def _private_temp(directory: Path, data: bytes) -> Path:
    fd, name = tempfile.mkstemp(prefix=".env.sonar-sort.", dir=directory)
    try:
        with os.fdopen(fd, "wb") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        return Path(name)
    except BaseException:
        Path(name).unlink(missing_ok=True)
        raise


def sort_file(path: Path) -> Result:
    """Atomically replace one owned ordinary file after parsing; no value leaves this function."""
    temp = backup_temp = None
    try:
        if not hasattr(os, "O_NOFOLLOW") or not hasattr(os, "getuid"):
            return Result("unsupported")
        if not _safe_existing(path):
            return Result("conflict")
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as file:
            info = os.fstat(file.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                    or info.st_nlink != 1 or info.st_size > MAX_BYTES):
                return Result("unsupported")
            old = file.read(MAX_BYTES + 1)
        if len(old) > MAX_BYTES or b"\0" in old:
            return Result("unsupported")
        bom = old.startswith(b"\xef\xbb\xbf")
        decoded = old.decode("utf-8-sig")
        windows = "\r\n" in decoded
        text = decoded.replace("\r\n", "\n")
        if "\r" in text or (windows and "\n" in decoded.replace("\r\n", "")):
            return Result("unsupported")
        new, count, groups = _sort(text)
        if not count:
            return Result("empty")
        if windows:
            new = new.replace("\n", "\r\n")
        encoded = new.encode("utf-8-sig" if bom else "utf-8")
        if encoded == old:
            return Result("sorted", count, groups)
        backup = path.with_name(path.name + ".sonar-sort.bak")
        if not _safe_existing(backup):
            return Result("conflict")
        temp = _private_temp(path.parent, encoded)
        backup_temp = _private_temp(path.parent, old)
        if _signature(path.lstat()) != _signature(info):
            return Result("conflict")
        os.replace(backup_temp, backup)
        backup_temp = None
        if _signature(path.lstat()) != _signature(info):
            return Result("conflict")
        os.replace(temp, path)
        temp = None
        return Result("changed", count, groups)
    except FileNotFoundError:
        return Result("missing" if temp is None and backup_temp is None else "conflict")
    except (UnicodeError, ValueError):
        return Result("unsupported")
    except OSError:
        return Result("error")
    finally:
        for temporary in (temp, backup_temp):
            if temporary is not None:
                try:
                    temporary.unlink(missing_ok=True)
                except OSError:
                    pass


def sort_host_file() -> Result:
    home = os.environ.get("SONAR_HOME", "").strip()
    # sync.py reads HOME/.env. Never export the inherited process environment
    # (it contains unrelated runner credentials) into a new dotenv file.
    return sort_file(Path(home) / ".env") if home else Result("local")
