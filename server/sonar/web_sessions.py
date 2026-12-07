"""Веб-сессии сайта (API.md «Сайт: веб-сессии»). Без FastAPI-зависимостей — их держит `api/web.py`.

Веб-сессия — обычная строка `sessions` (одна таблица с приложениями, поэтому «выйти везде» и смена пароля гасят и её),
платформа `browser`, `device_id` вида `web_<12 hex>`. Токен лежит в cookie `sonar_web`; в базе — только его хэш.
"""
from __future__ import annotations

import hashlib
import hmac
import re
import secrets
import sqlite3
from urllib.parse import quote, urlsplit

from fastapi import Response

from . import sessions
from .sessions import WEB_PLATFORM, DeviceInfo

COOKIE = "sonar_web"
COOKIE_MAX_AGE_S = 180 * 24 * 3600
WHO_COOKIE = "sonar_who"                # ник для шапки сайта, не секрет (WEB_ACCOUNT Э12)
TG_COOKIE = "sonar_tg_login"            # секрет входа через Telegram: связывает опрос с браузером, начавшим вход
TG_COOKIE_PATH = "/api/web/telegram"
UA_MAX = 512          # длиннее User-Agent не разбираем: он приходит от клиента

# Порядок важен: Edge, Opera и Яндекс тоже называют себя Chrome, а Chrome — ещё и Safari.
_BROWSERS = (
    ("Edge", re.compile(r"\b(?:Edg|EdgA|EdgiOS|Edge)/")),
    ("Яндекс Браузер", re.compile(r"\bYaBrowser/")),
    ("Opera", re.compile(r"\b(?:OPR|OPiOS|Opera)/")),
    ("Samsung Internet", re.compile(r"\bSamsungBrowser/")),
    ("Firefox", re.compile(r"\b(?:Firefox|FxiOS)/")),
    ("Chrome", re.compile(r"\b(?:Chrome|CriOS|Chromium)/")),
    ("Safari", re.compile(r"\bVersion/[\d.]+.*\bSafari/")),
)
# (подпись в имени, короткая ОС): iPhone и iPad ищем раньше Mac — их UA содержит «like Mac OS X».
_SYSTEMS = (
    (re.compile(r"\biPhone\b"), "iPhone", "iOS"),
    (re.compile(r"\biPad\b"), "iPad", "iPadOS"),
    (re.compile(r"\bAndroid\b"), "Android", "Android"),
    (re.compile(r"\bWindows\b"), "Windows", "Windows"),
    (re.compile(r"\bCrOS\b"), "ChromeOS", "ChromeOS"),
    (re.compile(r"\bMacintosh\b|\bMac OS X\b"), "macOS", "macOS"),
    (re.compile(r"\bLinux\b|\bX11\b"), "Linux", "Linux"),
)
UNKNOWN_BROWSER = "Браузер"


def describe_agent(user_agent: str | None) -> tuple[str, str | None]:
    """User-Agent → («Safari · iPhone», «iOS»). Не распознали браузер — «Браузер», ОС — None, если не нашли."""
    ua = (user_agent or "")[:UA_MAX]
    browser = next((name for name, rx in _BROWSERS if rx.search(ua)), UNKNOWN_BROWSER)
    system = next(((label, short) for rx, label, short in _SYSTEMS if rx.search(ua)), None)
    if system is None:
        return browser, None
    return f"{browser} · {system[0]}", system[1]


def new_device(user_agent: str | None) -> DeviceInfo:
    """Новое «устройство» для входа с сайта: каждый вход — своя строка в списке устройств."""
    name, os_name = describe_agent(user_agent)
    return DeviceInfo(id="web_" + secrets.token_hex(6), name=name, platform=WEB_PLATFORM, os=os_name)


def create(con: sqlite3.Connection, user_id: str, user_agent: str | None) -> str:
    """Веб-сессия для пользователя → токен для cookie."""
    return sessions.create(con, user_id, new_device(user_agent))


# ---- cookie ----

def set_cookie(response: Response, token: str) -> None:
    response.set_cookie(COOKIE, token, max_age=COOKIE_MAX_AGE_S, path="/", httponly=True, secure=True, samesite="lax")


def clear_cookie(response: Response) -> None:
    response.delete_cookie(COOKIE, path="/", httponly=True, secure=True, samesite="lax")
    clear_who(response)


def set_who(response: Response, username: str | None) -> None:
    """Не секретная cookie `sonar_who` (ник, URL-кодированный): по ней шапка сайта узнаёт, что пользователь вошёл,
    без запроса на каждой странице. Читается скриптом (не HttpOnly). Нет ника — не ставим."""
    if not username:
        return
    response.set_cookie(WHO_COOKIE, quote(username, safe=""), max_age=COOKIE_MAX_AGE_S, path="/", httponly=False,
                        secure=True, samesite="lax")


def clear_who(response: Response) -> None:
    response.delete_cookie(WHO_COOKIE, path="/", httponly=False, secure=True, samesite="lax")


# ---- секрет входа через Telegram (против login CSRF: id запроса виден в ссылке бота, секрет — только в cookie) ----

def tg_secret_hash(secret: str) -> str:
    return hashlib.sha256(secret.encode()).hexdigest()


def new_tg_secret() -> tuple[str, str]:
    """→ (секрет для cookie, его sha256 для `auth_links.for_json`)."""
    secret = secrets.token_urlsafe(32)
    return secret, tg_secret_hash(secret)


def tg_secret_ok(secret: str | None, stored_hash) -> bool:
    """Секрет из cookie подходит к хэшу, сохранённому при старте входа. Нет секрета или хэша — не подходит."""
    if not secret or not isinstance(stored_hash, str):
        return False
    return hmac.compare_digest(tg_secret_hash(secret), stored_hash)


def set_tg_cookie(response: Response, secret: str, max_age_s: int) -> None:
    response.set_cookie(TG_COOKIE, secret, max_age=max_age_s, path=TG_COOKIE_PATH, httponly=True, secure=True,
                        samesite="strict")


def clear_tg_cookie(response: Response) -> None:
    response.delete_cookie(TG_COOKIE, path=TG_COOKIE_PATH, httponly=True, secure=True, samesite="strict")


# ---- CSRF по Origin ----

def _origin_of(url: str) -> str | None:
    p = urlsplit(url)
    return f"{p.scheme}://{p.netloc}".lower() if p.scheme and p.netloc else None


def allowed_origins(site_url: str) -> set[str]:
    """Origin сайта и он же с `www.` / без."""
    p = urlsplit(site_url)
    host = (p.hostname or "").removeprefix("www.")
    port = f":{p.port}" if p.port else ""
    return {f"{p.scheme}://{h}{port}".lower() for h in (host, "www." + host)}


def origin_ok(site_url: str, origin: str | None, referer: str | None) -> bool:
    """Заголовок `Origin`, а если его нет — `Referer`, обязан быть сайтом. Нет обоих — нельзя."""
    got = origin if origin is not None else referer
    if not got:
        return False
    return (_origin_of(got) if origin is None else origin.strip().lower()) in allowed_origins(site_url)
