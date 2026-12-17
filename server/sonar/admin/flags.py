"""Страница «Функции» в админке: дистанционное отключение функций (docs/RELIABILITY_7.md п. 6). Только владелец.

Выключение идёт в два шага: форма → предпросмотр охвата (ничего не пишет) → «Подтвердить». Каждое изменение несёт
номер ревизии, которую владелец видел: если за это время состояние поменялось, изменение отклоняется.
Роуты живут на общем `router` админки (подключение — последняя строка `web.py`).
"""
from __future__ import annotations

import sqlite3

from fastapi import Request
from fastapi.responses import HTMLResponse, RedirectResponse

from .. import feature_flags as ff, staff
from ..db import now_ms
from . import users
from .auth import Session
from .web import ACTIONS, MESSAGES, _csrf_ok, _go, _guard, _page, _state, router

REACH_DAYS = 7   # окно охвата, суток
HOUR_MS = 3_600_000
HISTORY_SHOWN = 30
UNITS = {"h": 1, "d": 24}   # единица срока → часов

MESSAGES.update({
    "flag_unknown": "Такой функции нет в реестре",
    "flag_bad_platform": "Выбери хотя бы одну платформу из тех, что есть у этой функции",
    "flag_bad_until": "Срок вышел за допустимое: от часа до максимума, указанного у функции",
    "flag_no_reason": "Причина обязательна: впиши её коротко, не больше 500 знаков",
    "flag_nothing_to_rollback": "Откатывать некуда: в журнале одна ревизия или он пуст",
    "flag_changed": "Состояние изменилось, пока ты смотрел страницу. Посмотри заново и повтори",
    "flag_set": "Функция выключена. Клиенты узнают об этом при следующем запросе настроек",
    "flag_cleared": "Функция включена обратно. Клиенты узнают об этом при следующем запросе настроек",
    "flag_rolled_back": "Состояние вернули к предыдущей ревизии. Клиенты узнают об этом при следующем запросе настроек",
})
ACTIONS.update({"feature_flag_set": "Функция выключена", "feature_flag_clear": "Функция включена обратно",
                "feature_flag_rollback": "Откат ревизии флагов"})
ERROR_KEYS = {"unknown_flag": "flag_unknown", "bad_platform": "flag_bad_platform", "bad_until": "flag_bad_until",
              "no_reason": "flag_no_reason", "nothing_to_rollback": "flag_nothing_to_rollback"}


def reach(con: sqlite3.Connection, platforms: list[str], now: int) -> dict:
    """Сколько устройств заденет выключение: сессии этих платформ с последним визитом за `REACH_DAYS` суток.

    Одна сессия = одно устройство, вошедшее в аккаунт (на устройство в аккаунте — одна). Устройства без входа в аккаунт
    сервер не видит, поэтому число — нижняя граница, а не точное."""
    since = now - REACH_DAYS * ff.DAY_MS
    marks = ",".join("?" * len(platforms))
    rows = con.execute(f"SELECT platform, COUNT(*) AS n FROM sessions WHERE last_seen_at >= ? AND platform IN ({marks})"
                       " GROUP BY platform", [since, *platforms]).fetchall()
    per = {r["platform"]: r["n"] for r in rows}
    return {"per_platform": {p: per.get(p, 0) for p in platforms}, "total": sum(per.values()), "days": REACH_DAYS}


def _expected(con: sqlite3.Connection) -> int:
    cur = ff.current(con)
    return 0 if cur is None else cur["revision"]


def _same_revision(con: sqlite3.Connection, form) -> bool:
    raw = str(form.get("expected", ""))
    return raw.isdigit() and int(raw) == _expected(con)


def _state_rows(con: sqlite3.Connection, now: int) -> list[dict]:
    """По строке на функцию реестра: что сейчас выключено, до когда, чьей ревизией."""
    cur = ff.current(con)
    flags = {} if cur is None else cur["flags"]
    logins = _logins(con)
    rows = []
    for flag in ff.REGISTRY.values():
        entry = flags.get(flag.name)
        rows.append({
            "flag": flag, "entry": entry, "expired": bool(entry) and entry["until"] <= now,
            "by": None if cur is None else logins.get(cur["created_by"], cur["created_by"]),
            "at": None if cur is None else cur["created_at"], "reason": None if cur is None else cur["reason"],
            "revision": None if cur is None else cur["revision"]})
    return rows


def _logins(con: sqlite3.Connection) -> dict[str, str]:
    return {str(r["id"]): r["login"] for r in con.execute("SELECT id, login FROM admins")}


def _history(con: sqlite3.Connection) -> list[dict]:
    logins = _logins(con)
    return [{**rev, "by": logins.get(rev["created_by"], rev["created_by"]),
             "names": sorted(rev["flags"])} for rev in ff.history(con, HISTORY_SHOWN)]


