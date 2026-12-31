"""Обновления и файлы сборок с сервера (API.md §8, SERVER_PROMPT этап 7).

- `GET /api/updates/windows/<канал>.json` — формат `tauri-plugin-updater`. Канал из пути, а заголовок
  `X-Sonar-Channel` его перекрывает: адрес в `tauri.conf.json` один, канал выбирают в настройках.
- Три канала: **release** — то, что владелец выпустил всем; **beta** — подписчики с выданной бетой (`users.beta`);
  **dev** — аккаунты разработчиков (`users.dev` / `SONAR_DEV_USERS`). CI добавляет тег во входящие без выдачи, дальше — руками
  владельца (`builds.promote`). Запрошенный канал понижается до самого высокого из разрешённых человеку
  (`build_access.channels_for`, по `Authorization: Bearer`) — не 404. Лента Windows `latest.json` с GitHub — только dev.
- `GET /api/updates/ios/<канал>.json` — формат прежнего `updates/ios-update.json`.
- `GET /api/updates/android/<канал>.json` — те же поля, что у iPhone, но `apk_url` вместо `ipa_url` и `size` файла в байтах.
- `GET /api/updates/<платформа>/history?since=&channel=&lang=` — «Что нового» накопительно: сборки новее `since`.
- `GET /api/updates/manifest.plist` — манифест `itms-services` с теми же параметрами, что у `api.palera.in/genPlist`.
- `GET /api/builds/site` — версии для «Скачать» на сайте: те, что владелец отметил в админке, и текущая релизная; вошедшему
  на сайте с бетой или dev — ещё и текущие сборки его каналов (`channel`, ответ тогда `private, no-store`).
- `/downloads/<канал>/<файл>` — текущая сборка, `/downloads/<канал>/<тег>/<файл>` — конкретная (её адрес
  уходит в манифесты обновлений: подпись и файл всегда от одной сборки). Range и ETag — у `FileResponse`.

Нет сборки — JSON отвечает 404 (а не 204: на 404 tauri идёт к запасному адресу на GitHub), файлы — 302 на GitHub.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import time
from datetime import UTC, datetime
from urllib.parse import parse_qs, urlencode, urlsplit
from xml.sax.saxutils import escape

from fastapi import APIRouter, BackgroundTasks, Request
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse, Response

from .. import build_access, builds, ci_token, macos_installer, release_notes, sessions, subs, subscriber_beta, update_keys, update_signing, web_sessions
from ..builds import FILES, Build, BuildError
from ..db import now_ms, tx
from .deps import bearer
from .errors import ApiError

log = logging.getLogger("sonar.updates")

router = APIRouter(prefix="/updates", tags=["updates"])
builds_router = APIRouter(tags=["updates"])    # GET /api/builds/site — версии для сайта
downloads = APIRouter(prefix="/downloads", include_in_schema=False)

NO_CACHE = {"Cache-Control": "no-cache"}
SIGNED_CACHE = {"Cache-Control": "private, no-store"}
DECISION_TTL_MS = 15 * 60 * 1000
PLATFORM_BY_FILE = {name: platform for platform, name in FILES.items()}
MEDIA_TYPES = {"macos": "application/gzip", "android": "application/vnd.android.package-archive"}
BUNDLE_RE = re.compile(r"^[A-Za-z0-9.-]{1,100}$")
NAME_MAX = 64
VERSION_RE = re.compile(r"^[0-9A-Za-z.+-]{1,32}$")


BETA_CACHE_S = 300      # сборка CI на GitHub выходит на каждый пуш; раз в 5 минут для одного владельца достаточно


_NO = object()


def _viewer(request: Request):
    """Пользователь по необязательной сессии запроса — для беты и аудитории сборок. С `Authorization: Bearer` — сессия
    приложения (токен браузера не годится); без него — веб-сессия из cookie сайта (cookie `SameSite=Lax` ходит при
    переходе по ссылке «Скачать», так сборка канала отдаётся вошедшему на сайте человеку)."""
    cached = getattr(request.state, "viewer", _NO)
    if cached is not _NO:
        return cached
    st = request.app.state
    token = bearer(request)
    if token:
        s = sessions.app_session(st.con, token)
    else:
        cookie = request.cookies.get(web_sessions.COOKIE)
        s = sessions.web_by_token(st.con, cookie) if cookie else None
    request.state.viewer = st.accounts.by_id(s.user_id) if s else None
    return request.state.viewer


def _viewer_id(request: Request) -> str | None:
    user = _viewer(request)
    return user.id if user is not None else None


def _channels(request: Request) -> list[str]:
    """Каналы зрителя запроса (`build_access.channels_for`), один раз на запрос."""
    cached = getattr(request.state, "channels", None)
    if cached is None:
        cached = request.state.channels = build_access.channels_for(request.app.state.con, _viewer(request))
    return cached


def _clamp(request: Request, chan: str) -> str:
    """Запрошенный канал → самый высокий из разрешённых, не выше запрошенного (dev → beta → release). Старые клиенты с
    включённым «Бета» и чужие запросы dev получают то, что им положено, а не 404."""
    allowed = _channels(request)
    return next((c for c in reversed(builds.CHANNELS) if builds.RANK[c] <= builds.RANK[chan] and c in allowed), "release")


def _channel(request: Request, path_channel: str) -> str:
    """Канал из заголовка или пути, понижённый до разрешённого человеку."""
    chan = builds.channel_of(request.headers.get("x-sonar-channel")) or builds.channel_of(path_channel)
    if chan is None:
        raise ApiError(404, "not_found", "Нет такого канала")
    return _clamp(request, chan)


def _feed_ok(data) -> bool:
    if not isinstance(data, dict):
        return False
    win = (data.get("platforms") or {}).get("windows-x86_64")
    return isinstance(data.get("version"), str) and isinstance(win, dict) and bool(win.get("url")) and bool(win.get("signature"))


async def _github_feed(request: Request, platform: str) -> dict | None:
    """Лента GitHub, кроме версии сборки на паузе (на GitHub может лежать именно она, лента отдаётся как есть, подпись не наша)."""
    feed = await _github_feed_raw(request, platform)
    if feed is not None and builds.is_version_paused(request.app.state.con, platform, feed.get("version")):
        return None
    return feed


async def _github_feed_raw(request: Request, platform: str) -> dict | None:
    """Бета с GitHub: `latest.json` Windows как есть (CI публикует его сам), кэш на 5 минут. У iPhone и Android ленты нет — None.
    GitHub не ответил или ответ не тот — None (дальше пробуем сборки из админки)."""
    url = builds.BETA_FEEDS.get(platform)
    if url is None:
        return None
    st = request.app.state
    cache = getattr(st, "beta_cache", None)
    if cache is None:
        cache = st.beta_cache = {}
    hit = cache.get(platform)
    if hit and time.monotonic() - hit[0] < BETA_CACHE_S:
        return hit[1]
    try:
        data = await st.github.json_file(url)
    except BuildError as err:
        log.warning("бета %s: GitHub не отдал %s", platform, err.code)
        return hit[1] if hit else None            # старый ответ лучше, чем «обновлений нет»
    if not _feed_ok(data):
        log.warning("бета %s: на GitHub не тот формат", platform)
        return hit[1] if hit else None
    cache[platform] = (time.monotonic(), data)
    return data


def _lang(request: Request) -> str:
    return request.query_params.get("lang") or request.headers.get("x-sonar-lang") or ""


def _current(request: Request, platform: str, chan: str) -> Build:
    b = builds.current(request.app.state.con, platform, chan, _viewer_id(request))
    if b is None:
        raise ApiError(404, "not_found", "Сборок в этом канале пока нет")
    return b


# Подписанная ссылка на закрытую сборку (бета, dev, аудитория) живёт полчаса: клиент берёт её из свежей проверки прямо
# перед скачиванием. Права и отзыв сборки сервер всё равно проверяет заново при каждом запросе файла (`_may_download`).
LINK_TTL_MS = 30 * 60 * 1000
_SIG = re.compile(r"[0-9a-f]{32}")


def _feed_cache(b: Build) -> dict:
    """В ленте закрытой сборки — личная подписанная ссылка: такой ответ не хранит никакой кэш."""
    return SIGNED_CACHE if _closed(b) else NO_CACHE


def _closed(b: Build) -> bool:
    """Файл не для всех: бета и dev (по правам на канал) или сборка с аудиторией / процентом людей / для Deep."""
    return b.channel != "release" or bool(b.audience) or b.rollout is not None or b.deep


def _link_key(request: Request) -> bytes:
    st = request.app.state
    key = getattr(st, "download_key", None)
    if key is None:
        fernet = getattr(st.settings, "fernet_key", "")
        # из ключа сервера — ссылки переживают перезапуск; нет ключа (тесты) — случайный на процесс
        key = st.download_key = hashlib.sha256(b"sonar-downloads:" + fernet.encode()).digest() if fernet else secrets.token_bytes(32)
    return key


def _sign(request: Request, b: Build, user_id: str, exp: int) -> str:
    msg = f"{b.channel}/{b.tag}/{user_id}/{exp}".encode()
    return hmac.new(_link_key(request), msg, hashlib.sha256).hexdigest()[:32]


_SELECTION_SCOPE = "owner-selection:"
_SUBSCRIBER_SCOPE = "reviewed-subscriber:"


def file_url(request: Request, b: Build, *, owner_selection: bool = False, reviewed: bool = False) -> str:
    """Адрес файла для манифеста обновления. Закрытая сборка — с подписью на полчаса (`?u=&e=&s=`): iPhone качает ipa без
    сессии, а ссылка из ответа уходит только тому, кому сборка видна."""
    url = f"{request.app.state.settings.site_url}/downloads/{b.channel}/{b.tag}/{FILES[b.platform]}"
    uid = _viewer_id(request)
    if not _closed(b) or uid is None:
        return url
    if reviewed:
        uid = _SUBSCRIBER_SCOPE + uid
    elif owner_selection:
        uid = _SELECTION_SCOPE + uid  # отдельное назначение в той же подписанной ссылке
    exp = now_ms() + LINK_TTL_MS
    return f"{url}?{urlencode({'u': uid, 'e': exp, 's': _sign(request, b, uid, exp)})}"


def _may_download(request: Request, b: Build) -> bool:
    """Открытая сборка — всем; закрытая — по подписи из `file_url` или по сессии, если сборка этому пользователю видна."""
    if not _closed(b):
        return True
    q = request.query_params
    uid, exp, sig = q.get("u", ""), q.get("e", ""), q.get("s", "")
    verified = bool(uid and exp.isascii() and exp.isdigit() and len(exp) <= 15 and _SIG.fullmatch(sig)
                    and int(exp) > now_ms() and hmac.compare_digest(sig, _sign(request, b, uid, int(exp))))
    if uid.startswith(_SUBSCRIBER_SCOPE):
        ident = uid.removeprefix(_SUBSCRIBER_SCOPE)
        return bool(verified and subscriber_beta.is_published(request.app.state.con, b)
                    and _subscriber(request, ident) is not None)
    if uid.startswith(_SELECTION_SCOPE):
        ident = uid.removeprefix(_SELECTION_SCOPE)
        return bool(verified and b.channel == "dev" and b.published_by != "ci"
                    and _selected(request, b, "dev") and _owner_visible(request, b, ident))
    if verified:
        return _visible(request, b, uid)
    viewer = _viewer_id(request)
    return viewer is not None and _visible(request, b, viewer)


def _subscriber(request: Request, uid: str):
    con = request.app.state.con
    active = con.execute("SELECT 1 FROM users WHERE id=? AND banned=0", (uid,)).fetchone()
    return subs.effective(con, uid, now_ms()) if active else None


def _app_viewer(request: Request):
    token = bearer(request)
    session = sessions.app_session(request.app.state.con, token) if token else None
    return request.app.state.accounts.by_id(session.user_id) if session else None


def _owner_visible(request: Request, b: Build, uid: str) -> bool:
    from ..installed_build_access import is_owner
    st = request.app.state
    user = st.accounts.by_id(uid)
    active = st.con.execute("SELECT 1 FROM users WHERE id=? AND banned=0", (uid,)).fetchone()
    return bool(active and is_owner(user, st.settings.owner_tg_id) and builds.visible_to(b, uid, st.con))


def _visible(request: Request, b: Build, uid: str) -> bool:
    user = request.app.state.accounts.by_id(uid)
    if user is None:
        return False
    if b.channel == "dev" and _selected(request, b, "dev"):
        return _owner_visible(request, b, uid)
    if b.channel not in build_access.channels_for(request.app.state.con, user):
        return False                              # канал закрыт человеку — аудитория и процент его не открывают
    return builds.visible_to(b, uid, request.app.state.con)   # люди, процент, Deep (у кого действует сейчас)


def _iso(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


def _feed_newer(feed: dict, b: Build | None) -> bool:
    """Dev: лента Windows с GitHub новее сборки на сервере? (CI объявляет сборки и сюда — `POST /updates/ci`.)"""
    if b is None:
        return True
    try:
        date = datetime.fromisoformat(feed["pub_date"])
        return date.tzinfo is not None and int(date.timestamp() * 1000) > b.published_at
    except (KeyError, TypeError, ValueError, OverflowError, OSError):
        return False


def _selected(request: Request, b: Build, chan: str) -> bool:
    return builds.selected_id(request.app.state.con, b.platform, chan) == b.id


def _installed_at(request: Request, platform: str, chan: str) -> int | None:
    con = request.app.state.con
    if platform in builds.DESKTOP:
        version = request.headers.get("x-sonar-installed", "")
        if not version or len(version) > 80:
            return None
        tag = f"{platform}-v{version}"
    else:
        installed = request.query_params.get("installed", "")
        if not installed.isascii() or not installed.isdigit() or len(installed) > 10:
            return None
        tag = f"{platform}-build-{installed}"
    uid = _viewer_id(request)
    return min((b.published_at for c in builds.CHANNELS if builds.RANK[c] <= builds.RANK[chan]
                and (b := builds.pinned(con, platform, c, tag, any_state=True)) is not None
                and builds.visible_to(b, uid, con)), default=None)


def _installed_published_at(con, platform: str, tag: str) -> int | None:
    """Дата выпуска установленной сборки: подписанная запись, иначе самая ранняя строка `builds` с этим тегом
    (сборки до подписи в `update_artifacts` не попадают). `None` — сборка серверу неизвестна."""
    row = con.execute("SELECT published_at FROM update_artifacts WHERE tag = ?", (tag,)).fetchone()
    if row is not None:
        return row["published_at"]
    row = con.execute("SELECT MIN(published_at) AS at FROM builds WHERE platform = ? AND tag = ?",
                      (platform, tag)).fetchone()
    return row["at"]


def _dates(request: Request, b: Build, chan: str) -> dict:
    result = {"published_at": b.published_at, "pinned": _selected(request, b, chan)}
    if "installed" in request.query_params:
        result["installed_at"] = _installed_at(request, b.platform, chan)
    return result


def _update_scope(platform: str, channel: str, user_id: str | None, installed: str | None = None) -> str:
    account = "guest" if user_id is None else f"account:{user_id}"
    scope = f"sonar-update-v1\0{account}\0{platform}\0{channel}"
    if installed is not None:
        scope += f"\0{installed}"
    return hashlib.sha256(scope.encode()).hexdigest()


def _signed_revision(con, scope: str, target: str) -> int:
    with tx(con):
        return con.execute(
            "INSERT INTO update_decisions (scope, target, revision) VALUES (?, ?, 1) "
            "ON CONFLICT (scope) DO UPDATE SET revision = update_decisions.revision + (target != excluded.target), "
            "target = excluded.target RETURNING revision",
            (scope, target),
        ).fetchone()[0]


@router.get("/signed/{platform}/{channel}.json")
async def signed_update(request: Request, platform: str, channel: str, installed: str):
    """Лента для клиентов с проверкой подписей. Выбор канала такой же, как в прежней ленте."""
    return _signed_response(request, platform, channel, installed, exact_owner=False)


@router.get("/selected/{platform}/dev.json")
async def selected_dev_update(request: Request, platform: str, installed: str):
    """Только выбранный владельцем файл; отсутствие выбора не заменяется GitHub latest или другой лентой."""
    return _signed_response(request, platform, "dev", installed, exact_owner=True)


@router.get("/reviewed/{platform}/beta.json")
async def reviewed_beta_update(request: Request, platform: str, installed: str):
    """Проверка по выбору подписчика на устройстве; не смешивается со списком частных кандидатов."""
    return _signed_response(request, platform, "beta", installed, exact_owner=False, reviewed=True)


@router.get("/capabilities")
async def update_capabilities(request: Request):
    viewer = _app_viewer(request)
    return JSONResponse({"reviewed_beta": bool(viewer and _subscriber(request, viewer.id))}, headers=SIGNED_CACHE)


def _signed_response(request: Request, platform: str, channel: str, installed: str, *, exact_owner: bool, reviewed: bool = False):
    if platform not in FILES or channel not in builds.CHANNELS:
        return Response(status_code=404, headers=SIGNED_CACHE)
    tag = f"{platform}-v{installed}" if platform in builds.DESKTOP else f"{platform}-build-{installed}"
    if (len(tag) > 96 or not update_signing.TAG_RE.fullmatch(tag)
            or (platform in builds.BUILD_NUMBERED and str(int(installed)) != installed)):
        return Response(status_code=400, headers=SIGNED_CACHE)

    st = request.app.state
    grant = None
    if exact_owner or reviewed:
        from ..installed_build_access import is_owner
        viewer = _app_viewer(request)
        if reviewed:
            grant = _subscriber(request, viewer.id) if viewer else None
        if (exact_owner and not is_owner(viewer, st.settings.owner_tg_id)) or (reviewed and grant is None):
            return Response(status_code=403, headers=SIGNED_CACHE)
        request.state.viewer = viewer
    try:
        trusted = update_keys.artifact_keys()
        key = update_keys.decision_key()
    except update_signing.SigningError:
        log.error("Не удалось подключить ключи для подписанной ленты")
        return Response(status_code=503, headers=SIGNED_CACHE)
    if not trusted or key is None:
        return Response(status_code=503 if exact_owner or reviewed else 404, headers=SIGNED_CACHE)

    uid = _viewer_id(request)
    chan = channel if exact_owner or reviewed else _clamp(request, channel)
    scope = _update_scope(platform, channel, uid)
    with tx(st.con):
        if reviewed:
            b = subscriber_beta.newest(st.con, platform)
        elif exact_owner:
            ident = builds.selected_id(st.con, platform, "dev")
            b = builds.get(st.con, ident) if ident else None
            if (not b or b.platform != platform or b.channel != "dev" or b.revoked or b.removed
                    or b.published_by == "ci" or builds.is_paused(st.con, b.id)
                    or not builds.visible_to(b, uid, st.con)):
                b = None
        else:
            b = builds.current(st.con, platform, chan, uid)
        if b is None:
            _signed_revision(st.con, scope, "")
            return Response(status_code=204, headers=SIGNED_CACHE)
        row = st.con.execute("SELECT envelope FROM update_artifacts WHERE tag = ?", (b.tag,)).fetchone()
        if row is None:
            _signed_revision(st.con, scope, "")
            return Response(status_code=503 if exact_owner or reviewed else 204, headers=SIGNED_CACHE)
        envelope = row["envelope"]
        try:
            meta = update_signing.verify_artifact(envelope, trusted)
            if (meta["id"], meta["platform"], meta["sha256"], meta["size"], meta["published_at"]) != (
                b.tag, b.platform, b.sha256, b.size, b.published_at
            ):
                raise update_signing.SigningError("Не совпадают метаданные файла")
        except update_signing.SigningError:
            _signed_revision(st.con, scope, "")
            return Response(status_code=503 if exact_owner or reviewed else 204, headers=SIGNED_CACHE)

        selected = not reviewed and _selected(request, b, chan)
        # Native v1 clients key replay protection by account/platform/wire channel. Keep one monotonically
        # increasing ledger across private/reviewed beta (not two revision sequences with the same audience).
        # Even if the file is identical, a reviewed decision uses a different purpose-bound download URL.
        revision_target = [b.channel, b.tag, b.sha256, selected, b.minimum]
        if reviewed:
            revision_target.append("reviewed-subscriber")
        target = json.dumps(revision_target, separators=(",", ":"))
        revision = _signed_revision(st.con, scope, target)
        if b.tag == tag or (platform == "android" and int(installed) >= b.build):
            return Response(status_code=204, headers=SIGNED_CACHE)
        if not selected and platform != "android":
            # Откат в обычном режиме не предлагаем; установленная сборка неизвестна серверу — тоже.
            installed_at = _installed_published_at(st.con, platform, tag)
            if installed_at is None or installed_at >= b.published_at:
                return Response(status_code=204, headers=SIGNED_CACHE)
        mandatory = False
        if b.minimum is not None and not selected:
            if platform in builds.DESKTOP:
                mandatory = builds.windows_key(installed) < builds.windows_key(b.minimum)
            else:
                mandatory = int(installed) < int(b.minimum)
        decision = {
            "platform": platform, "artifact_id": b.tag, "sha256": b.sha256, "channel": channel,
            "audience": _update_scope(platform, channel, uid, installed),
            "mode": "pinned" if selected else "normal", "mandatory": mandatory,
            "revision": revision, "expires_at": min(now_ms() + DECISION_TTL_MS, grant.ends_at) if grant else now_ms() + DECISION_TTL_MS,
            "url": file_url(request, b, owner_selection=exact_owner, reviewed=reviewed),
        }
        try:
            update_signing.validate_download_url(decision, st.settings.site_url)
            token = update_signing.sign_decision(decision, key)
        except update_signing.SigningError:
            log.error("Не удалось сформировать подписанное решение")
            return Response(status_code=503, headers=SIGNED_CACHE)

    body = {"artifact": envelope, "decision": token, "version": b.version, "notes": b.notes_for(_lang(request))}
    if b.signature:
        body["signature"] = b.signature
    if sections := b.sections_for(_lang(request), platform):
        body["sections"] = sections
    return _app_feed(request, body, platform, SIGNED_CACHE, build=b, installed=installed)


def _app_feed(request: Request, body: dict, platform: str, headers: dict, *, build: Build | None = None,
              installed: str | None = None) -> JSONResponse:
    """Personalize only display text after the existing access/target decision."""
    if installed is None:
        installed = (request.headers.get("x-sonar-installed") if platform in builds.DESKTOP
                     else request.query_params.get("installed"))
    if installed is None:
        return JSONResponse(body, headers=headers)
    if build:
        version, target = build.display_version, build.tag
    else:  # Older dev manifest from GitHub: no database row, never use its arbitrary body.
        version = str(body.get("version") or "").split("+", 1)[0]
        target = (f"{platform}-v{body.get('version')}" if platform in builds.DESKTOP
                  else f"{platform}-build-{body.get('build')}")
    start = f"{platform}-v{installed}" if platform in builds.DESKTOP else f"{platform}-build-{installed}"
    notes = release_notes.build_range(platform, start, target, version,
                                      public=bool(build and build.channel == "release"))
    lang = _lang(request).lower()[:2]
    text = notes.get(lang) or notes.get("en") or notes.get("ru", "")
    body = {**body, "notes": text, "notes_scope": "installed_range"}
    body.pop("sections", None)
    if sections := builds.note_sections(text):
        body["sections"] = sections
    # Настольные клиенты передают установленную версию в заголовке.
    private = {**headers, "Cache-Control": "private, no-store"}
    response = JSONResponse(body, headers=private)
    # The iPhone accepts at most 64 KiB for the whole signed envelope. Text is
    # optional: never make an otherwise valid update un-installable after many skips.
    if len(response.body) > 64 * 1024:
        body.pop("sections", None)  # Can be reconstructed from the identical notes string.
        response = JSONResponse(body, headers=private)
        if len(response.body) > 64 * 1024:
            body.update(notes="", notes_omitted="too_long")
            response = JSONResponse(body, headers=private)
    return response


async def _dev_feed(request: Request, platform: str, chan: str) -> dict | None:
    if chan != "dev":
        return None
    feed = await _github_feed(request, platform)
    if feed is None:
        return None
    b = builds.current(request.app.state.con, platform, chan, _viewer_id(request))
    return feed if (not b or not _selected(request, b, chan)) and _feed_newer(feed, b) else None


@router.get("/windows/{channel}.json")
async def windows_update(request: Request, channel: str):
    chan = _channel(request, channel)
    if feed := await _dev_feed(request, "windows", chan):
        return _app_feed(request, feed, "windows", NO_CACHE)
    return _desktop_update(request, "windows", chan, ("windows-x86_64",))


@router.get("/macos/{channel}.json")
async def macos_update(request: Request, channel: str):
    # Один пакет Tauri universal2 с общей подписью для двух архитектур.
    return _desktop_update(request, "macos", _channel(request, channel), ("darwin-aarch64", "darwin-x86_64"))


def _desktop_update(request: Request, platform: str, chan: str, targets: tuple[str, ...]):
    b = _current(request, platform, chan)
    if not b.signature:
        return Response(status_code=204, headers=NO_CACHE)
    selected = _selected(request, b, chan)
    if not selected and (_installed_at(request, platform, chan) or 0) >= b.published_at:
        return Response(status_code=204, headers=NO_CACHE)
    url = file_url(request, b)
    if selected:
        # Tauri exposes the platform URL but no custom fields in the Rust comparator.
        url += ("&" if "?" in url else "?") + "sonar_selected=1"
    body = {"version": b.version, "notes": b.notes_for(_lang(request)), "pub_date": _iso(b.published_at),
            "platforms": {target: {"signature": b.signature, "url": url} for target in targets}}
    if selected:
        body["pinned"] = True
    if b.minimum and not selected:
        body["minimum_version"] = b.minimum   # tauri-plugin-updater лишнее поле не трогает; ПК читает его из rawJson
    if sections := b.sections_for(_lang(request)):
        body["sections"] = sections           # то же `notes` по разделам added / changed / fixed; ПК читает из rawJson
    return _app_feed(request, body, platform, _feed_cache(b), build=b)


@router.get("/ios/{channel}.json")
async def ios_update(request: Request, channel: str):
    chan = _channel(request, channel)
    if feed := await _dev_feed(request, "ios", chan):
        return _app_feed(request, feed, "ios", NO_CACHE)
    b = _current(request, "ios", chan)
    site = request.app.state.settings.site_url
    body = {**_dates(request, b, chan), "enabled": True, "build": b.build, "version": b.version, "minimum_build": int(b.minimum or 0),
            "title": f"Sonar {b.version}", "notes": b.notes_for(_lang(request)), "ipa_url": file_url(request, b),
            "url": f"{site}/#download"}
    if sections := b.sections_for(_lang(request)):
        body["sections"] = sections           # то же `notes` по разделам added / changed / fixed
    return _app_feed(request, body, "ios", _feed_cache(b), build=b)


@router.get("/android/{channel}.json")
async def android_update(request: Request, channel: str):
    """Лента Android — как у iPhone (номер сборки, `minimum_build`), файл — `apk_url`, плюс `size` в байтах."""
    chan = _channel(request, channel)
    b = _current(request, "android", chan)
    site = request.app.state.settings.site_url
    body = {**_dates(request, b, chan), "enabled": True, "build": b.build, "version": b.version, "minimum_build": int(b.minimum or 0),
            "title": f"Sonar {b.version}", "notes": b.notes_for(_lang(request)), "apk_url": file_url(request, b),
            "size": b.size, "url": f"{site}/#download"}
    if sections := b.sections_for(_lang(request)):
        body["sections"] = sections
    return _app_feed(request, body, "android", _feed_cache(b), build=b)


def _since(platform: str, raw: str | None) -> tuple[int, ...] | None:
    """`since` — установленная версия клиента: Windows `0.3.12`, iPhone и Android — номер сборки. Нет — вся хранимая история."""
    raw = (raw or "").strip()
    if not raw:
        return None
    if platform in builds.BUILD_NUMBERED:
        if not raw.isascii() or not raw.isdigit() or len(raw) > 9:
            raise ApiError(400, "bad_request", "since: номер сборки")
        return (int(raw),)
    if not VERSION_RE.match(raw) or not re.search(r"\d", raw):
        raise ApiError(400, "bad_request", "since: версия вида 0.3.12")
    # тот же ключ (X, Y, Z, N), что у сборок (`builds.windows_key`), иначе `0.1.10` < `0.1.10+0` и своя версия попадёт в историю
    return builds.windows_key(raw)


@router.get("/{platform}/history")
async def history(request: Request, platform: str, since: str = "", channel: str = "release", steps: str = ""):
    """История изменений для «Что нового»: сборки новее `since` и не новее текущей для канала, новые сверху, не больше 50.
    Без авторизации, как соседние ответы; бета — как в `/<платформа>/<канал>.json` (чужим отвечает релизом). Описание —
    на языке `lang` (или `X-Sonar-Lang`), `sections` — то же по разделам added / changed / fixed, если в тексте есть заголовки."""
    if platform not in FILES:
        raise ApiError(404, "not_found", "Нет такой платформы")
    chan = _channel(request, channel)
    lang = _lang(request)
    items = []
    visible = builds.history(request.app.state.con, platform, chan, _viewer_id(request), _since(platform, since))
    scoped = steps == "1" or chan in ("beta", "dev")
    for index, b in enumerate(visible):
        if scoped:
            prior = visible[index + 1] if index + 1 < len(visible) else None
            if prior:
                card = release_notes.build_range(platform, prior.tag, b.tag, b.display_version, public=b.channel == "release")
            else:
                card = release_notes.candidate_notes(platform, b.display_version, b.tag)
            if not card and b.channel == "release":
                card = release_notes.archived_public_notes(platform, b.display_version, b.tag)
            text = card.get(lang.lower()[:2]) or card.get("en") or card.get("ru", "")
            sections = builds.note_sections(text)
        else:
            text = b.notes_for(lang)
            sections = b.sections_for(lang, platform)
        item = {"version": b.version, "build": b.build, "published_at": b.published_at, "notes": text}
        if sections:
            item["sections"] = sections
        items.append(item)
    return JSONResponse({"items": items, **({"notes_scope": "steps"} if scoped else {})}, headers=NO_CACHE)


SITE_CACHE = "public, max-age=300"


def _site_sections(b: Build) -> dict[str, dict[str, list[str]]]:
    """`notes` по языкам → разделы по языкам; язык без заголовков разделов в ответ не попадает."""
    return {lang: found for lang, text in b.display_notes().items() if (found := builds.note_sections(text, b.platform))}


def _site_item(request: Request, b: Build, is_current: bool) -> dict:
    return {"tag": b.tag, "version": b.version, "published_at": b.published_at, "size": b.size, "notes": b.display_notes(),
            **({"sections": sections} if (sections := _site_sections(b)) else {}),
            "url": file_url(request, b), "current": is_current, "channel": b.channel}


def _viewer_channel_builds(request: Request, platform: str) -> list[Build]:
    """Текущие сборки закрытых каналов зрителя (кроме release), от старшего канала к младшему. Сборку берём так же, как
    лента обновлений (`builds.current` с учётом аудитории и процента этого человека); если «текущая» канала — сборка
    младшего канала (она выпущена позже), её не дублируем: она уже в списке своего канала."""
    uid = _viewer_id(request)
    found: list[Build] = []
    for chan in _channels(request):
        if chan == "release":
            continue
        b = builds.current(request.app.state.con, platform, chan, uid)
        if b is not None and b.channel == chan:
            found.append(b)
    return found


@router.get("/access/{platform}/{build}")
async def installed_access(request: Request, platform: str, build: str, tag: str | None = None):
    """Сам клиент передаёт свою идентичность из сборки, а не канал, выбранный в настройках."""
    from .. import installed_build_access as access
    target = access.identity(platform, build, tag)
    if target is None:
        raise ApiError(400, "bad_build", "Некорректная сборка")
    st = request.app.state
    result = access.decide(st.con, platform, *target, _app_viewer(request), owner_tg_id=st.settings.owner_tg_id, now=now_ms())
    return JSONResponse(result, headers=SIGNED_CACHE)


@builds_router.get("/builds/site")
async def site_builds(request: Request, response: Response, background_tasks: BackgroundTasks):
    """Версии для «Скачать» на сайте. Гость — только релизные сборки для всех (не отозванные, без аудитории и процента):
    отмеченные владельцем в админке и всегда текущая; новые сверху. Вошедшему на сайте с бетой или dev — сверху ещё текущая
    сборка каждого его канала (`channel`, `current: true`, ссылка с подписью для закрытой). `channels` — каналы зрителя
    от старшего к младшему."""
    con = request.app.state.con
    channels = _channels(request)
    body: dict = {}
    # Пакет автообновления Mac не является установочным образом для сайта.
    for platform in builds.FALLBACK:
        own = [_site_item(request, b, True) for b in _viewer_channel_builds(request, platform)]
        body[platform] = own + [_site_item(request, b, is_current) for b, is_current in builds.site_builds(con, platform)]
    # Manual installer only after verified backfill; never advertise the
    # updater tarball, private audience, or an unverified/missing DMG.
    installer = macos_installer.cached(con, request.app.state.settings.data_dir)
    body["macos"] = []
    if installer is None:
        _schedule_macos_warm(request.app.state, background_tasks)
    if installer is not None:
        item = _site_item(request, installer.build, True)
        item["url"] = f"{request.app.state.settings.site_url}/downloads/release/Sonar.dmg"
        item["size"] = installer.size
        body["macos"] = [item]
    body["channels"] = channels
    # ответ зависит от зрителя только если ему открыто больше релиза: иначе тело как у гостя
    # An eligible but still warming Mac item must not be cached absent for five minutes.
    pending_mac = installer is None and macos_installer.public_release(con, request.app.state.settings.data_dir) is not None
    response.headers["Cache-Control"] = ("public, max-age=15" if pending_mac else SITE_CACHE) if channels == ["release"] else "private, no-store"
    return body


def _manifest_ipa_ok(request: Request, url: str) -> bool:
    """Ставим только своё: ipa с локального сервера приложения (установка после переподписи) или наш /downloads."""
    parts = urlsplit(url)
    if parts.scheme == "http" and parts.hostname == "127.0.0.1" and parts.port:
        return True
    site = urlsplit(request.app.state.settings.site_url)
    # query — только подпись закрытой сборки (`u`, `e`, `s` из `file_url`)
    query_ok = not parts.query or set(parse_qs(parts.query)) <= {"u", "e", "s"}
    return (parts.scheme == "https" and parts.netloc == site.netloc and parts.path.startswith("/downloads/")
            and query_ok and ".." not in parts.path)


@router.get("/manifest.plist")
async def manifest(request: Request, fetchurl: str = "", bundleid: str = "com.folzy.sonar", name: str = "Sonar",
                   version: str = "0"):
    if not _manifest_ipa_ok(request, fetchurl):
        raise ApiError(400, "bad_request", "fetchurl: только 127.0.0.1 или /downloads этого сервера")
    if not BUNDLE_RE.match(bundleid) or not VERSION_RE.match(version) or not 0 < len(name) <= NAME_MAX:
        raise ApiError(400, "bad_request", "Неверные bundleid, version или name")
    e = lambda v: escape(v, {'"': "&quot;"})  # noqa: E731
    body = f"""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>items</key><array><dict>
