"""One private startup report about effective environment; never renders a raw value."""
from __future__ import annotations

import asyncio
import base64
import binascii
import logging
import os
import re
import shutil
import subprocess
import stat
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

from aiogram.utils.token import TokenValidationError, validate_token
from cryptography.fernet import Fernet

from . import ci_token, config, env_sort
from .admin.access import normalize_team
from .backup_archive import RECIPIENT
from .backup_store import BackupStore, BackupStoreError
from .payments import METHODS

log = logging.getLogger("sonar.config")
SEND_TIMEOUT_S = 5
DECISION_KEY_FILE_MAX = 16 * 1024
RCLONE_CONFIG_CHECK_TIMEOUT_S = 2


@dataclass(frozen=True)
class Finding:
    name: str
    state: str
    impact: str
    critical: bool = False

    def line(self) -> str:
        severity = "критично, " if self.critical else ""
        return f"{self.name}: {severity}{self.state}. {self.impact}"


def _value(name: str) -> str:
    return os.environ.get(name, "").strip()


def _integer(text: str, *, lo: int, hi: int) -> bool:
    try:
        return bool(re.fullmatch(r"[+-]?[0-9]{1,20}", text)) and lo <= int(text) <= hi
    except ValueError:
        return False


def _bot_token(text: str) -> bool:
    try:
        return validate_token(text)
    except TokenValidationError:
        return False


def _https(text: str) -> bool:
    try:
        url = urlsplit(text)
        return bool(url.scheme == "https" and url.hostname and not url.username and not url.password
                    and not any(ch.isspace() for ch in text) and not url.query and not url.fragment)
    except ValueError:
        return False


def _fernet(text: str) -> bool:
    try:
        Fernet(text.encode("ascii"))
        return True
    except (ValueError, UnicodeError):
        return False


def _remote(text: str) -> bool:
    if text == "local":
        return True
    try:
        BackupStore(text)
        return True
    except BackupStoreError:
        return False


def _recipients(text: str) -> bool:
    recipients = [part.strip() for part in text.split(",") if part.strip()]
    return bool(1 <= len(recipients) <= 16 and all(RECIPIENT.fullmatch(part) for part in recipients))


def _backup_prerequisites(impact: str) -> list[Finding]:
    """Local only: check installed programs and remote registration, never access backup storage."""
    remote = _value("SONAR_BACKUP_REMOTE")
    recipients = _value("SONAR_BACKUP_RECIPIENTS")
    encrypted = _value("SONAR_BACKUP_ENCRYPTION") != "0"
    if not remote or not _remote(remote) or (encrypted and not _recipients(recipients)):
        return []  # the environment checks explain the primary configuration errors
    issues = []
    if encrypted and not shutil.which("age"):
        issues.append(Finding("age", "не установлен или отсутствует в PATH", impact))
    if remote == "local":
        return issues
    rclone = shutil.which("rclone")
    if not rclone:
        issues.append(Finding("rclone", "не установлен или отсутствует в PATH", impact))
        return issues
    config_path = _value("SONAR_BACKUP_RCLONE_CONFIG")
    if config_path and not _file(config_path):
        return issues  # already reported by the environment check
    args = [rclone]
    if config_path:
        args += ["--config", config_path]
    try:
        result = subprocess.run(
            [*args, "--ask-password=false", "listremotes"], stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            timeout=RCLONE_CONFIG_CHECK_TIMEOUT_S, check=False,
        )
        if result.returncode:
            raise OSError("rclone config check failed")
    except (OSError, subprocess.SubprocessError):
        issues.append(Finding("SONAR_BACKUP_REMOTE", "не удалось прочитать список rclone",
                              "Проверь конфигурацию rclone. " + impact))
    else:
        expected = remote.partition(":")[0].encode("ascii") + b":"
        if expected not in result.stdout.splitlines():
            issues.append(Finding("SONAR_BACKUP_REMOTE", "указанное хранилище не найдено в rclone",
                                  "Настрой remote в rclone. " + impact))
    return issues


def _methods(text: str) -> bool:
    parts = [part.strip() for part in text.split(",") if part.strip()]
    return bool(parts) and all(part in {str(method) for method in METHODS} for part in parts)