def _picked_platforms(form) -> list[str]:
    """Что отмечено в форме, как есть: платформы вне реестра флага отклоняет `validate_set` (`bad_platform`)."""
    return sorted(set(form.getlist("platform")), key=str)


def _hours(form) -> int:
    amount, unit = str(form.get("amount", "")).strip(), str(form.get("unit", "")).strip()
    if not amount.isdigit() or unit not in UNITS or len(amount) > 4:
        return 0
    return int(amount) * UNITS[unit]


def _fail(request: Request, err: ff.FlagError) -> RedirectResponse:
    return _go(request, "/flags", e=ERROR_KEYS.get(err.code, "flag_unknown"))


async def _owner_form(request: Request):
    """Владелец + CSRF → (сессия, форма); иначе — готовый ответ."""
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s, None
    form = await request.form()
    if not _csrf_ok(s, {"csrf": str(form.get("csrf", ""))}):
        return _go(request, "/flags", e="csrf"), None
    return s, form


def _render(request: Request, s: Session, preview: dict | None) -> HTMLResponse:
    con = _state(request).con
    choices = sorted({p for flag in ff.REGISTRY.values() for p in flag.platforms})
    return _page(request, "flags.html", s, rows=_state_rows(con, now_ms()), history=_history(con),
                 expected=_expected(con), preview=preview, platform_choices=choices, nav="flags",
                 HISTORY_SHOWN=HISTORY_SHOWN)


@router.get("/flags", response_class=HTMLResponse)
async def flags_page(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    return _render(request, s, None)


@router.post("/flags/preview", response_class=HTMLResponse)
async def flags_preview(request: Request):
    """Охват без изменения: ничего не пишет, ни в журнал флагов, ни в журнал админки."""
    s, form = await _owner_form(request)
    if form is None:
        return s
    con, now = _state(request).con, now_ms()
    name = str(form.get("flag", ""))
    platforms = _picked_platforms(form)
    hours, reason = _hours(form), str(form.get("reason", ""))
    try:
        flag, _ = ff.validate_set(name, platforms, now + hours * HOUR_MS if hours else 0, reason, now)
    except ff.FlagError as err:
        return _fail(request, err)
    if not _same_revision(con, form):
        return _go(request, "/flags", e="flag_changed")
    cur = ff.current(con)
    before = (cur["flags"] if cur else {}).get(name)
    preview = {"flag": flag, "platforms": platforms, "hours": hours, "until": now + hours * HOUR_MS,
               "reason": reason.strip(), "reach": reach(con, platforms, now), "before": before}
    return _render(request, s, preview)


@router.post("/flags/set")
async def flags_set(request: Request):
    s, form = await _owner_form(request)
    if form is None:
        return s
    con, now = _state(request).con, now_ms()
    name = str(form.get("flag", ""))
    platforms = _picked_platforms(form)
    hours, reason = _hours(form), str(form.get("reason", ""))
    if not _same_revision(con, form):
        return _go(request, "/flags", e="flag_changed")
    until = now + hours * HOUR_MS if hours else 0
    try:
        revision = ff.set_flag(con, name, platforms, until, by=str(s.admin.id), reason=reason, now=now)
    except ff.FlagError as err:
        return _fail(request, err)
    users.audit(con, s.admin.login, "feature_flag_set", name, platforms=platforms, until=until, reason=reason.strip(),
                revision=revision)
    return _go(request, "/flags", m="flag_set")


@router.post("/flags/clear")
async def flags_clear(request: Request):
    s, form = await _owner_form(request)
    if form is None:
        return s
    con, now = _state(request).con, now_ms()
    name, reason = str(form.get("flag", "")), str(form.get("reason", ""))
    if not _same_revision(con, form):
        return _go(request, "/flags", e="flag_changed")
    cur = ff.current(con)
    before = (cur["flags"] if cur else {}).get(name)
    try:
        revision = ff.clear_flag(con, name, by=str(s.admin.id), reason=reason, now=now)
    except ff.FlagError as err:
        return _fail(request, err)
    users.audit(con, s.admin.login, "feature_flag_clear", name, platforms=(before or {}).get("platforms", []),
                until=(before or {}).get("until"), reason=reason.strip(), revision=revision)
    return _go(request, "/flags", m="flag_cleared")


@router.post("/flags/rollback")
async def flags_rollback(request: Request):
    s, form = await _owner_form(request)
    if form is None:
        return s
    con, now = _state(request).con, now_ms()
    reason = str(form.get("reason", ""))
    if not _same_revision(con, form):
        return _go(request, "/flags", e="flag_changed")
    undone = _expected(con)
    try:
        revision = ff.rollback(con, by=str(s.admin.id), reason=reason, now=now)
    except ff.FlagError as err:
        return _fail(request, err)
    restored = ff.current(con)["flags"]
    users.audit(con, s.admin.login, "feature_flag_rollback", None, rollback_of=undone, reason=reason.strip(),
                revision=revision, flags=restored)
    return _go(request, "/flags", m="flag_rolled_back")
