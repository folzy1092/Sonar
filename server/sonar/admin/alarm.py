"""Тревога в Telegram о попытках входа в админку (WEB_ACCOUNT Э10, п. 3).

Первая попытка с IP — сразу, дальше — сводка раз в DIGEST_EVERY_S, чтобы тема не тонула в спаме.
Если у запроса есть живая cookie сайта — в тревоге ник и первые 8 знаков хэша сессии. Сам токен сюда не попадает:
по cookie находим сессию, а хэш берём из базы по id сессии — токен дальше `sessions.by_token` не идёт.
"""
from __future__ import annotations

import sqlite3
from dataclasses import dataclass
from datetime import UTC, datetime
from html import escape

from .. import sessions
from ..db import now_ms
from .users import mask_login

DIGEST_EVERY_S = 15 * 60        # сводка накопленного раз в 15 минут
WINDOW_S = 60 * 60              # окно «попыток за час» и срок молчания IP, после которого он снова «первый»
LOGIN_MAX = 64
AGENT_MAX = 200
HASH_SHOWN = 8                  # знаков хэша сессии в сообщении
DIGEST_LOGINS_MAX = 5
DIGEST_LOGIN_SHOWN = 24         # длиннее логин в сводке режем с «…»
DIGEST_MAX_CHARS = 3900         # сводка с запасом влезает в 4096 знаков Telegram (режет logs.py без оглядки на теги)
DIGEST_TAIL_RESERVE = 160       # место под строки «…и ещё» и «не вошли в сводку»
IMMEDIATE_MAX = 10              # немедленных тревог за DIGEST_EVERY_S; сверх — в сводку (кроме входа с нового IP)
PENDING_MAX = 1000              # копилка не растёт без предела, даже если перебор идёт сутками
HITS_PER_IP_MAX = 1000
NO_COUNTRY = "?"

BAD, TOO_MANY, NEW_IP = "bad", "too_many", "new_ip"
TITLES = {BAD: "🚨 Админка: неверный пароль", TOO_MANY: "⛔ Админка: блокировка по лимиту попыток",
          NEW_IP: "🔐 Админка: вход с нового IP"}
SHORT = {BAD: "неверный пароль", TOO_MANY: "блокировка по лимиту", NEW_IP: "вход с нового IP"}


@dataclass(frozen=True)
class Attempt:
    """Одна попытка входа. Поля — как пришли, только обрезаны; экранируется при выводе (`format_*`)."""
    reason: str
    login: str
    ip: str
    country: str
    user_agent: str
    at: int                      # мс
    who: str | None = None       # «@ник», если у запроса есть живая cookie сайта
    session8: str | None = None  # первые 8 знаков хэша веб-сессии


def make_attempt(con: sqlite3.Connection, reason: str, login: str, ip: str, country: str, user_agent: str,
                 site_token: str | None, at: int | None = None) -> Attempt:
    who, session8 = who_from_site(con, site_token)
    return Attempt(reason, mask_login(con, login or "")[:LOGIN_MAX], ip, (country or "").strip()[:8] or NO_COUNTRY,
                   (user_agent or "")[:AGENT_MAX], at or now_ms(), who, session8)


def who_from_site(con: sqlite3.Connection, site_token: str | None) -> tuple[str | None, str | None]:
    """Живая веб-сессия по cookie сайта → («@ник», 8 знаков хэша). Нет сессии (или она не веб) — (None, None)."""
    if not site_token:
        return None, None
    s = sessions.by_token(con, site_token)
    if s is None or s.platform != sessions.WEB_PLATFORM:
        return None, None
    row = con.execute("SELECT u.username, s.token_hash FROM sessions s JOIN users u ON u.id = s.user_id"
                      " WHERE s.id = ?", (s.id,)).fetchone()
    if row is None:
        return None, None
    return f"@{row['username']}", row["token_hash"][:HASH_SHOWN]


def ip_seen(con: sqlite3.Connection, admin: str, ip: str) -> bool:
    """Входил ли уже этот админ с этого IP (журнал admin_audit, action='login', ip лежит в detail)."""
    row = con.execute("SELECT 1 FROM admin_audit WHERE action = 'login' AND admin = ?"
                      " AND json_extract(detail, '$.ip') = ? LIMIT 1", (admin, ip)).fetchone()
    return row is not None


def _when(at_ms: int) -> str:
    return datetime.fromtimestamp(at_ms / 1000, UTC).strftime("%H:%M %d.%m")


def _who_line(a: Attempt) -> str | None:
    if not a.who:
        return None
    tail = f", сессия <code>{escape(a.session8)}</code>" if a.session8 else ""
    return f"Это {escape(a.who)} (вошёл на сайте){tail}"