def _file(text: str) -> bool:
    try:
        return Path(text).is_file() and os.access(text, os.R_OK)
    except (OSError, ValueError):
        return False


def _data_dir(text: str) -> bool:
    if "\0" in text:
        return False
    try:
        # A fresh data directory is allowed when mkdir can use its existing parent.
        path = Path(text).absolute()
        while not path.exists() and path.parent != path:
            if path.is_symlink():
                return False
            path = path.parent
        return path.is_dir() and os.access(path, os.R_OK | os.W_OK | os.X_OK)
    except (OSError, ValueError):
        return False


def _decision_key_file(text: str) -> bool:
    # Metadata only: do not follow a final symlink, open a FIFO/device, parse
    # credentials, or warm the actual signer cache as a startup side effect.
    try:
        info = Path(text).lstat()
        return (stat.S_ISREG(info.st_mode) and 0 < info.st_size <= DECISION_KEY_FILE_MAX
                and os.access(text, os.R_OK, follow_symlinks=False))
    except (OSError, ValueError, NotImplementedError):
        return False


def _ci_key_list(text: str) -> bool:
    if len(text) > 16 * 1024:
        return False
    for part in text.split(","):
        token = part.strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{43}", token):
            return False
        try:
            raw = base64.urlsafe_b64decode(token + "=")
        except (ValueError, binascii.Error):
            return False
        if base64.urlsafe_b64encode(raw).decode().rstrip("=") != token:
            return False
    return True


def inspect() -> tuple[Finding, ...]:
    """Run after dotenv load. The optional report must never block normal startup."""
    try:
        return _inspect()
    except Exception:  # noqa: BLE001 — no raw exception; diagnostics cannot prevent startup
        return (Finding("Диагностика окружения", "не завершилась", "Проверь настройки запуска вручную"),)


