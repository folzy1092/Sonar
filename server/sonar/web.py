"""HTTP-часть сервера: админка (скрытая: свой поддомен и секретный путь), API под `/api` (`sonar/api/`) и сайт `try-sonar.ru` из корня.

Сайт — собранный `site/dist`, который `deploy/sync.py` кладёт в `site/` рядом с `data/` (SERVER_PROMPT этап 6).
Отдаётся только то, что не нашли API и админка: их ответы и ошибки не меняются.

Запуск отдельно от бота (локально посмотреть админку): `python -m sonar.web` (`--demo` — на тестовой базе
`data/demo.db` с выдуманными пользователями и событиями). В `python -m sonar` поднимается вместе с ботом.
"""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import re
import sqlite3
import time
from contextlib import asynccontextmanager
from dataclasses import replace
from pathlib import Path
from urllib.parse import urlsplit

from cryptography.fernet import Fernet
from fastapi import FastAPI, Request
from fastapi.responses import HTMLResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles
from starlette.exceptions import HTTPException

from . import api, builds, config, diag, indexnow, list_shares, live, payments, public_profile, rooms, shares, webhooks
from . import monitoring
from .accounts import Accounts
from .admin import prefs
from .admin.access import AccessVerifier
from .admin.auth import AdminAuth
from .admin.web import HERE, _ip, router as admin_router, templates, warm_site_addresses
from .config import Settings
from .db import kv_set
from .api.errors import is_api
from .platega import Platega
from .platega_live import LiveCredentials
from .monitor_runner import monitor_loop, rollout_guard_loop
from .status import Status
from .updater import Updater

log = logging.getLogger("sonar.web")
# Что клиенты дёргают постоянно: в консоли хостинга они заглушили бы остальное.
# /api/diag/payload — страница /diag за прогон дёргает его 30 раз; итог виден на самой странице.
QUIET = {"/health", "/api/health", "/api/player/state", "/api/status/report", "/api/oauth/now", "/oauth/now",
         "/api/player/stream", "/api/player/stream/state",
         "/api/diag/payload",
         "/api/telemetry/daily", "/api/telemetry/daily/blend-diagnostics", "/api/telemetry/launches"}   # сводки: IP и User-Agent рядом с временем приёма не пишем
UA_MAX = 40
# Код входа в пути опроса — ключ к чужому входу: в журнал доступа он не пишется (маска вместо кода).
SECRET_PATH = re.compile(
    r"^((?:/api)?/(?:(?:auth|web)/telegram/(?:link/)?poll|auth/link|(?:web/)?support/files)/"
    r"|/auth/(?=[^/]+/?$))[^/]+"
)
POLL_CODE_MASK = "[код]"
# Заголовки против встраивания сайта во фрейм (clickjacking) и угадывания типа файла.
FRAME_HEADERS = {"X-Frame-Options": "DENY", "Content-Security-Policy": "frame-ancestors 'none'"}
WEB_API_PREFIX = "/api/web/"      # кабинет: личные данные, в кэш браузера и прокси не попадают
# Страница /diag (SERVER_DIAG_PROMPT §4.2): без внешних файлов, ходит только на свой /api/diag*.
DIAG_PAGE = (Path(__file__).with_name("diag_page.html")).read_text(encoding="utf-8")
DIAG_HEADERS = {"Cache-Control": "no-store", "Content-Security-Policy":
                "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'"}

# Файлы Astro с хэшем в имени не меняются никогда; HTML — всегда сверять, остальное (картинки, шрифты) — час.
IMMUTABLE = "public, max-age=31536000, immutable"
NO_CACHE = "no-cache"
ASSET_CACHE = "public, max-age=3600"


def under_admin(app: FastAPI, path: str) -> bool:
    """Путь внутри админки этого приложения (её нет или она выключена — никогда)."""
    base = getattr(app.state, "admin_base", None)
    return bool(base) and (path == base or path.startswith(base + "/"))


def site_dir(settings: Settings) -> Path:
    return Path(os.environ.get("SONAR_SITE_DIR") or settings.data_dir.parent / "site")


