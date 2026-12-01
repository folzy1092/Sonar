"""`GET /api/public/users/{username}` — шапка профиля для страницы сайта `/@username` (API.md §1);
`…/avatar` — его аватар картинкой; `GET /api/public/lyrics` — текст для страницы трека `/t/` (PACK_3 §4).

Разделы и приватность — `sonar/public_profile.py`. Забаненных не показываем.
"""
from __future__ import annotations

import json

from fastapi import APIRouter, Request, Response

from .. import charts, friends, lyrics, public_lyrics, public_profile, sessions
from ..db import now_ms
from .deps import Limiter, bearer, client_ip
from .errors import ApiError

router = APIRouter()

CACHE_S = 60
AVATAR_CACHE_S = 300
LYRICS_CACHE_S = 3600
LYRICS_PER_IP = 30
_lyrics_limit = Limiter(limit=LYRICS_PER_IP, window_s=60)
# походы в Genius (промахи кэша) с одного адреса — реже: общий замок и IP сервера перед Cloudflare одни на всех
GENIUS_PER_IP = 5
_genius_limit = Limiter(limit=GENIUS_PER_IP, window_s=60)


def _user(request: Request, username: str):
    r = request.app.state.con.execute(
        "SELECT id, username, display_name, number, created_at FROM users WHERE username = ? AND banned = 0",
        (username.removeprefix("@"),)).fetchone()
    if r is None:
        raise ApiError(404, "not_found", "Такого профиля нет")
    return r


@router.get("/public/users/{username}/avatar")
async def public_avatar(username: str, request: Request, v: str = ""):
    """Аватар профиля. С `?v=<отпечаток>` из `avatar_url` картинка кэшируется надолго: сменили аватар — сменился адрес."""
    found = public_profile.avatar(request.app.state.con, _user(request, username)["id"])
    if found is None:
        raise ApiError(404, "not_found", "Аватара нет")
    data, mime, mark = found
    cache = "public, max-age=31536000, immutable" if v == mark else f"public, max-age={AVATAR_CACHE_S}"
    return Response(data, media_type=mime, headers={"Cache-Control": cache, "X-Content-Type-Options": "nosniff"})


def viewer(request: Request) -> str | None:
    """Кто смотрит: необязательная сессия (`Bearer`). Нет или неверная — гость, без 401."""
    token = bearer(request)
    s = sessions.by_token(request.app.state.con, token) if token else None
    return s.user_id if s else None


@router.get("/public/users/{username}")
async def public_user(username: str, request: Request, response: Response):
    r = _user(request, username)
    who = viewer(request)
    if who is not None and friends.blocked(request.app.state.con, r["id"], who):
        raise ApiError(404, "not_found", "Такого профиля нет")
    # со входом ответ свой у каждого (друг видит больше) — общий кэш нельзя
    response.headers["Cache-Control"] = f"public, max-age={CACHE_S}" if who is None else "private, no-store"
    # гостевой ответ из кэша прокси не должен достаться вошедшему (другу — урезанный, заблокированному — вместо 404)
    response.headers["Vary"] = "Authorization"
    return public_profile.build(request.app.state.con, r, now_ms(), who)


@router.get("/public/charts/pick")
async def chart_pick(request: Request, response: Response):
    """Один трек из чартов Sonar для страницы 404 сайта («Пока ищешь — послушай это», COMMUNITY Э5): из топа недели,
    со сменой раз в несколько минут. Чарты считаются только по открытой статистике — раскрывать нечего. Нет — 204."""
    week = [t for t in charts.cached(request.app.state.con)["week"] if t.get("title")]
    if not week:
        return Response(status_code=204)
    response.headers["Cache-Control"] = f"public, max-age={CACHE_S}"
    pick = week[(now_ms() // (10 * 60_000)) % min(len(week), 5)]
    return {"track": {k: pick.get(k) for k in ("ref", "title", "artist", "cover_url", "duration_ms")}}


def _finder(request: Request) -> public_lyrics.PublicLyrics:
    found = getattr(request.app.state, "public_lyrics", None)
    if found is None:
        found = request.app.state.public_lyrics = public_lyrics.PublicLyrics()
    return found


@router.get("/public/lyrics")
async def public_lyrics_get(request: Request, a: str = "", t: str = "", ref: str = ""):
    """Текст для страницы трека: свой текст «для всех» из админки → Genius. Без входа; сайт зовёт после lrclib."""
    a, t, ref = a.strip(), t.strip(), ref.strip()
    ip = client_ip(request)
    if not _lyrics_limit.take(ip):
        raise ApiError(429, "too_many", "Слишком много запросов, попробуй через минуту", headers={"Retry-After": "60"})
    if not a or not t or len(a) > public_lyrics.FIELD_MAX or len(t) > public_lyrics.FIELD_MAX:
        raise ApiError(400, "bad_request", "Нужны исполнитель и название")
    found = await _finder(request).find(request.app.state.con, ref if lyrics.valid_ref(ref) else None, a, t,
                                        may_search=lambda: _genius_limit.take(ip))
    if found is None:
        raise ApiError(404, "not_found", "Текста нет")
    return Response(json.dumps(found, ensure_ascii=False), media_type="application/json",
                    headers={"Cache-Control": f"public, max-age={LYRICS_CACHE_S}"})