def _inspect() -> tuple[Finding, ...]:
    issues: list[Finding] = []

    def check(name, impact, validator=bool, *, required=True, critical=False):
        text = _value(name)
        if not text and required:
            issues.append(Finding(name, "не задано", impact, critical))
        elif text and not validator(text):
            issues.append(Finding(name, "неверный формат или недоступно", impact, critical))

    check("SONAR_BOT_TOKEN", "Бот и сервер не запустятся", _bot_token, critical=True)
    check("SONAR_OWNER_TG_ID", "Недоступны команды владельца в боте",
          lambda value: _integer(value, lo=1, hi=2**63 - 1))
    check("PORT", "HTTP может не запуститься", lambda value: _integer(value, lo=1, hi=65535), required=False)
    check("SONAR_DATA_DIR", "Не удастся открыть базу данных и хранилище Sonar", _data_dir, required=False, critical=True)
    hosted = bool(_value("SONAR_HOME") or _value("SONAR_PUBLIC_URL"))
    check("SONAR_PUBLIC_URL", "Внешние ссылки бота и проверка публичного адреса могут не работать", _https, required=hosted)
    check("SONAR_FERNET_KEY", "Используется ключ в каталоге данных или недоступна расшифровка токенов сервисов",
          _fernet, required=hosted)
    check("SONAR_LOG_CHAT_ID", "Неверно задано переопределение лог-группы оператора",
          lambda value: _integer(value, lo=-(2**63), hi=-1), required=False)
    check("SUPPORT_GROUP_ID", "Обращения пользователей и журнал оплат могут быть недоступны",
          lambda value: _integer(value, lo=-(2**63), hi=-1), required=False)
    check("SONAR_DEEP_CHAT_ID", "Бот не сможет управлять группой подписчиков",
          lambda value: _integer(value, lo=-(2**63), hi=-1), required=False)
    ci_raw = os.environ.get("SONAR_CI_TOKEN", "")
    if hosted or ci_raw.strip():
        if reason := ci_token.issue(ci_raw):
            issues.append(Finding("SONAR_CI_TOKEN", reason,
                                  "Сервер не примет объявления сборок. Проверь эффективную переменную хостинга и секрет GitHub"))

    admin_names = ("SONAR_ADMIN_HOST", "SONAR_ADMIN_PATH", "SONAR_ADMIN_ACCESS_TEAM", "SONAR_ADMIN_ACCESS_AUD")
    if hosted or any(_value(name) for name in admin_names):
        def admin_host(text: str) -> bool:
            host = config._bare_host(text)
            return bool(config._ADMIN_HOST_RE.fullmatch(host) and "." in host
                        and not config._is_public_host(host, _value("SONAR_PUBLIC_URL")))
        impact = "Скрытая админка выключена"
        check(admin_names[0], impact, admin_host)
        check(admin_names[1], impact, lambda text: len(text) >= config.ADMIN_PATH_MIN and bool(config._ADMIN_PATH_RE.fullmatch(text)))
        check(admin_names[2], impact, normalize_team)
        check(admin_names[3], impact)

    payments_required = _value("PAYMENTS_ENABLED") == "1"
    def toggle(name: str, impact: str) -> None:
        check(name, impact, lambda text: text in ("0", "1"), required=False)

    toggle("PAYMENTS_ENABLED", "Прием новых платежей Sonar Deep и тестовое пополнение выключены")
    toggle("SONAR_PROMOTIONS_ENABLED", "Покупка с промокодом выключена")
    toggle("SONAR_TEST_TOPUP_ENABLED", "Тестовое пополнение выключено")
    toggle("SONAR_LAUNCH_TELEMETRY_ENABLED", "Наблюдения за запусками не будут приниматься")
    toggle("SONAR_MONITOR_ENABLED", "Используется режим мониторинга по умолчанию")
    if payments_required:
        for name in ("PLATEGA_MERCHANT_ID", "PLATEGA_SECRET"):
            check(name, "Прием новых платежей Sonar Deep не включится",
                  lambda value: not any(ch.isspace() for ch in value))
        check("PLATEGA_BASE_URL", "Запросы к кассе могут не работать", _https, required=False)
        check("PLATEGA_METHODS", "Выбор способа оплаты может не работать", _methods, required=False)
        methods = _value("PLATEGA_METHODS")
        if not methods or "2" in {part.strip() for part in methods.split(",")}:
            check("PLATEGA_SBP_BUYER_FEE_PERCENT", "СБП не сможет выдать проверенную ссылку на оплату",
                  lambda value: value in ("0", "1"), required=False)
    if _value("SONAR_TEST_TOPUP_ENABLED") == "1":
        if _value("PAYMENTS_ENABLED") in ("", "0"):
            issues.append(Finding("PAYMENTS_ENABLED", "не включено", "Тестовое пополнение недоступно"))
        methods = _value("PLATEGA_METHODS")
        if methods and _methods(methods) and "2" not in {part.strip() for part in methods.split(",")}:
            issues.append(Finding("PLATEGA_METHODS", "СБП не выбрана", "Тестовое пополнение недоступно"))

    if _value("SONAR_PROMOTIONS_ENABLED") == "1":
        promo_impact = "Покупка подписки с промокодом недоступна"
        floors_name = "SONAR_PROMO_METHOD_MINIMUMS"
        floors = config.parse_promo_method_minimums(_value(floors_name))
        if not floors:
            issues.append(Finding(floors_name, "неверный формат" if _value(floors_name) else "не задано",
                                  "Укажи подтвержденные кассой минимумы по способам. " + promo_impact))
        # Base checkout diagnostics above already name the unavailable dependency. Keep the report value-free.
        if not payments_required:
            name = "PAYMENTS_ENABLED"
            if not any(item.name == name for item in issues):
                issues.append(Finding(name, "не включено", promo_impact))
            else:
                issues.append(Finding("SONAR_PROMOTIONS_ENABLED", "обычная оплата не включена", promo_impact))
        elif any(item.name in ("PLATEGA_MERCHANT_ID", "PLATEGA_SECRET", "PLATEGA_BASE_URL", "PLATEGA_METHODS")
                 for item in issues):
            issues.append(Finding("SONAR_PROMOTIONS_ENABLED", "не настроена обычная оплата", promo_impact))
        elif floors:
            methods = _value("PLATEGA_METHODS")
            available = ({int(raw.strip()) for raw in methods.split(",") if raw.strip()} if methods
                         else set(config.Settings().platega_methods))
            if not available.intersection(floors):
                issues.append(Finding(floors_name, "нет совпадения с разрешенными способами оплаты", promo_impact))

    backup_impact = "Автоматические резервные копии не будут отправляться"
    check("SONAR_BACKUP_REMOTE", "Нужен local или remote:path. " + backup_impact, _remote)
    local_backup = _value("SONAR_BACKUP_REMOTE") == "local"
    mode = _value("SONAR_BACKUP_ENCRYPTION")
    if mode == "0":
        # Explicit local plain-ZIP mode is an intentional operator choice, not
        # a startup failure. External unencrypted storage still warrants a warning.
        if not local_backup:
            issues.append(Finding("SONAR_BACKUP_ENCRYPTION", "шифрование отключено",
                                  "ZIP содержит личные данные; хранилище должно быть закрытым."))
    else:
        check("SONAR_BACKUP_ENCRYPTION", "Допустимы 1 и 0; используется шифрование.",
              lambda text: text in ("0", "1"), required=False)
        check("SONAR_BACKUP_RECIPIENTS", "Нужен открытый ключ X25519 формата age1. " + backup_impact, _recipients)
    if not local_backup:
        check("SONAR_BACKUP_RCLONE_CONFIG", backup_impact, _file, required=False)
    issues.extend(_backup_prerequisites(backup_impact))

    ci = "SONAR_UPDATE_CI_PUBLIC_KEYS"
    decision = "SONAR_UPDATE_DECISION_KEY_FILE"
    ci_impact = "Не проверяются подписанные пакеты CI для ленты обновлений"
    decision_impact = "Не выдаются решения об обновлении и удаленные флаги функций"
    if hosted or _value(ci) or _value(decision):
        check(ci, ci_impact, _ci_key_list)
        check(decision, decision_impact, _decision_key_file)

    if _value("SONAR_LAUNCH_TELEMETRY_ENABLED") == "1":
        check("SONAR_LAUNCH_TELEMETRY_HMAC_KEY", "Наблюдения за запусками не будут приниматься",
              lambda text: len(text.encode("utf-8")) >= 32)
    return tuple(issues)