<key>assets</key><array><dict><key>kind</key><string>software-package</string><key>url</key><string>{e(fetchurl)}</string></dict></array>
<key>metadata</key><dict><key>bundle-identifier</key><string>{e(bundleid)}</string><key>bundle-version</key><string>{e(version)}</string><key>kind</key><string>software</string><key>title</key><string>{e(name)}</string></dict>
</dict></array></dict></plist>
"""
    return Response(body, media_type="application/xml", headers={"Cache-Control": "no-store"})


# ---- файлы ----

def _send(request: Request, b: Build) -> Response:
    path = builds.file_path(request.app.state.settings.data_dir, b)
    if not path.is_file():
        return Response(status_code=404)
    return FileResponse(path, media_type=MEDIA_TYPES.get(b.platform, "application/octet-stream"), filename=FILES[b.platform],
                        headers={"Cache-Control": "private, no-store" if _closed(b) else "no-cache"})


def _platform(name: str) -> str:
    platform = PLATFORM_BY_FILE.get(name)
    if platform is None:
        raise ApiError(404, "not_found", "Нет такого файла")
    return platform


MAC_INSTALLER_RETRY_S = 60
MAC_INSTALLER_TIMEOUT_S = 90


def _macos_key(st):
    b = macos_installer.public_release(st.con, st.settings.data_dir)
    pin = macos_installer.authorized_pin(st.con, b) if b is not None else None
    return (b.tag, pin["sha256"]) if pin is not None else None


def _macos_lock(st):
    lock = getattr(st, "macos_installer_lock", None)
    if lock is None:
        lock = st.macos_installer_lock = asyncio.Lock()
    return lock


def _macos_cooling(st, key) -> bool:
    failed = getattr(st, "macos_installer_failure", None)
    return failed is not None and failed[0] == key and time.monotonic() < failed[1]


async def _load_macos_installer(st):
    # Fast cached requests never wait behind an upstream cache fill.
    if ready := macos_installer.cached(st.con, st.settings.data_dir):
        return ready
    key = _macos_key(st)
    if key is None:
        return None
    try:
        # A single absolute budget covers waiting for the lock and the
        # download. Timeout conversion happens here, where the attempted
        # identity is available for the negative retry cooldown.
        async with asyncio.timeout(MAC_INSTALLER_TIMEOUT_S):
            async with _macos_lock(st):
                if ready := macos_installer.cached(st.con, st.settings.data_dir):
                    return ready
                key = _macos_key(st)
                if key is None:
                    return None
                if _macos_cooling(st, key):
                    raise BuildError("github")
                try:
                    return await macos_installer.ensure(st.con, st.settings.data_dir, st.github)
                except (BuildError, OSError, ValueError, TypeError):
                    st.macos_installer_failure = (key, time.monotonic() + MAC_INSTALLER_RETRY_S)
                    raise
    except TimeoutError:
        if key is not None:
            st.macos_installer_failure = (key, time.monotonic() + MAC_INSTALLER_RETRY_S)
        raise


async def _warm_macos_installer(st):
    try:
        # A site request sends its response first. The single bounded
        # background fill shares the same cooldown and lock as GET/HEAD.
        await _load_macos_installer(st)
    except (BuildError, OSError, ValueError, TypeError, TimeoutError):
        log.warning("Не удалось подготовить публичный установщик macOS")
    finally:
        st.macos_installer_warming = False


def _schedule_macos_warm(st, tasks: BackgroundTasks):
    key = _macos_key(st)
    if key is None or _macos_cooling(st, key) or getattr(st, "macos_installer_warming", False):
        return
    st.macos_installer_warming = True
    tasks.add_task(_warm_macos_installer, st)


@downloads.api_route("/release/Sonar.dmg", methods=["GET", "HEAD"])
async def download_macos_installer(request: Request):
    """Server-hosted manual installer. This is intentionally a fixed public
    path, independent of viewer/channel overrides or signed update URLs."""
    st = request.app.state
    headers = {"Cache-Control": "no-store"}
    try:
        installer = await _load_macos_installer(st)
    except (BuildError, OSError, ValueError, TypeError, TimeoutError):
        return Response(status_code=503, headers={**headers, "Retry-After": str(MAC_INSTALLER_RETRY_S)})
    if installer is None:
        return Response(status_code=404, headers=headers)
    return FileResponse(installer.path, media_type="application/x-apple-diskimage",
                        filename=macos_installer.NAME, headers=headers)


@downloads.api_route("/{channel}/{name}", methods=["GET", "HEAD"])
async def download_current(request: Request, channel: str, name: str):
    platform, chan = _platform(name), builds.channel_of(channel)
    if chan is None:
        return Response(status_code=404)
    chan = _clamp(request, chan)    # dev и бета — только своим, остальным (и кнопкам «Скачать» на сайте) — релиз
    b = builds.current(request.app.state.con, platform, chan, _viewer_id(request))
    if b is None:
        # на *-latest CI кладёт каждую сборку, то есть dev: отдаём её только тем, у кого есть dev
        if platform not in builds.FALLBACK or chan != "dev" or builds.has_paused(request.app.state.con, platform, chan):
            return Response(status_code=404)   # сборка на паузе: на GitHub может лежать именно она
        return RedirectResponse(builds.FALLBACK[platform], status_code=302, headers=NO_CACHE)
    if b.channel == "dev" and _selected(request, b, "dev") and not _may_download(request, b):
        return Response(status_code=404)
    return _send(request, b)


@downloads.api_route("/{channel}/{tag}/{name}", methods=["GET", "HEAD"])
async def download_pinned(request: Request, channel: str, tag: str, name: str):
    platform, chan = _platform(name), builds.channel_of(channel)
    b = builds.pinned(request.app.state.con, platform, chan, tag) if chan and builds.TAG_RE.match(tag) else None
    return _send(request, b) if b and _may_download(request, b) else Response(status_code=404)


# ---- CI объявляет сборку (SERVER_PROMPT этап 7 п. 4) ----

def _ci_token() -> str:
    return ci_token.effective(os.environ.get("SONAR_CI_TOKEN", ""))


@router.post("/ci", status_code=202)
async def ci_announce(request: Request):
    """Релиз добавлен во входящие владельца. Отметка CI не загружает файл и не меняет ни один канал."""
    expected = _ci_token()
    if not expected:
        raise ApiError(404, "not_found", "Не найдено")
    token = bearer(request) or ""
    if not secrets.compare_digest(token.encode(), expected.encode()):
        raise ApiError(401, "unauthorized", "Неверный токен CI")
    try:
        data = await request.json()
    except ValueError:
        data = None
    tag = data.get("tag") if isinstance(data, dict) else None
    if not isinstance(tag, str) or not builds.TAG_RE.fullmatch(tag):
        raise ApiError(400, "bad_request", "tag: windows-v…, macos-v…, ios-build-… или android-build-…")
    # Источник списка — GitHub Releases. Квитанция пригодна для сверки пропущенного уведомления;
    # ни это уведомление, ни его повтор после ручной публикации не изменяют builds, выбор и аудиторию.
    with tx(request.app.state.con):
        request.app.state.con.execute(
            "INSERT INTO build_inbox_receipts(platform,tag,received_at) VALUES(?,?,?) ON CONFLICT DO NOTHING",
            (builds.platform_of(tag), tag, now_ms()))
    return {"queued": True, "tag": tag, "channel": "dev"}
