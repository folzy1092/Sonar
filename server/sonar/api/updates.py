"""Обновления и файлы сборок с сервера (API.md §8, SERVER_PROMPT этап 7).

- `GET /api/updates/windows/<канал>.json` — формат `tauri-plugin-updater`. Канал из пути, а заголовок
  `X-Sonar-Channel` его перекрывает: адрес в `tauri.conf.json` один, канал выбирают в настройках.
- **Релиз** — только то, что владелец выпустил в админке («Сборки»), и только с нашего сайта. **Бета** — сборки CI: у Windows
  лента `latest.json` прямо с GitHub или объявленная через `/ci`, у iPhone — только через `/ci`; и только логинам из `SONAR_BETA_USERS` (по умолчанию `folzy`) по
  `Authorization: Bearer`; всем остальным запрос беты отвечает как релиз.
- `GET /api/updates/ios/<канал>.json` — формат прежнего `updates/ios-update.json`.
- `GET /api/updates/manifest.plist` — манифест `itms-services` с теми же параметрами, что у `api.palera.in/genPlist`.
- `GET /api/builds/site` — версии для «Скачать» на сайте: те, что владелец отметил в админке, и текущая релизная.
- `/downloads/<канал>/<файл>` — текущая сборка, `/downloads/<канал>/<тег>/<файл>` — конкретная (её адрес
  уходит в манифесты обновлений: подпись и файл всегда от одной сборки). Range и ETag — у `FileResponse`.

Нет сборки — JSON отвечает 404 (а не 204: на 404 tauri идёт к запасному адресу на GitHub), файлы — 302 на GitHub.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import logging
import os
import re
import secrets
import time
from datetime import UTC, datetime
from urllib.parse import parse_qs, urlencode, urlsplit
from xml.sax.saxutils import escape

from fastapi import APIRouter, Request
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse, Response

from .. import builds, sessions
from ..builds import FILES, Build, BuildError
from ..db import now_ms
from .deps import bearer
from .errors import ApiError

log = logging.getLogger("sonar.updates")

router = APIRouter(prefix="/updates", tags=["updates"])
builds_router = APIRouter(tags=["updates"])    # GET /api/builds/site — версии для сайта
downloads = APIRouter(prefix="/downloads", include_in_schema=False)

NO_CACHE = {"Cache-Control": "no-cache"}
PLATFORM_BY_FILE = {name: platform for platform, name in FILES.items()}
BUNDLE_RE = re.compile(r"^[A-Za-z0-9.-]{1,100}$")
NAME_MAX = 64
VERSION_RE = re.compile(r"^[0-9A-Za-z.+-]{1,32}$")


BETA_CACHE_S = 300      # сборка CI на GitHub выходит на каждый пуш; раз в 5 минут для одного владельца достаточно


def beta_users() -> set[str]:
    """Логины, которым доступна бета (`SONAR_BETA_USERS`, через запятую; по умолчанию — владелец `folzy`)."""
    raw = os.environ.get("SONAR_BETA_USERS", "folzy")
    return {x.strip().lower() for x in raw.split(",") if x.strip()}


_NO = object()


def _viewer(request: Request):
    """Пользователь по необязательной сессии запроса (`Authorization: Bearer`) — для беты и аудитории сборок."""
    cached = getattr(request.state, "viewer", _NO)
    if cached is not _NO:
        return cached
    st = request.app.state
    token = bearer(request)
    s = sessions.by_token(st.con, token) if token else None
    request.state.viewer = st.accounts.by_id(s.user_id) if s else None
    return request.state.viewer


def _viewer_id(request: Request) -> str | None:
    user = _viewer(request)
    return user.id if user is not None else None


def _beta_ok(request: Request) -> bool:
    """Запрос с сессией пользователя из списка беты. Забаненный и чужой — нет."""
    user = _viewer(request)
    return user is not None and user.login.lower() in beta_users()


def _channel(request: Request, path_channel: str) -> str:
    """Канал из заголовка или пути. Бета — только своим: остальным (в том числе старым клиентам с включённым «Бета»)
    отвечаем как на релиз, а не 404 — они продолжают получать обычные обновления."""
    chan = builds.channel_of(request.headers.get("x-sonar-channel")) or builds.channel_of(path_channel)
    if chan is None:
        raise ApiError(404, "not_found", "Нет такого канала")
    return "release" if chan == "beta" and not _beta_ok(request) else chan


def _feed_ok(data) -> bool:
    if not isinstance(data, dict):
        return False
    win = (data.get("platforms") or {}).get("windows-x86_64")
    return isinstance(data.get("version"), str) and isinstance(win, dict) and bool(win.get("url")) and bool(win.get("signature"))


async def _github_feed(request: Request, platform: str) -> dict | None:
    """Бета с GitHub: `latest.json` Windows как есть (CI публикует его сам), кэш на 5 минут. У iPhone ленты нет — None.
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


LINK_TTL_MS = 24 * 3600 * 1000   # подписанная ссылка на закрытую сборку живёт сутки


