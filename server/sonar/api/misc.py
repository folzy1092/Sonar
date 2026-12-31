"""`GET /health`, `GET /config`, `POST /events` — первые методы API (до /api жили в корне, там остались алиасы)."""
from __future__ import annotations

import logging
import os
import time
from pathlib import Path

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from .. import builds, events, feature_flags, rooms, sessions, subsign, update_keys
from ..admin import prefs
from ..events import Device
from .deps import client_ip, device
from .errors import ApiError

router = APIRouter()
log = logging.getLogger(__name__)


@router.get("/health")
async def health():
    return {"ok": True}


STARTED_AT = int(time.time())   # запуск процесса API


def _site_installed_at() -> int | None:
    """Когда `sync.py` поставил сайт: время файла `site/.version` в `SONAR_HOME`; вне хостинга — None."""
    home = os.environ.get("SONAR_HOME", "").strip()
    try:
        return int((Path(home) / "site" / ".version").stat().st_mtime) if home else None
    except OSError:
        return None


VERSION_CACHE_S = 30    # как CACHE_S в updater.py: current() каждый раз исполняет sync.py (~11 мс) в цикле событий


def _current_cached(st) -> dict:
    """Коммит кода и версия сайта: `updater.current()` не чаще раза в 30 секунд на процесс."""
    upd = getattr(st, "updater", None)
    if upd is None:
        return {"sha": "", "site": ""}
    cached = getattr(st, "version_current", None)
    if cached and cached[0] is upd and time.monotonic() - cached[1] < VERSION_CACHE_S:
        return cached[2]
    value = upd.current()
    st.version_current = (upd, time.monotonic(), value)
    return value


@router.get("/version")
async def version(request: Request):
    """Что сейчас стоит на сервере (публично, без личных данных): коммит кода, время запуска, версия и время установки
    сайта, текущие релизные сборки. Агент сверяет `sha` с `git log origin/main` и сам видит, был ли `/update`."""
    st = request.app.state
    current = _current_cached(st)
    out_builds = {}
    for platform in builds.FILES:
        b = builds.current(st.con, platform, "release")
        out_builds[platform] = None if b is None else {"version": b.version, "build": b.build,
                                                        "published_at": b.published_at}
    return JSONResponse({"sha": (current.get("sha") or "")[:12] or None, "started_at": STARTED_AT,
                         "site": {"version": (current.get("site") or "")[:12] or None,
                                  "installed_at": _site_installed_at()},
                         "builds": out_builds}, headers={"Cache-Control": "no-store"})


@router.get("/sub-key")
async def sub_key(request: Request):
    """Открытый ключ, которым проверяется подпись `subscription` в `/me` (`subsign.py`). Публично: ключ не секрет."""
    return JSONResponse({"alg": "ed25519", "key": subsign.public_key(request.app.state.con)},
                        headers={"Cache-Control": "no-store"})


@router.get("/whoami")
async def whoami(request: Request):
    """Какой адрес клиента видит сервер за nginx хостинга и что именно передал прокси (`remote` — кто подключился,
    `forwarded_for` / `real_ip` — что он сказал про клиента). Лимиты входа, регистрации и запросов считаются по `ip`: если у
    разных людей он один и тот же (адрес прокси), лимит общий. Свои же данные запроса, секрета тут нет."""
    h = request.headers
    return JSONResponse({"ip": client_ip(request), "remote": request.client.host if request.client else None,
                         "forwarded_for": h.get("x-forwarded-for", ""), "real_ip": h.get("x-real-ip", ""),
                         "proto": h.get("x-forwarded-proto", "")}, headers={"Cache-Control": "no-store"})


@router.get("/config")
async def get_config(request: Request):
    con = request.app.state.con
    out = {**prefs.public_config(con), "payments": prefs.public_payments(con, request.app.state.settings),
           "room_limit": rooms.limits(), "room_blend_version": 1, "room_queue_batches_version": 1, "device_platforms": list(sessions.PLATFORMS)}
    settings = request.app.state.settings
    out['promotions_enabled'] = bool(settings.promotions_enabled and out['payments']['enabled']
                                     and any(m['id'] in settings.promo_method_minimums for m in out['payments']['methods']))
    flags = _feature_flags(con)
    if flags is not None:
        out["feature_flags"] = flags
    return out


def _feature_flags(con) -> str | None:
    """Подписанный документ флагов (RELIABILITY_7 п. 6). Нет ключа решений, журнал пуст или сбой подписи — None:
    остальной ответ не страдает, в лог — без деталей."""
    try:
        key = update_keys.decision_key()
        return None if key is None else feature_flags.token(con, key, int(time.time() * 1000))
    except Exception:
        log.warning("feature_flags: документ не подписан")
        return None


@router.post("/events")
async def post_events(request: Request, dev: Device = Depends(device)):
    try:
        body = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    items = body.get("events") if isinstance(body, dict) else None
    if not isinstance(items, list):
        raise ApiError(400, "bad_events", "Нужно поле events — список")
    if len(items) > events.BATCH_MAX:
        raise ApiError(400, "too_many", f"Не больше {events.BATCH_MAX} событий за раз")
    return {"accepted": events.record(request.app.state.con, dev, items)}
