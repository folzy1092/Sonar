"""Совместные плейлисты (API.md «Совместные плейлисты»): позвать друга, убрать участника или выйти самому.
Правила и раздача правок через синк — `sonar/collab.py`."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request

from .. import collab
from ..sessions import Session
from .auth import body as small_body
from .deps import session
from .errors import ApiError

router = APIRouter()


def _err(e: collab.CollabError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


@router.post("/playlists/{playlist_id}/collaborators")
async def invite(playlist_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    name = data.get("username")
    if not isinstance(name, str) or not name.strip():
        raise ApiError(400, "bad_request", "Нужен username")
    try:
        return collab.invite(request.app.state.con, s.user_id, playlist_id, name)
    except collab.CollabError as e:
        raise _err(e) from None


@router.delete("/playlists/{playlist_id}/collaborators/{username}")
async def remove(playlist_id: str, username: str, request: Request, s: Session = Depends(session)):
    try:
        return collab.remove(request.app.state.con, s.user_id, playlist_id, username)
    except collab.CollabError as e:
        raise _err(e) from None
