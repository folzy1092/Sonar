"""Настройки из окружения (server/.env, пример — server/env.example)."""
from __future__ import annotations

import logging
import os
import re
from dataclasses import dataclass, field
from pathlib import Path

from dotenv import load_dotenv

from .admin.access import normalize_team

log = logging.getLogger("sonar.config")

SERVER_DIR = Path(__file__).resolve().parent.parent
REPO_DIR = SERVER_DIR.parent
# Тема «Data» лог-группы владельца (t.me/c/2276939424/32139) — общая для бэкапов всех его ботов.
# Группа-форум поддержки (BOT.md §2.10) — не секрет, поэтому значение по умолчанию.
SUPPORT_GROUP_ID = -1003910646265
LOG_CHAT_ID = -1002276939424
# Уже существующая тема Data; не создавать дубли и не отправлять в General.
BACKUP_DATA_TOPIC_ID = 32139


def _int(name: str) -> int | None:
    v = os.getenv(name, "").strip()
    return int(v) if v else None


@dataclass
class Settings:
    bot_token: str = ""
    owner_tg_id: int | None = None
    fernet_key: str = ""
    public_url: str = ""
    site_url: str = "https://try-sonar.ru"
    download_url: str = "https://try-sonar.ru/downloads/release/Sonar-setup.exe"
    # файлы отдаёт сервер (выпущенная в админке сборка), пока сборок нет — 302 на релизы GitHub
    # канал новостей и обновлений — посты с кнопками от имени бота (бот — админ канала)
    channel: str = "@SonarUpdates"
    download_url_ios: str = "https://try-sonar.ru/downloads/release/Sonar.ipa"
    download_url_android: str = ""  # пусто — адрес выпущенного APK на site_url
    # ссылка на группу «Sonar Chat»: кнопка «+ Чат» и подвал постов канала (BOT.md §2.6д); пусто — их нет
    chat_url: str | None = None
    support_group_id: int | None = None
    # общий предел папки вложений обращений с сайта (data_dir/support_files), байт; SONAR_SUPPORT_FILES_MAX_GB
    support_files_max_bytes: int = 10 * 1024 ** 3
    log_chat_id: int | None = None
    backup_remote: str = ""
    backup_recipients: tuple[str, ...] = ()
    backup_encryption: bool = True
    backup_rclone_config: Path | None = None
    monitor_enabled: bool = True
    launch_telemetry_enabled: bool = False
    launch_telemetry_hmac_key: str = field(default="", repr=False)
    # Сторож выпуска (rollout_guard.py): off — не считает, warn — только предупреждения, auto — сам ставит паузу сборки.
    rollout_guard_mode: str = "warn"
    port: int = 8080
    # Админка прячется: свой поддомен и секретный путь (SONAR_ADMIN_HOST, SONAR_ADMIN_PATH). Умолчания — для тестов,
    # что собирают Settings руками (путь «admin», любой хост); `load()` без обоих значений админку выключает (путь "").
    admin_path: str = "admin"
    admin_host: str = ""
    # Cloudflare Access: домен команды и Application Audience tag. Заданы — на хосте админки сервер сам проверяет
    # подпись `Cf-Access-Jwt-Assertion` (admin/access.py). Пусты (тесты, локально) — проверки нет.
    admin_access_team: str = ""
    admin_access_aud: str = ""
    # Правятся в админке без деплоя (admin/prefs.py, kv `setting:*`), здесь — умолчания до первого чтения базы.
    registration_open: bool = True
    maintenance: bool = False
    maintenance_text: str = ""
    yandex_enabled: bool = True
    bot_notice: str = ""
    data_dir: Path = field(default_factory=lambda: SERVER_DIR / "data")
    # Оплата Sonar Deep (payments.py): включается только PAYMENTS_ENABLED=1 и обоими ключами Platega из кабинета.
    payments_enabled: bool = False
    promotions_enabled: bool = False
    promo_method_minimums: dict[int, int] = field(default_factory=dict)
    platega_sbp_buyer_fee_percent: str = '0'  # 1: verify SBP payer total BEFORE returning checkout URL
    test_topup_enabled: bool = False
    platega_env_path: Path | None = field(default=None, repr=False)
    platega_merchant_id: str = ""
    platega_secret: str = ""
    platega_base_url: str = "https://api.payplatform.cc"
    platega_methods: tuple[int, ...] = (2, 13)   # СБП, крипта — что открыто магазину
    # Закрытая группа подписчиков в Telegram: бот — её админ (выдаёт ссылки-заявки, одобряет своих и выгоняет по окончании Deep).
    deep_chat_id: int | None = None

    @property
    def backup_local(self) -> bool:
        return self.backup_remote == "local"

    @property
    def backup_directory(self) -> Path:
        return self.data_dir / ".sonar-backups"

    @property
    def backup_missing(self) -> list[str]:
        missing = []
        if not self.backup_remote:
            missing.append("SONAR_BACKUP_REMOTE")
        if self.backup_encryption and not self.backup_recipients:
            missing.append("SONAR_BACKUP_RECIPIENTS")
        return missing

    @property
    def db_path(self) -> Path:
        return self.data_dir / "sonar.db"