def _cache_control(path: str, media_type: str | None, status: int) -> str:
    if path.startswith("/_astro/"):
        # A stale HTML document or in-flight deploy can reference a missing asset.
        # Do not let a temporary error acquire the normal immutable asset lifetime.
        return "no-store" if status >= 400 else IMMUTABLE
    return NO_CACHE if (media_type or "").startswith("text/html") else ASSET_CACHE


# короткая ссылка «Поделиться»: /t/<код>, /en/t/<код> (shares.py)
SHORT_PATH = re.compile(r"^/(?:(en|uk|es|de|pl)/)?t/([0-9A-Za-z]{7})/?$")


LIST_TRACK_PATH = re.compile(r"^/(?:(en|uk|es|de|pl)/)?t/([0-9A-Za-z]{7})/((?:sc|ym|sp|yt):[a-zA-Z0-9_-]{1,22})/?$")


# снимок плейлиста или альбома: /p/<код>, /en/p/<код> (list_shares.py)
LIST_PATH = re.compile(r"^/(?:(en|uk|es|de|pl)/)?p/([0-9A-Za-z]{7})/?$")


# профиль: /@username, /en/@username — страницу рисует 404.html сайта (`scripts/notfound.ts`)
# знаки ника — как при регистрации и смене (`accounts.LOGIN_RE`: латиница, цифры, «_» и точка)
PROFILE_PATH = re.compile(r"^/(?:(en|uk|es|de|pl)/)?@([A-Za-z0-9_.]{3,32})/?$")


def _missing_html(directory: Path, lang: str) -> str | None:
    """404-страница сайта на нужном языке: `404.html` в корне, у остальных языков — `<язык>/404/index.html`."""
    names = ["404.html"] if lang == "ru" else [f"{lang}/404/index.html", f"{lang}/404.html", "404.html"]
    for name in names:
        if (directory / name).is_file():
            return (directory / name).read_text("utf-8")
    return None


def _missing_page(directory: Path, lang: str) -> Response:
    return HTMLResponse(_missing_html(directory, lang) or "Not found", status_code=404, headers={"Cache-Control": NO_CACHE})


_SHARE_LANG = re.compile(r'(<a\b(?=[^>]*\bdata-lang-link="(?:ru|en|uk|es|de|pl)")[^>]*?\bhref=")(/(?:en/|uk/|es/|de/|pl/)?[pt])/?(")')


def _share_languages(html: str, suffix: str) -> str:
    """В шаблоне Astro известен только раздел. Вставляем проверенный путь без query и фрагмента."""
    return _SHARE_LANG.sub(lambda m: m[1] + m[2] + "/" + suffix + m[3], html)


def _short_page(request: Request, directory: Path, lang: str, code: str, ref: str | None = None) -> Response:
    """Страница трека сайта с Open Graph этого трека; нет такой ссылки — 404 сайта."""
    data = list_shares.track_share(request.app.state.con, code, ref) if ref else shares.get(request.app.state.con, code)
    page = directory / ("t" if lang == "ru" else f"{lang}/t") / "index.html"
    if data is None or not page.is_file():
        return _missing_page(directory, lang)
    html = shares.page(page.read_text("utf-8"), data, f"{code}/{ref}" if ref else code, lang)
    html = _share_languages(html, f"{code}/{ref}" if ref else code)
    return HTMLResponse(html, headers={"Cache-Control": "private, no-store" if ref else NO_CACHE})


def _list_page(request: Request, directory: Path, lang: str, code: str) -> Response:
    """Страница плейлиста сайта с Open Graph снимка; нет такого — 404 сайта."""
    data = list_shares.get(request.app.state.con, code)
    page = directory / ("p" if lang == "ru" else f"{lang}/p") / "index.html"
    if not page.is_file():
        return _missing_page(directory, lang)
    if data is None:
        reason = list_shares.unavailable(request.app.state.con, code)
        if not reason or reason[1] == "not_found":
            return _missing_page(directory, lang)
        html = _share_languages(page.read_text("utf-8"), code)
        return HTMLResponse(html, status_code=reason[0], headers={"Cache-Control": "no-store"})
    html = _share_languages(list_shares.page(page.read_text("utf-8"), data, code, lang), code)
    return HTMLResponse(html, headers={"Cache-Control": "private, no-store"})


