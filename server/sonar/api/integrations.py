"""Интеграции (API.md §7, SERVER_PROMPT этап 5): ключ API и «сейчас играет» для selfbot и своих сервисов.

Ключ один на аккаунт и тот же, что в боте (BOT.md §2.6а): создаётся / перевыпускается из приложения сессией,
а `/oauth/*` принимают сам ключ — заголовком `Authorization: Bearer <ключ>` или `?token=`.
`/oauth/now` собирается из последнего `PUT /player/state`: метаданные трека клиент кладёт в `state.track`.
"""
from __future__ import annotations

import json

from fastapi import APIRouter, Depends, Request, Response

from .. import shares
from ..db import now_ms
from ..now_playing import now_json
from ..sessions import Session
from .deps import bearer, session
from .errors import ApiError

router = APIRouter()

def _user(request: Request, s: Session):
    user = request.app.state.accounts.by_id(s.user_id)
    if user is None:
        raise ApiError(401, "unauthorized", "Нет или неверная сессия")
    return user


def _created_at(request: Request, user_id: str) -> int | None:
    r = request.app.state.con.execute("SELECT created_at FROM api_keys WHERE user_id = ?", (user_id,)).fetchone()
    return r["created_at"] if r else None


@router.post("/integrations/api-key")
async def new_key(request: Request, s: Session = Depends(session)):
    user = _user(request, s)
    key = request.app.state.accounts.new_token(user)
    return {"key": key, "created_at": _created_at(request, user.id)}


@router.delete("/integrations/api-key", status_code=204)
async def drop_key(request: Request, s: Session = Depends(session)):
    request.app.state.accounts.revoke_token(_user(request, s))
    return Response(status_code=204)


@router.get("/me/integration")
async def my_key(request: Request, s: Session = Depends(session)):
    user = _user(request, s)
    return {"key": request.app.state.accounts.token(user), "created_at": _created_at(request, user.id)}


def _key_user(request: Request, token: str | None):
    key = bearer(request) or (token or "").strip()
    user = request.app.state.accounts.user_by_token(key) if key else None
    if user is None:
        raise ApiError(401, "unauthorized", "Нет или неверный ключ API")
    return user


@router.get("/oauth/now")
async def oauth_now(request: Request, response: Response, token: str | None = None):
    # «сейчас играет» меняется каждые 10 с: ни прокси хостинга, ни бот не должны держать старый ответ (IOS_COMPACT Б2)
    response.headers["Cache-Control"] = "no-store"
    user = _key_user(request, token)
    r = request.app.state.con.execute("SELECT state_json, heartbeat_at FROM player_state WHERE user_id = ?",
                                      (user.id,)).fetchone()
    state = None
    if r and r["state_json"]:
        try:
            loaded = json.loads(r["state_json"])
        except ValueError:
            loaded = None
        state = loaded if isinstance(loaded, dict) else None
    return now_json(state, r["heartbeat_at"] if r else None, now_ms())


@router.get("/oauth/profile")
async def oauth_profile(request: Request, token: str | None = None):
    user = _key_user(request, token)
    return {"username": user.username, "display_name": user.display_name, "avatar_url": None}


@router.post("/oauth/share")
async def oauth_share(request: Request, token: str | None = None):
    """Короткая ссылка по ключу API (для selfbot): то же тело и тот же код, что `POST /share` из приложения."""
    user = _key_user(request, token)
    if int(request.headers.get("content-length") or 0) > shares.BODY_MAX:
        raise ApiError(413, "too_large", "Слишком большое тело")
    try:
        body = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    try:
        code = shares.create(request.app.state.con, user.id, body)
    except shares.ShareError as err:
        raise ApiError(400, "bad_share", str(err)) from None
    return {"code": code, "url": shares.url(code)}
