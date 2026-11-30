"""«Вместе» (API.md «Вместе», `sonar/community.py`): таблица слушателей и популярные плейлисты."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request

from .. import community
from ..sessions import Session
from .deps import session
from .errors import ApiError

router = APIRouter()


@router.get("/community/listeners")
async def get_listeners(request: Request, period: str = "week", scope: str = "all", limit: int = community.LIMIT_MIN,
                        s: Session = Depends(session)):
    if period not in community.PERIODS or scope not in ("friends", "all"):
        raise ApiError(400, "bad_request", "period: week | month | all, scope: friends | all")
    return community.listeners(request.app.state.con, s.user_id, period, scope, limit)


@router.get("/community/playlists")
async def get_playlists(request: Request, period: str = "week", limit: int = 24, s: Session = Depends(session)):
    if period not in community.PLAYLIST_PERIODS:
        raise ApiError(400, "bad_request", "period: week | all")
    return community.playlists(request.app.state.con, period, limit, s.user_id)