def _profile_page(request: Request, directory: Path, lang: str, username: str) -> Response:
    """Страница профиля: та же 404.html сайта (профиль в ней рисует скрипт), но с ответом 200 и Open Graph этого
    человека — иначе ссылка в Telegram остаётся голой. Нет такого или забанен — обычная 404."""
    user = request.app.state.con.execute(
        "SELECT id, username, display_name FROM users WHERE username = ? AND banned = 0", (username,)).fetchone()
    html = _missing_html(directory, lang)
    if user is None or html is None:
        return _missing_page(directory, lang)
    html = shares.inject(html, public_profile.og(request.app.state.con, user, lang), lang, kind="profile")
    return HTMLResponse(html, headers={"Cache-Control": NO_CACHE})


def mask_poll_path(path: str) -> str:
    """Пути привязки устройства, опроса Telegram и вложений поддержки без кода: `/api/web/telegram/poll/abc` → `/api/web/telegram/poll/[код]`."""
    return SECRET_PATH.sub(lambda m: m.group(1) + POLL_CODE_MASK, path)


def harden_headers(path: str, headers) -> None:
    """Защитные заголовки ответа. Уже заданные приложением (CSP админки, /diag) не затираются —
    исключение `Cache-Control` кабинета `/api/web/*`: там всегда `no-store`."""
    headers.setdefault("X-Content-Type-Options", "nosniff")
    if path.startswith(WEB_API_PREFIX):
        headers["Cache-Control"] = "no-store"
    if is_api(path):
        return
    for name, value in FRAME_HEADERS.items():
        headers.setdefault(name, value)


def install_security_headers(app: FastAPI) -> None:
    """Защитные заголовки на каждый ответ: сайт, его 404, API, админка (см. `harden_headers`)."""

    @app.middleware("http")
    async def security_headers(request: Request, call_next):
        response = await call_next(request)
        harden_headers(request.url.path, response.headers)
        return response


# The release should contain public site files only. A packaging mistake must not publish
# server state or credentials through the static fallback. Leave public well-known descriptors alone.
_PRIVATE_SITE_NAMES = {"rclone.conf", "credentials.json", "service-account.json", "id_rsa", "id_ed25519"}
_PRIVATE_SITE_ENDINGS = (".env", ".key", ".pem", ".p12", ".pfx", ".mobileprovision", ".keystore",
                         ".jks", ".db", ".sqlite", ".sqlite3", ".sql", ".bak", ".log", "~")


def _private_site_path(path: str) -> bool:
    for i, part in enumerate(Path(path).parts):
        name = part.lower()
        if name.startswith(".") and not (i == 0 and name == ".well-known"):
            return True
        stem = name.removesuffix("-wal").removesuffix("-shm").removesuffix("-journal")
        if name.startswith("sonar-backup-") or name in _PRIVATE_SITE_NAMES or stem.endswith(_PRIVATE_SITE_ENDINGS):
            return True
    return False


class PublicSiteFiles(StaticFiles):
    def lookup_path(self, path: str) -> tuple[str, os.stat_result | None]:
        if _private_site_path(path):
            return "", None
        full, info = super().lookup_path(path)
        # Starlette resolves symlinks and rejects targets outside the root. Apply the same
        # naming policy to an alias of a private file *inside* the root, before FileResponse.
        if info and full != os.path.abspath(os.path.join(self.directory, path)):
            rel = os.path.relpath(full, os.path.realpath(self.directory))
            if _private_site_path(rel):
                return "", None
        return full, info


def _www_redirects(settings: Settings) -> dict[str, str]:
    # Only configured authorities supply Location. Client Host is an exact lookup key.
    targets = {}
    for value in (settings.site_url, settings.public_url, "https://" + settings.admin_host):
        try:
            url = urlsplit(value)
            host, port = (url.hostname or "").removeprefix("www."), url.port
        except ValueError:
            continue
        if not host or url.scheme not in {"http", "https"} or url.username is not None:
            continue
        authority = f"{host}:{port}" if port and port != 443 else host
        targets["www." + authority] = authority
        if port in (None, 443):
            targets["www." + host + ":443"] = host
    return targets