def _closed(b: Build) -> bool:
    """Файл не для всех: бета (её видят только SONAR_BETA_USERS) или сборка с аудиторией / процентом людей."""
    return b.channel == "beta" or bool(b.audience) or b.rollout is not None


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


def file_url(request: Request, b: Build) -> str:
    """Адрес файла для манифеста обновления. Закрытая сборка — с подписью на сутки (`?u=&e=&s=`): iPhone качает ipa без
    сессии, а ссылка из ответа уходит только тому, кому сборка видна."""
    url = f"{request.app.state.settings.site_url}/downloads/{b.channel}/{b.tag}/{FILES[b.platform]}"
    uid = _viewer_id(request)
    if not _closed(b) or uid is None:
        return url
    exp = now_ms() + LINK_TTL_MS
    return f"{url}?{urlencode({'u': uid, 'e': exp, 's': _sign(request, b, uid, exp)})}"


def _may_download(request: Request, b: Build) -> bool:
    """Открытая сборка — всем; закрытая — по подписи из `file_url` или по сессии, если сборка этому пользователю видна."""
    if not _closed(b):
        return True
    q = request.query_params
    uid, exp, sig = q.get("u", ""), q.get("e", ""), q.get("s", "")
    if uid and exp.isdigit() and int(exp) > now_ms() and hmac.compare_digest(sig, _sign(request, b, uid, int(exp))):
        return _visible(request, b, uid)
    viewer = _viewer_id(request)
    return viewer is not None and _visible(request, b, viewer)


def _visible(request: Request, b: Build, uid: str) -> bool:
    user = request.app.state.accounts.by_id(uid)
    if user is None:
        return False
    in_channel = b.channel == "release" or user.login.lower() in beta_users()
    if b.audience and uid in b.audience:
        return True
    if b.rollout is not None:
        return in_channel and builds.in_rollout(b.platform, uid, b.rollout)
    return not b.audience and in_channel


def _iso(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, UTC).isoformat(timespec="seconds").replace("+00:00", "Z")


def _feed_newer(feed: dict, b: Build | None) -> bool:
    """Бета: лента Windows с GitHub новее сборки на сервере? (CI объявляет сборки и сюда — `POST /updates/ci`.)"""
    if b is None:
        return True
    nums = lambda v: tuple(int(n) for n in re.findall(r"\d+", v or "")[:3])  # noqa: E731
    return nums(feed.get("version")) > nums(b.version)


async def _beta_feed(request: Request, platform: str, chan: str) -> dict | None:
    if chan != "beta":
        return None
    feed = await _github_feed(request, platform)
    if feed is None:
        return None
    b = builds.current(request.app.state.con, platform, chan, _viewer_id(request))
    return feed if _feed_newer(feed, b) else None


@router.get("/windows/{channel}.json")
async def windows_update(request: Request, channel: str):
    chan = _channel(request, channel)
    if feed := await _beta_feed(request, "windows", chan):
        return JSONResponse(feed, headers=NO_CACHE)
    b = _current(request, "windows", chan)
    body = {"version": b.version, "notes": b.notes_for(_lang(request)), "pub_date": _iso(b.published_at),
            "platforms": {"windows-x86_64": {"signature": b.signature, "url": file_url(request, b)}}}
    if b.minimum:
        body["minimum_version"] = b.minimum   # tauri-plugin-updater лишнее поле не трогает; ПК читает его из rawJson
    if sections := b.sections_for(_lang(request)):
        body["sections"] = sections           # то же `notes` по разделам added / changed / fixed; ПК читает из rawJson
    return JSONResponse(body, headers=NO_CACHE)


@router.get("/ios/{channel}.json")
async def ios_update(request: Request, channel: str):
    chan = _channel(request, channel)
    if feed := await _beta_feed(request, "ios", chan):
        return JSONResponse(feed, headers=NO_CACHE)
    b = _current(request, "ios", chan)
    site = request.app.state.settings.site_url
    body = {"enabled": True, "build": b.build, "version": b.version, "minimum_build": int(b.minimum or 0),
            "title": f"Sonar {b.version}", "notes": b.notes_for(_lang(request)), "ipa_url": file_url(request, b),
            "url": f"{site}/#download"}
    if sections := b.sections_for(_lang(request)):
        body["sections"] = sections           # то же `notes` по разделам added / changed / fixed
    return JSONResponse(body, headers=NO_CACHE)


SITE_CACHE = "public, max-age=300"


def _site_sections(b: Build) -> dict[str, dict[str, list[str]]]:
    """`notes` по языкам → разделы по языкам; язык без заголовков разделов в ответ не попадает."""
    return {lang: found for lang, text in b.notes.items() if (found := builds.note_sections(text))}


