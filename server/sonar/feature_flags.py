"""Дистанционное отключение функций (docs/RELIABILITY_7.md п. 6).

Флаг может только ВЫКЛЮЧИТЬ функцию из реестра `REGISTRY` на срок `until`; ни адресов, ни команд, ни значений настроек
в нём нет. Журнал — таблица `feature_flag_revisions`, действует последняя ревизия. `GET /config` отдаёт подписанный
документ (`token`, тип `sonar-flags+jws`); срок документа и правило ревизий проверяет клиент (docs/API.md, `GET /config`).
"""
from __future__ import annotations

import json
import sqlite3
from dataclasses import dataclass

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from . import update_signing
from .db import tx

DAY_MS = 86_400_000
TOKEN_TTL_MS = 72 * 3_600_000      # срок подписанного документа: клиент без сети держит его не дольше
REASON_MAX = 500
HISTORY_MAX = 200


@dataclass(frozen=True)
class Flag:
    name: str
    title: str
    description: str
    platforms: tuple[str, ...]
    safe: str          # поведение при истечении документа или `until`: "enabled" — функция снова доступна
    max_days: int      # дальше этого срока `until` ставить нельзя
    owner: str


REGISTRY: dict[str, Flag] = {
    "blend": Flag(
        name="blend", title="Сведение треков",
        description="Плавный переход между треками. При отключении текущий переход завершается, следующий не запускается; "
                    "настройка пользователя не меняется.",
        platforms=("android", "ios", "windows"), safe="enabled", max_days=14, owner="Folzy"),
    "clips": Flag(
        name="clips", title="Клипы в плеере",
        description="На Windows временно недоступны поиск, выбор и воспроизведение клипов. Музыка остаётся доступной; "
                    "ссылки на клипы и настройки сохраняются.",
        platforms=("windows",), safe="enabled", max_days=14, owner="Folzy"),
}


class FlagError(Exception):
    """Отказ с кодом: unknown_flag, bad_platform, bad_until, no_reason, nothing_to_rollback."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def _row(row: sqlite3.Row) -> dict:
    return {"revision": row["revision"], "flags": json.loads(row["flags_json"]), "reason": row["reason"],
            "created_by": row["created_by"], "created_at": row["created_at"], "rollback_of": row["rollback_of"]}


def current(con: sqlite3.Connection) -> dict | None:
    """Последняя ревизия `{"revision", "flags", "reason", "created_by", "created_at", "rollback_of"}`; журнал пуст — None."""
    row = con.execute("SELECT * FROM feature_flag_revisions ORDER BY revision DESC LIMIT 1").fetchone()
    return None if row is None else _row(row)


def history(con: sqlite3.Connection, limit: int = 50) -> list[dict]:
    """Ревизии, новые сверху; `limit` зажат в 1..200."""
    limit = max(1, min(int(limit), HISTORY_MAX))
    rows = con.execute("SELECT * FROM feature_flag_revisions ORDER BY revision DESC LIMIT ?", (limit,)).fetchall()
    return [_row(row) for row in rows]


def _check_reason(reason: str) -> str:
    text = reason.strip() if isinstance(reason, str) else ""
    if not text or len(text) > REASON_MAX:
        raise FlagError("no_reason")
    return text


def _write(con: sqlite3.Connection, flags: dict, *, by: str, reason: str, now: int,
           rollback_of: int | None = None) -> int:
    """Новая ревизия = max(прошлая + 1, now): растёт и когда БД восстановили из копии, а часы ушли назад."""
    previous = con.execute("SELECT MAX(revision) FROM feature_flag_revisions").fetchone()[0] or 0
    revision = max(previous + 1, now)
    con.execute("INSERT INTO feature_flag_revisions (revision, flags_json, reason, created_by, created_at, rollback_of) "
                "VALUES (?, ?, ?, ?, ?, ?)",
                (revision, json.dumps(flags, sort_keys=True, separators=(",", ":")), reason, by, now, rollback_of))
    return revision


def _current_flags(con: sqlite3.Connection) -> dict:
    cur = current(con)
    return {} if cur is None else cur["flags"]


def is_disabled(con: sqlite3.Connection, name: str, platform: str, *, now: int) -> bool:
    """Серверная проверка текущей ревизии для действия конкретной платформы."""
    # В подписанном формате v1 оба клиента ПК используют одну политику.
    # Старые приложения отвергнут весь документ при новом значении platforms.
    if platform == "macos":
        platform = "windows"
    flag = REGISTRY.get(name)
    if flag is None or platform not in flag.platforms:
        return False
    value = _current_flags(con).get(name)
    return value is not None and value["until"] > now and platform in value["platforms"]


def validate_set(name: str, platforms: list[str], until: int, reason: str, now: int) -> tuple[Flag, str]:
    """Проверки выключения без записи: тот же набор, что в `set_flag` (его же зовёт предпросмотр в админке)."""
    flag = REGISTRY.get(name) if isinstance(name, str) else None
    if flag is None:
        raise FlagError("unknown_flag")
    if (not isinstance(platforms, (list, tuple)) or not platforms or any(type(p) is not str for p in platforms)
            or not set(platforms) <= set(flag.platforms)):
        raise FlagError("bad_platform")
    if type(until) is not int or until <= now or until > now + flag.max_days * DAY_MS:
        raise FlagError("bad_until")
    return flag, _check_reason(reason)


def set_flag(con: sqlite3.Connection, name: str, platforms: list[str], until: int, *, by: str, reason: str,
             now: int) -> int:
    """Выключает функцию `name` на `platforms` до `until` (мс). Возвращает номер новой ревизии."""
    _, text = validate_set(name, platforms, until, reason, now)
    with tx(con):
        flags = {**_current_flags(con), name: {"platforms": sorted(set(platforms)), "until": until}}
        return _write(con, flags, by=by, reason=text, now=now)


def clear_flag(con: sqlite3.Connection, name: str, *, by: str, reason: str, now: int) -> int:
    """Возвращает функцию: новая ревизия без флага `name`. Возвращает номер ревизии."""
    if name not in REGISTRY:
        raise FlagError("unknown_flag")
    text = _check_reason(reason)
    with tx(con):
        flags = {key: value for key, value in _current_flags(con).items() if key != name}
        return _write(con, flags, by=by, reason=text, now=now)


def rollback(con: sqlite3.Connection, *, by: str, reason: str, now: int) -> int:
    """Новая ревизия с флагами предыдущей; `rollback_of` — откатываемая. Откат отката возвращает правку обратно."""
    text = _check_reason(reason)
    with tx(con):
        rows = con.execute("SELECT * FROM feature_flag_revisions ORDER BY revision DESC LIMIT 2").fetchall()
        if len(rows) < 2:
            raise FlagError("nothing_to_rollback")
        return _write(con, _row(rows[1])["flags"], by=by, reason=text, now=now, rollback_of=rows[0]["revision"])


def token(con: sqlite3.Connection, key: Ed25519PrivateKey | None, now: int) -> str | None:
    """Подписанный документ для `GET /config`. Флаги с `until <= now` и незнакомые реестру в него не попадают (новой
    ревизии для этого не нужно). Нет ключа или журнал пуст — None. `issued_at` = now, срок — 72 часа."""
    cur = current(con)
    if key is None or cur is None:
        return None
    flags = {name: value for name, value in cur["flags"].items() if name in REGISTRY and value["until"] > now}
    payload = {"revision": cur["revision"], "issued_at": now, "expires_at": now + TOKEN_TTL_MS, "flags": flags}
    return update_signing.sign_flags(payload, key)