def install_site(app: FastAPI, directory: Path) -> None:
    """Сайт из корня: www → без www, неизвестный приложению GET — файл сайта (или его 404.html).

    Наличие сайта проверяется на каждый запрос, а не при старте: «Сервер → Обновить сайт» подменяет папку на
    лету (`updater.update_site`), и первая установка тоже не требует перезапуска."""
    files = PublicSiteFiles(directory=str(directory), html=True, check_dir=False)

    @app.middleware("http")
    async def site(request: Request, call_next):
        if not (directory / "index.html").is_file():
            return await call_next(request)  # сайта нет — только API и админка
        path = request.url.path
        reading = request.method in ("GET", "HEAD")
        mine = reading and not is_api(path) and not under_admin(request.app, path)
        host = request.headers.get("host", "").lower()
        if mine and host.startswith("www.") and (target := _www_redirects(app.state.settings).get(host)):
            query = f"?{request.url.query}" if request.url.query else ""
            # AdminGuard подменил путь на MISSING_PATH — редирект идёт по исходному, иначе `.missing` выдал бы разницу
            shown = request.scope.get("state", {}).get(ORIG_PATH_KEY, path)
            return RedirectResponse(f"https://{target}{shown}{query}", status_code=301)
        item = LIST_TRACK_PATH.match(path) if mine else None
        if item:
            return _short_page(request, directory, item[1] or "ru", item[2], item[3])
        short = SHORT_PATH.match(path) if mine else None
        if short:
            return _short_page(request, directory, short.group(1) or "ru", short.group(2))
        listed = LIST_PATH.match(path) if mine else None
        if listed:
            return _list_page(request, directory, listed.group(1) or "ru", listed.group(2))
        profile = PROFILE_PATH.match(path) if mine else None
        if profile:
            return _profile_page(request, directory, profile.group(1) or "ru", profile.group(2))
        response = await call_next(request)
        if not mine or response.status_code != 404:
            return response
        try:
            page = await files.get_response(path.lstrip("/") or ".", request.scope)
        except HTTPException:
            return response
        if page.status_code in (301, 302, 307, 308):
            # «/faq» → «/faq/»: StaticFiles пишет абсолютный адрес со схемой, которую видит uvicorn, а за прокси
            # хостинга это http. Относительный адрес оставляет браузер на https.
            query = f"?{request.url.query}" if request.url.query else ""
            page.headers["location"] = f"{path}/{query}"
            return page
        page.headers["Cache-Control"] = _cache_control(path, page.media_type, page.status_code)
        return page


def _mount_admin(app: FastAPI, settings: Settings) -> None:
    """Админка живёт только под секретным путём. Путь пуст (не задан в .env) — ни роутов, ни статики: для сервера
    её нет, любой адрес отвечает 404 сайта."""
    base = "/" + settings.admin_path if settings.admin_path else ""
    app.state.admin_base = base
    if not base:
        return
    templates.env.globals["BASE"] = base           # шаблоны пишут `{{ BASE }}/…`; процесс один — админка одна
    app.mount(base + "/static", StaticFiles(directory=str(HERE / "static")), name="admin-static")
    app.include_router(admin_router, prefix=base)


# Путь, которого на сайте нет: запрос, которому админка «не положена», уходит на него и получает ту же 404, что и любой
# неизвестный адрес (тело, заголовки и код считает сам сайт, а не копия здесь).
MISSING_PATH = "/.missing"


ACCESS_HEADER = b"cf-access-jwt-assertion"
ORIG_PATH_KEY = "sonar_orig_path"    # исходный путь запроса, подменённого на MISSING_PATH (для редиректа с www)
CLIENT_IP_KEY = "sonar_client_ip"    # IP клиента из CF-Connecting-IP — его читает admin/web.py `_ip`