def inspect_promo_payment_policy(con, settings, existing: tuple[Finding, ...]) -> tuple[Finding, ...]:
    """Environment may be valid while the owner disabled checkout or all applicable methods in the panel."""
    if (not settings.promotions_enabled or not settings.payments_enabled
            or any(item.name in ("SONAR_PROMOTIONS_ENABLED", "SONAR_PROMO_METHOD_MINIMUMS")
                   for item in existing)):
        return ()
    from .admin import prefs
    try:
        if not prefs.pay_switch_on(con):
            reason = "прием платежей выключен в админке"
        elif not set(prefs.pay_methods(con, settings)).intersection(settings.promo_method_minimums):
            reason = "в админке не включен ни один способ с настроенным минимумом"
        else:
            return ()
    except Exception:  # diagnostics never block startup or disclose local exception text
        reason = "не удалось проверить настройки оплаты в админке"
    return (Finding("SONAR_PROMOTIONS_ENABLED", reason, "Проверь доступность покупки с промокодом"),)


def _ci_file_comparison(effective: str) -> tuple[str, bool]:
    """Compare only metadata; mimic sync.py's first assignment, not dotenv's last-value rule."""
    home = _value("SONAR_HOME")
    if not home:
        return "Ключ из корневого .env не проверен: запуск вне хостинга.", False
    try:
        path = Path(home) / ".env"
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_size > 256 * 1024:
            return "Ключ из .env не проверен: файл недоступен или сложен.", False
        values = []
        with path.open(encoding="utf-8-sig") as stream:
            for raw in stream:
                line = raw.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, value = line.split("=", 1)
                if key.strip().removeprefix("export ").strip() != "SONAR_CI_TOKEN":
                    continue
                value = value.strip()
                if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
                    value = value[1:-1]
                values.append(value.strip())
    except (OSError, UnicodeError, ValueError):
        return "Ключ из .env не удалось проверить.", False
    if not values:
        return "SONAR_CI_TOKEN отсутствует в корневом .env.", False
    first = values[0]
    same = first == effective
    summary = f"SONAR_CI_TOKEN: процесс — {len(effective)} символов; .env — {len(first)}; "
    summary += "совпадают." if same else "различаются. Приоритет у панели или наследованного окружения."
    if len(values) > 1:
        summary += f" В .env {len(values)} назначений; sync.py берет первое."
    # The one-shot operator request is only for the specific 10-character INVALID
    # value when a real valid token is present in the hosted file.
    return summary, not same and ci_token.issue(first) is None