ROLLOUT_GUARD_MODES = ("off", "warn", "auto")


def _rollout_guard_mode(raw: str) -> str:
    """SONAR_ROLLOUT_GUARD: пусто — warn; неизвестное значение тоже warn (не выключаем сторож и не включаем паузу по опечатке)."""
    value = raw.strip().lower()
    if not value:
        return "warn"
    if value not in ROLLOUT_GUARD_MODES:
        log.warning("SONAR_ROLLOUT_GUARD: неизвестный режим, взят warn (допустимо: %s)", ", ".join(ROLLOUT_GUARD_MODES))
        return "warn"
    return value


def load(env_file: Path | None = None, *, startup_report: bool = False) -> Settings:
    load_dotenv(env_file or SERVER_DIR / ".env")
    s = Settings(
        bot_token=os.getenv("SONAR_BOT_TOKEN", "").strip(),
        owner_tg_id=_int("SONAR_OWNER_TG_ID"),
        fernet_key=os.getenv("SONAR_FERNET_KEY", "").strip(),
        public_url=os.getenv("SONAR_PUBLIC_URL", "").strip().rstrip("/"),
        support_group_id=_int("SUPPORT_GROUP_ID") or SUPPORT_GROUP_ID,
        log_chat_id=_int("SONAR_LOG_CHAT_ID") or LOG_CHAT_ID,
        backup_remote=os.getenv("SONAR_BACKUP_REMOTE", "").strip(),
        backup_encryption=os.getenv("SONAR_BACKUP_ENCRYPTION", "1").strip() != "0",
        backup_recipients=tuple(value.strip() for value in os.getenv("SONAR_BACKUP_RECIPIENTS", "").split(",") if value.strip()),
        monitor_enabled=os.getenv("SONAR_MONITOR_ENABLED", "1").strip() != "0",
        launch_telemetry_enabled=os.getenv("SONAR_LAUNCH_TELEMETRY_ENABLED", "").strip() == "1",
        launch_telemetry_hmac_key=os.getenv("SONAR_LAUNCH_TELEMETRY_HMAC_KEY", "").strip(),
        rollout_guard_mode=_rollout_guard_mode(os.getenv("SONAR_ROLLOUT_GUARD", "")),
        port=_int("PORT") or 8080,
    )
    _payments(s)
    if s.payments_enabled:
        s.platega_env_path = Path(os.environ["SONAR_HOME"]) / ".env" if os.getenv("SONAR_HOME") else (env_file or SERVER_DIR / ".env")
    if backup_config := os.getenv("SONAR_BACKUP_RCLONE_CONFIG", "").strip():
        s.backup_rclone_config = Path(backup_config)
    s.admin_host, s.admin_path, s.admin_access_team, s.admin_access_aud = _admin_hidden(s.public_url, warn=not startup_report)
    s.deep_chat_id = _int("SONAR_DEEP_CHAT_ID")
    if os.getenv("SONAR_DATA_DIR"):
        s.data_dir = Path(os.environ["SONAR_DATA_DIR"])
    if os.getenv("SONAR_CHANNEL"):
        s.channel = os.environ["SONAR_CHANNEL"].strip()
    s.support_files_max_bytes = _support_files_cap(s.support_files_max_bytes)
    s.chat_url = os.getenv("SONAR_CHAT_URL", "").strip() or None
    if os.getenv("SONAR_SITE_URL"):
        s.site_url = os.environ["SONAR_SITE_URL"].rstrip("/")
    s.data_dir.mkdir(parents=True, exist_ok=True)
    if not s.fernet_key:
        # Локальный запуск без ключа: создаём свой и храним рядом с базой (на сервере — только env).
        key_file = s.data_dir / "fernet.key"
        if not key_file.exists():
            from cryptography.fernet import Fernet
            key_file.write_text(Fernet.generate_key().decode())
        s.fernet_key = key_file.read_text().strip()
    return s


ADMIN_PATH_MIN = 16
_ADMIN_PATH_RE = re.compile(r"^[A-Za-z0-9_-]+$")
_ADMIN_HOST_RE = re.compile(r"^[a-z0-9.-]+$")