class AdminGuard:
    """Админка — только на своём хосте, остальные хосты и остальные пути своего хоста её не видят: 404 сайта без
    редиректов и подсказок. Хост сравнивается без порта и без учёта регистра. Задан `access` — на хосте админки
    запрос без верной подписи Cloudflare Access тоже получает 404 (вход мимо Cloudflare, прямо на IP хостинга)."""

    def __init__(self, app, base: str, host: str, access: AccessVerifier | None = None) -> None:
        self.app, self.base, self.host, self.access = app, base, host.lower(), access

    def _inside(self, path: str) -> bool:
        return path == self.base or path.startswith(self.base + "/")

    def _hidden(self, scope) -> bool:
        if not self.host:                  # хост не задан (локально, тесты) — ограничения только по пути нет
            return False
        asked = dict(scope["headers"]).get(b"host", b"").decode("latin-1").lower().split(":")[0]
        return self._inside(scope["path"]) != (asked == self.host)   # админка — только по своему хосту и наоборот

    @staticmethod
    def _missing(scope) -> dict:
        """Запрос уходит на несуществующий путь сайта; исходный путь — в state (редирект с www не должен выдавать разницу)."""
        state = {**scope.get("state", {}), ORIG_PATH_KEY: scope["path"]}
        return {**scope, "state": state, "path": MISSING_PATH, "raw_path": MISSING_PATH.encode()}

    async def _admitted(self, scope) -> dict | None:
        """Scope с IP клиента от Cloudflare, если подпись Access верна; иначе None."""
        headers = dict(scope["headers"])
        start = time.perf_counter()
        if not await self.access.verify(headers.get(ACCESS_HEADER, b"").decode("latin-1")):
            return None
        ip = headers.get(b"cf-connecting-ip", b"").decode("latin-1").strip()
        state = {**scope.get("state", {}), **({CLIENT_IP_KEY: ip} if ip else {})}
        return {**scope, "state": state, "sonar.access_verify_ms": (time.perf_counter() - start) * 1000}

    async def __call__(self, scope, receive, send):
        if scope["type"] in ("http", "websocket"):
            if self._hidden(scope):
                scope = self._missing(scope)
            elif self.access and self.host and self._inside(scope["path"]):
                scope = await self._admitted(scope) or self._missing(scope)
        await self.app(scope, receive, send)


