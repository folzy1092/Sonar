"""`GET /api/public/users/{username}` — шапка профиля для страницы сайта `/@username` (API.md §1);
`…/avatar` — его аватар картинкой.

Разделы и приватность — `sonar/public_profile.py`. Забаненных не показываем.
"""
from __future__ import annotations

from fastapi import APIRouter, Request, Response

from .. import friends, public_profile, sessions
from ..db import now_ms
from .deps import bearer
from .errors import ApiError

router = APIRouter()

CACHE_S = 60
AVATAR_CACHE_S = 300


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