def _bare_host(raw: str) -> str:
    """Хост из значения вида `k7.try-sonar.ru`, `https://k7.try-sonar.ru:8443/путь`: без схемы, пути и порта."""
    host = raw.strip().lower().removeprefix("https://").removeprefix("http://")
    return host.split("/")[0].split("?")[0].split(":")[0]


def _is_public_host(host: str, public_url: str) -> bool:
    """Хост админки совпал с основным (или его www.): тогда админка закрыла бы весь сайт и API."""
    public = _bare_host(public_url)
    return bool(public) and host.removeprefix("www.") == public.removeprefix("www.")


def _admin_hidden(public_url: str = "", *, warn: bool = True) -> tuple[str, str, str, str]:
    """(хост, путь, команда Access, aud) админки из SONAR_ADMIN_*. Нужны хост, путь и обе настройки Cloudflare Access —
    иначе админка выключена (путь ""): без проверки подписи Access обходится запросом прямо на IP хостинга. Само значение
    пути в журнал не пишем."""
    host = _bare_host(os.getenv("SONAR_ADMIN_HOST", ""))
    path = os.getenv("SONAR_ADMIN_PATH", "").strip()
    if not _ADMIN_HOST_RE.match(host) or "." not in host:
        if warn:
            log.warning("админка выключена: SONAR_ADMIN_HOST не задан или не похож на хост")
        return "", "", "", ""
    if _is_public_host(host, public_url):
        if warn:
            log.warning("админка выключена: SONAR_ADMIN_HOST совпадает с основным доменом — сайт и API стали бы 404")
        return "", "", "", ""
    if len(path) < ADMIN_PATH_MIN or not _ADMIN_PATH_RE.match(path):
        if warn:
            log.warning("админка выключена: SONAR_ADMIN_PATH не задан или короче %d символов", ADMIN_PATH_MIN)
        return host, "", "", ""
    team = normalize_team(os.getenv("SONAR_ADMIN_ACCESS_TEAM", ""))
    aud = os.getenv("SONAR_ADMIN_ACCESS_AUD", "").strip()
    if not team or not aud:
        if warn:
            log.warning("админка выключена: не заданы SONAR_ADMIN_ACCESS_TEAM / SONAR_ADMIN_ACCESS_AUD")
        return host, "", "", ""
    return host, path, team, aud


def _support_files_cap(default: int) -> int:
    """SONAR_SUPPORT_FILES_MAX_GB — число гигабайт (можно дробное); пусто или мусор — значение по умолчанию."""
    try:
        gb = float(os.getenv("SONAR_SUPPORT_FILES_MAX_GB", "").replace(",", ".") or 0)
    except ValueError:
        return default
    return int(gb * 1024 ** 3) if gb > 0 else default


def parse_promo_method_minimums(text: str) -> dict[int, int]:
    """Merchant-confirmed RUB minimums by method. Any invalid or duplicate entry rejects the whole list."""
    limits = {}
    for value in text.strip().split(','):
        match = re.fullmatch(r'\s*(2|3|11|12|13|14):([1-9][0-9]{0,4})\s*', value)
        if not match or int(match[2]) > 10_000 or int(match[1]) in limits:
            return {}
        limits[int(match[1])] = int(match[2])
    return limits


def _payments(s: Settings) -> None:
    """Без ключей оплата не включается, даже если PAYMENTS_ENABLED=1: кнопка на сайте иначе вела бы в ошибку."""
    limits = parse_promo_method_minimums(os.getenv('SONAR_PROMO_METHOD_MINIMUMS', ''))
    s.promo_method_minimums = limits
    s.promotions_enabled = os.getenv('SONAR_PROMOTIONS_ENABLED', '').strip() == '1' and bool(limits)
    s.platega_sbp_buyer_fee_percent = os.getenv("PLATEGA_SBP_BUYER_FEE_PERCENT", "").strip() or "0"
    s.test_topup_enabled = os.getenv("SONAR_TEST_TOPUP_ENABLED", "").strip() == "1"
    s.platega_merchant_id = os.getenv("PLATEGA_MERCHANT_ID", "").strip()
    s.platega_secret = os.getenv("PLATEGA_SECRET", "").strip()
    if os.getenv("PLATEGA_BASE_URL", "").strip():
        s.platega_base_url = os.environ["PLATEGA_BASE_URL"].strip().rstrip("/")
    methods = [m.strip() for m in os.getenv("PLATEGA_METHODS", "").split(",") if m.strip()]
    if methods and all(m.isdigit() for m in methods):
        s.platega_methods = tuple(int(m) for m in methods)
    s.payments_enabled = (os.getenv("PAYMENTS_ENABLED", "").strip() == "1"
                          and bool(s.platega_merchant_id and s.platega_secret))