def create_app(con: sqlite3.Connection, settings: Settings, status: Status | None = None,
               accounts: Accounts | None = None, bot_username: str = "SonarMusicApp",
               site: Path | None = None, updater: Updater | None = None,
               admin_access: AccessVerifier | None = None) -> FastAPI:
    """status и accounts — общие с ботом (`python -m sonar`): одни лимиты входа и одна сводка статуса.
    Без них (`python -m sonar.web`, тесты) — свои; `/api/status` тогда читает последние проверки из базы."""
    database_path = next((Path(row[2]) for row in con.execute("PRAGMA database_list") if row[1] == "main" and row[2]), None)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        # таймеры «хоста нет» живут в памяти: после перезапуска открытые комнаты берём на отсчёт заново (нужен цикл событий)
        rooms.watch_open(con, _app.state.hub)
        # сайт мог обновиться в sync.py ещё до запуска процесса: фоновый пинг IndexNow, только если версия сайта сменилась
        _app.state.indexnow_task = asyncio.create_task(indexnow.ping_on_start(site or site_dir(settings), con))
        traffic = _app.state.monitor_traffic
        monitor = asyncio.create_task(monitor_loop(_app, database_path, traffic, settings.data_dir)) if database_path and traffic else None
        rollout = asyncio.create_task(rollout_guard_loop(_app, database_path, settings.rollout_guard_mode)) if database_path else None
        reload_task = asyncio.create_task(_app.state.platega_live.run()) if _app.state.platega_live else None
        try:
            yield
        finally:
            if reload_task is not None:
                reload_task.cancel()
                await asyncio.gather(reload_task, return_exceptions=True)
            if rollout is not None:
                rollout.cancel()
                await asyncio.gather(rollout, return_exceptions=True)
            if monitor is not None:
                monitor.cancel()
                await asyncio.gather(monitor, return_exceptions=True)
            _app.state.indexnow_task.cancel()
            try:
                await _app.state.indexnow_task
            except (asyncio.CancelledError, Exception):  # noqa: BLE001 — остановка не должна падать из-за пинга
                pass

    app = FastAPI(title="Sonar", docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)
    app.state.con, app.state.settings = con, settings
    app.state.status = status or Status(con, settings.data_dir, settings)
    # Ключ Fernet есть всегда, кроме тестов: config.load() создаёт локальный, на сервере он в .env.
    app.state.accounts = accounts or Accounts(con, settings.fernet_key or Fernet.generate_key().decode())
    app.state.bot_username = bot_username
    # ключ временный (не из настроек и не от бота) — открытые адреса вебхуков не шифруем: после рестарта ключа не будет
    temp_key = accounts is None and not settings.fernet_key
    app.state.webhooks = webhooks.Webhooks(con, app.state.accounts.fernet, encrypt_old=not temp_key)  # доставка вебхуков (sonar/webhooks.py)
    app.state.on_telegram_linked = None  # бот ставит: «Успешно! Аккаунт привязан» после «Разрешить» в приложении
    app.state.hub = live.Hub()           # живые события ЛС и комнат (sonar/live.py)
    app.state.on_dm = None               # бот ставит: «новое сообщение» тем, у кого Sonar закрыт
    app.state.on_group = None            # бот ставит: пуш о групповом чате (упоминание / notify.group_chats)
    app.state.on_friend = None           # бот ставит: заявка в друзья / приняли (bot/handlers.py `friend_notice`)
    app.state.on_broadcast = None        # бот ставит: рассылка из админки (bot/people.py `broadcast`), → число получателей
    app.state.on_report = None           # бот ставит: переслать «Отправить лог» владельцу (logs.LogGroup.report)
    app.state.on_payment = None          # бот ставит: оплата / возврат — владельцу, оплатившему — ссылка в группу Deep
    app.state.on_sub_granted = None      # бот ставит: Deep выдана вручную / с баланса / местом — тому, кому выдали (bot/deep.py `sub_notice`)
    app.state.platega = (Platega(settings.platega_merchant_id, settings.platega_secret, settings.platega_base_url)
                         if settings.payments_enabled else None)  # оплата Sonar Deep (payments.py), без ключей — выкл.
    app.state.platega_live = LiveCredentials(app.state, settings.platega_env_path) if settings.platega_env_path else None
    kv_set(con, payments.ENABLED_KEY, "1" if settings.payments_enabled else "0")   # пределы клиентов — только с оплатой
    app.state.admin_auth = AdminAuth(con)
    app.state.github = builds.GitHub(os.getenv("GITHUB_TOKEN"))  # «Сборки» в админке
    app.state.updater = updater or Updater(settings.data_dir)       # «Сервер» в админке; без бота перезапуска нет
    # после «Обновить сайт» (админка, бот) — пинг IndexNow в фоне
    app.state.updater.on_site_updated = lambda: indexnow.ping(site or site_dir(settings), con)
    if app.state.admin_auth.ensure_factory():
        # Hosting logs may be forwarded. Give the operator a recovery command, not the credential.
        log.warning("Создан первый администратор. Задай пароль в консоли: python -m sonar.admin passwd "
                    "или выполни /admin в личном чате владельца с ботом, если он настроен")
    prefs.apply(con, settings)
    _mount_admin(app, settings)

    @app.get("/diag", include_in_schema=False)
    async def diag_page():
        return HTMLResponse(DIAG_PAGE, headers=DIAG_HEADERS)

    api.install(app)
    app.state.monitor_db_path = database_path
    app.state.monitor_traffic = monitoring.Traffic() if settings.monitor_enabled else None
    install_site(app, site or site_dir(settings))
    if app.state.admin_base:
        access = admin_access or (AccessVerifier(settings.admin_access_team, settings.admin_access_aud)
                                  if settings.admin_access_team and settings.admin_access_aud else None)
        app.add_middleware(AdminGuard, base=app.state.admin_base, host=settings.admin_host, access=access)
    install_security_headers(app)    # снаружи сайта и админки, но внутри журнала доступа
    install_access_log(app)          # последним — снаружи всех: видит и ответы сайта, а не их внутренние 404
    warm_site_addresses()            # адреса прокси ищутся в фоне до первых запросов, а не на них
    return app


# `PUT /player/state` по устройству (IOS_COMPACT Б2): каждый запрос в лог не пишем (раз в 10 с от каждого плеера),
# а раз в минуту — сколько дошло. Пропавшие строки = до сервера ничего не доходило; сравнить с журналом телефона.
STATE_LOG_S = 60
_state_seen: dict[str, tuple[float, int]] = {}