@builds_router.get("/builds/site")
async def site_builds(request: Request, response: Response):
    """Версии для «Скачать» на сайте: без авторизации, только релизные сборки для всех (не бета, не отозванные, без
    аудитории и процента) — отмеченные владельцем в админке и всегда текущая. Новые сверху."""
    con = request.app.state.con
    body = {}
    for platform in FILES:
        body[platform] = [
            {"tag": b.tag, "version": b.version, "published_at": b.published_at, "size": b.size, "notes": b.notes,
             **({"sections": sections} if (sections := _site_sections(b)) else {}),
             "url": file_url(request, b), "current": is_current}
            for b, is_current in builds.site_builds(con, platform)]
    response.headers["Cache-Control"] = SITE_CACHE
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
    return FileResponse(path, media_type="application/octet-stream", filename=FILES[b.platform],
                        headers={"Cache-Control": "no-cache"})


def _platform(name: str) -> str:
    platform = PLATFORM_BY_FILE.get(name)
    if platform is None:
        raise ApiError(404, "not_found", "Нет такого файла")
    return platform


@downloads.api_route("/{channel}/{name}", methods=["GET", "HEAD"])
async def download_current(request: Request, channel: str, name: str):
    platform, chan = _platform(name), builds.channel_of(channel)
    if chan is None:
        return Response(status_code=404)
    if chan == "beta" and not _beta_ok(request):
        chan = "release"            # бета — только своим, остальным (и кнопкам «Скачать» на сайте) — релиз
    b = builds.current(request.app.state.con, platform, chan, _viewer_id(request))
    if b is None:
        return RedirectResponse(builds.FALLBACK[platform], status_code=302, headers=NO_CACHE)
    return _send(request, b)


@downloads.api_route("/{channel}/{tag}/{name}", methods=["GET", "HEAD"])
async def download_pinned(request: Request, channel: str, tag: str, name: str):
    platform, chan = _platform(name), builds.channel_of(channel)
    b = builds.pinned(request.app.state.con, platform, chan, tag) if chan and builds.TAG_RE.match(tag) else None
    return _send(request, b) if b and _may_download(request, b) else Response(status_code=404)


# ---- CI объявляет сборку (SERVER_PROMPT этап 7 п. 4) ----

CI_TOKEN_MIN = 32


def _ci_token() -> str:
    tok = os.environ.get("SONAR_CI_TOKEN", "")
    return tok if len(tok) >= CI_TOKEN_MIN else ""


@router.post("/ci", status_code=202)
async def ci_announce(request: Request):
    """CI после сборки: `{"tag": "windows-v0.3.12"}` с `Authorization: Bearer $SONAR_CI_TOKEN` — сервер сам скачает
    релиз в **бету** (её видят только `SONAR_BETA_USERS`). В релиз всем — только владелец, кнопкой в админке. Без
    `SONAR_CI_TOKEN` в окружении сервера — 404, как будто адреса нет."""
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
    if not isinstance(tag, str) or not builds.TAG_RE.match(tag):
        raise ApiError(400, "bad_request", "tag: windows-v… или ios-build-…")
    st = request.app.state
    tasks = getattr(st, "ci_tasks", None)
    if tasks is None:
        tasks = st.ci_tasks = set()
    if len(tasks) >= 2:
        raise ApiError(429, "busy", "Уже качаю сборки, повтори позже")
    task = asyncio.create_task(_ci_publish(st, tag))
    tasks.add(task)
    task.add_done_callback(tasks.discard)
    return {"queued": True, "tag": tag, "channel": "beta"}


def _beta_ids(con) -> list[str]:
    names = sorted(beta_users())
    if not names:
        return []
    marks = ",".join("?" * len(names))
    return [r[0] for r in con.execute(f"SELECT id FROM users WHERE lower(login) IN ({marks}) AND banned = 0", names)]


async def _ci_publish(st, tag: str) -> None:
    from ..admin import users as admin_users
    if builds.pinned(st.con, builds.platform_of(tag), "beta", tag, any_state=True) is not None:
        # перезапуск джобы CI: правки владельца (описание, аудитория, обязательность) не затираем
        log.info("CI %s: уже в бете — пропускаю", tag)
        return
    try:
        release = await st.github.release(tag)
        # аудитория — логины беты: файл по ссылке без подписи не отдаётся, в релиз всем — только владелец
        b = await builds.publish(st.con, st.settings.data_dir, st.github, tag, "beta", builds.ci_notes(release), "ci",
                                 audience=_beta_ids(st.con) or None)
    except BuildError as err:
        log.warning("CI %s: не выпущено в бету (%s)", tag, err.code)
        return
    except Exception:  # noqa: BLE001 — фоновая задача: ошибка только в журнал
        log.exception("CI %s: сбой выпуска", tag)
        return
    admin_users.audit(st.con, "ci", "publish_build", b.tag, channel=b.channel, version=b.version, size=b.size,
                      sha256=b.sha256)
    hook = getattr(st, "on_build", None)
    if hook is not None:
        try:
            await hook(b)
        except Exception:  # noqa: BLE001
            log.exception("CI %s: уведомление не ушло", tag)