def configured_log_group() -> int | None:
    """Reuse the operational log group if no override is set; never fall back on an invalid override."""
    raw = _value("SONAR_LOG_CHAT_ID")
    if not raw:
        return config.LOG_CHAT_ID
    return int(raw) if _integer(raw, lo=-(2**63), hi=-1) else None


def configured_bot_token() -> str | None:
    """Allows the already configured bot to alert even if another setting prevents startup."""
    raw = _value("SONAR_BOT_TOKEN")
    return raw if _bot_token(raw) else None


def console(issues: tuple[Finding, ...]) -> None:
    if issues:
        log.warning("Проверка настроек запуска Sonar:\n%s", "\n".join(f"• {item.line()}" for item in issues))


def schedule_group(bot, issues: tuple[Finding, ...], *, logs=None) -> asyncio.Task[bool]:
    """Hosted ordering and report run in the background; do not delay HTTP startup."""
    chat_id = configured_log_group()

    async def report() -> bool:
        try:
            layout = await asyncio.to_thread(env_sort.sort_host_file)
        except Exception:  # optional filesystem cleanup must not block a startup report
            layout = env_sort.Result("error")
        log.info("Настройки запуска Sonar: %s", layout.message())
        if not chat_id:
            return False
        effective = _value("SONAR_CI_TOKEN")
        ci_summary, eligible = await asyncio.to_thread(_ci_file_comparison, effective) if ci_token.issue(effective) else (None, False)
        sent = await group(bot, chat_id, issues, layout=layout, logs=logs, ci_summary=ci_summary)
        if sent and eligible and logs is not None and logs.chat_id == chat_id == config.LOG_CHAT_ID:
            # Never include raw values in the ordinary report or console.
            # The exceptional, one-time owner-only message is independently gated.
            if len(effective) == 10 and effective.isascii() and all(33 <= ord(c) <= 126 for c in effective):
                try:
                    await asyncio.wait_for(logs.once_invalid_ci_value(effective), SEND_TIMEOUT_S * 2)
                except Exception:
                    log.warning("Одноразовая диагностика CI не завершилась")
        return sent

    return asyncio.create_task(report(), name="startup-environment-report")


async def group(bot, chat_id: int | None, issues: tuple[Finding, ...],
                *, layout: env_sort.Result | None = None, logs=None, ci_summary: str | None = None) -> bool:
    if not chat_id or (not issues and layout is None):
        return False
    sections = {}
    for item in issues:
        sections.setdefault(env_sort.group_name(item.name), []).append(item.line())
    layout_problem = layout is not None and layout.status in ("unsupported", "conflict", "error")
    text = ("⚠️" if issues or layout_problem else "✅") + " Настройки запуска Sonar"
    if layout is not None:
        text += "\n\n" + layout.message()
    if not issues:
        text += "\n\nПроверка окружения: проблем не найдено."
    else:
        for title, lines in sections.items():
            text += "\n\n" + title + "\n" + "\n".join(f"• {line}" for line in lines)
    if ci_summary:
        text += "\n\n" + ci_summary
    try:
        if logs is not None:
            if logs.chat_id != chat_id:
                return False
            await asyncio.wait_for(logs.startup_notice(text), SEND_TIMEOUT_S)
        else:
            # Fatal startup before the DB/topic registry exists: same chat, no thread.
            await asyncio.wait_for(bot.send_message(chat_id=chat_id, text=text), SEND_TIMEOUT_S)
        return True
    except Exception:  # noqa: BLE001 — Telegram errors may contain routing or request information
        log.warning("Проверка настроек запуска Sonar: не удалось доставить отчет в группу оператора")
        return False