def _log_player_state(request: Request, status: int) -> None:
    device = getattr(request.state, "device", None)
    if not device or request.method != "PUT":
        return
    now = time.monotonic()
    seen = _state_seen.get(device)
    first, count = seen if seen else (now - STATE_LOG_S, 0)   # новое устройство — строка сразу
    count += 1
    if now - first < STATE_LOG_S:
        _state_seen[device] = (first, count)
        return
    _state_seen[device] = (now, 0)
    if len(_state_seen) > 1000:          # устройства, что пропали, не копятся вечно
        _state_seen.clear()
    log.info("HTTP %s PUT /api/player/state -> %s dev=%s: дошло %d%s", _ip(request), status, device, count,
             f" за {int(now - first)} с" if seen else " (первое)")


def _log_request(request: Request, status: int, started: float, sent: int, finished: bool) -> None:
    if request.url.path in QUIET:
        if request.url.path == "/api/player/state":
            _log_player_state(request, status)
        return
    ua = (request.headers.get("user-agent") or "-")[:UA_MAX]
    shown = "[админка]" if under_admin(request.app, request.url.path) else mask_poll_path(request.url.path)[:120]   # путь секретный
    log.info("HTTP %s %s %s -> %s %d мс %d Б%s ua=%s", _ip(request), request.method, shown, status,
             int((time.monotonic() - started) * 1000), sent, "" if finished else " ОБОРВАН", ua)


def install_access_log(app: FastAPI) -> None:
    """Строка в консоль на каждый запрос, когда тело ушло до конца или оборвалось: настоящий IP (за прокси), метод,
    путь без query (в нём бывают ключи), код, время до последнего байта, сколько байт ушло, начало User-Agent.
    Нужна, чтобы увидеть, доходят ли запросы до сервера и уходят ли ответы целиком: uvicorn при log_level=warning
    молчит. Заодно — счётчик запросов и монитор event loop для `/api/diag`."""

    @app.middleware("http")
    async def access_log(request: Request, call_next):
        diag.MONITOR.start(asyncio.get_running_loop())    # один раз на loop
        diag.REQUESTS.hit()
        started = time.monotonic()
        traffic = request.app.state.monitor_traffic
        path = request.scope.get("path", "")
        kind = "api" if path.startswith("/api/") else "download" if path.startswith("/downloads/") else None

        def finish(status: int, sent: int, finished: bool) -> None:
            if traffic is not None and kind is not None:
                route = getattr(request.scope.get("route"), "path", None)
                if route and kind == "api" and not route.startswith("/api/"):
                    route = f"/api{route}"
                try:
                    traffic.record(kind, route, status, time.monotonic() - started, registered=route is not None)
                except Exception:
                    pass
            _log_request(request, status, started, sent, finished)

        try:
            response = await call_next(request)
        except Exception:
            finish(500, 0, True)
            raise
        body = response.body_iterator

        async def counted():
            sent, finished = 0, False
            try:
                async for chunk in body:
                    sent += len(chunk)
                    yield chunk
                finished = True
            finally:
                finish(response.status_code, sent, finished)

        response.body_iterator = counted()
        notification = getattr(request.state, "support_notification", None)
        if notification is not None:
            if response.background is not None:
                notification.add_task(response.background)
            response.background = notification
        return response


def main() -> None:
    import uvicorn

    from .db import connect

    ap = argparse.ArgumentParser(description="Sonar: админка и API без бота")
    ap.add_argument("--demo", action="store_true", help="тестовая база data/demo.db с выдуманными данными")
    ap.add_argument("--port", type=int, default=None)
    args = ap.parse_args()
    # Локальный запуск на 127.0.0.1 — админка открыта по простому адресу, секретный путь и хост не нужны.
    s = replace(config.load(), admin_path="admin", admin_host="")
    path = s.data_dir / ("demo.db" if args.demo else "sonar.db")
    con = connect(path)
    if args.demo:
        from .admin.demo import seed
        seed(con)
        # Настройка демо не должна менять пароль основной базы; повторный запуск оставляет демо-пароль.
        if AdminAuth(con).ensure_factory():
            log.warning("Демо: задай пароль в консоли: python -m sonar.admin passwd --demo")
    port = args.port or s.port
    print(f"Админка: http://127.0.0.1:{port}/{s.admin_path}/  (база {path})")
    uvicorn.run(create_app(con, s), host="127.0.0.1", port=port, log_level="warning")


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    main()