def format_alarm(a: Attempt, tries_last_hour: int) -> str:
    """Одно сообщение о попытке (HTML для Telegram)."""
    lines = [f"<b>{TITLES.get(a.reason, escape(a.reason))}</b>",
             f"Логин: <code>{escape(a.login)}</code>",
             f"IP: <code>{escape(a.ip)}</code> · страна: {escape(a.country)}",
             f"User-Agent: <code>{escape(a.user_agent)}</code>",
             f"Время: {_when(a.at)} UTC",
             f"Попыток с этого IP за час: {tries_last_hour}",
             _who_line(a)]
    return "\n".join(x for x in lines if x)


def _short_login(login: str) -> str:
    return login if len(login) <= DIGEST_LOGIN_SHOWN else login[:DIGEST_LOGIN_SHOWN - 1] + "…"


def _digest_line(ip: str, items: list[Attempt]) -> str:
    reasons: dict[str, int] = {}
    for a in items:
        reasons[a.reason] = reasons.get(a.reason, 0) + 1
    logins = list(dict.fromkeys(a.login for a in items if a.login))[:DIGEST_LOGINS_MAX]
    who = next((a for a in items if a.who), None)
    parts = [f"IP <code>{escape(ip)}</code> ({escape(items[0].country)}): {len(items)}",
             ", ".join(f"{SHORT.get(r, escape(r))} ×{n}" for r, n in reasons.items())]
    if logins:
        parts.append("логины: " + ", ".join(f"<code>{escape(_short_login(x))}</code>" for x in logins))
    if who:
        parts.append(f"это {escape(who.who)}")
    return " · ".join(parts)


def format_digest(items: list[Attempt], dropped: int = 0) -> str:
    """Сводка за период: по каждому IP — сколько попыток, причины, логины (до 5), кто (если был).
    Строки по IP идут, пока влезают в DIGEST_MAX_CHARS; остаток — одной строкой. `dropped` — сколько попыток
    копилка выбросила, не вместив."""
    by_ip: dict[str, list[Attempt]] = {}
    for a in items:
        by_ip.setdefault(a.ip, []).append(a)
    lines = [f"<b>🛡 Админка: сводка за {DIGEST_EVERY_S // 60} минут</b> (попыток: {len(items)})"]
    used = len(lines[0])
    shown = 0
    for ip, group in by_ip.items():
        line = _digest_line(ip, group)
        if used + len(line) + 1 > DIGEST_MAX_CHARS - DIGEST_TAIL_RESERVE:
            break
        lines.append(line)
        used += len(line) + 1
        shown += 1
    if shown < len(by_ip):
        rest = list(by_ip.values())[shown:]
        lines.append(f"…и ещё {len(rest)} IP, {sum(len(g) for g in rest)} попыток")
    if dropped:
        lines.append(f"ещё {dropped} попыток не вошли в сводку")
    return "\n".join(lines)


class AlarmBox:
    """Копилка в памяти процесса: что слать сразу, что — в сводку. Время `now` — мс."""

    def __init__(self) -> None:
        self._hits: dict[str, list[int]] = {}     # IP → когда были попытки (в пределах часа)
        self._pending: list[Attempt] = []
        self._dropped = 0                          # сколько попыток не влезло в копилку с прошлой сводки
        self._immediate: list[int] = []            # когда ушли немедленные тревоги (в пределах DIGEST_EVERY_S)

    def _immediate_free(self, now: int) -> bool:
        cutoff = now - DIGEST_EVERY_S * 1000
        self._immediate = [t for t in self._immediate if t > cutoff]
        return len(self._immediate) < IMMEDIATE_MAX

    def _fresh(self, ip: str, now: int) -> list[int]:
        cutoff = now - WINDOW_S * 1000
        return [t for t in self._hits.get(ip, []) if t > cutoff]

    def tries(self, ip: str, now: int) -> int:
        """Попыток с IP за последний час (скользящее окно)."""
        return len(self._fresh(ip, now))

    def add(self, attempt: Attempt, now: int) -> str | None:
        """Текст для немедленной отправки или None (попытка ушла в копилку для сводки)."""
        recent = self._fresh(attempt.ip, now)
        self._hits[attempt.ip] = [*recent, now][-HITS_PER_IP_MAX:]
        if attempt.reason == NEW_IP:                # успешный вход — всегда сразу, в предел не считаем
            return format_alarm(attempt, len(recent) + 1)
        if not recent and self._immediate_free(now):
            self._immediate = [*self._immediate, now]
            return format_alarm(attempt, 1)
        if len(self._pending) < PENDING_MAX:
            self._pending = [*self._pending, attempt]
        else:
            self._dropped += 1
        return None

    def drain(self, now: int) -> str | None:
        """Сводка накопленного и очистка копилки; заодно забываем IP, молчавшие больше часа."""
        self._hits = {ip: fresh for ip in self._hits if (fresh := self._fresh(ip, now))}
        items, self._pending = self._pending, []
        dropped, self._dropped = self._dropped, 0
        return format_digest(items, dropped) if items or dropped else None
