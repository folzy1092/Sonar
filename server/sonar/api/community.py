"""«Вместе»: слушатели и плейлисты; каталог эквалайзера — docs/COMMUNITY_EQ.md."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response

from .. import bans, community, community_eq
from ..sessions import Session
from .auth import body
from .deps import WINDOW_S, banned_error, session
from .errors import ApiError

router = APIRouter()
EQ_PUBLISH_PER_MIN = 10
_PRIVATE = {"Cache-Control": "no-store"}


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


def _missing_preset() -> ApiError:
    return ApiError(404, "not_found", "Пресет не найден", headers=_PRIVATE)


@router.get("/community/eq-presets")
async def eq_presets(request: Request, response: Response, limit: int = community_eq.PAGE_SIZE,
                     before: str | None = None, s: Session = Depends(session)):
    try:
        cursor = community_eq.parse_cursor(before) if before is not None else None
    except ValueError:
        raise ApiError(400, "bad_request", "Неверный курсор каталога") from None
    if not 1 <= limit <= community_eq.MAX_PAGE_SIZE:
        raise ApiError(400, "bad_request", f"limit: 1–{community_eq.MAX_PAGE_SIZE}")
    response.headers.update(_PRIVATE)
    return community_eq.page(request.app.state.con, s.user_id, limit, cursor)


@router.get("/community/eq-presets/{preset_id}")
async def get_eq_preset(preset_id: str, request: Request, response: Response, s: Session = Depends(session)):
    item = community_eq.get(request.app.state.con, s.user_id, preset_id)
    if item is None:
        raise _missing_preset()
    response.headers.update(_PRIVATE)
    return item


@router.post("/community/eq-presets", status_code=201)
async def publish_eq_preset(request: Request, response: Response, s: Session = Depends(session)):
    if not request.app.state.eq_preset_publish_limit.take(s.user_id):
        raise ApiError(429, "too_many", "Слишком много попыток, попробуй через минуту",
                       headers={"Retry-After": str(WINDOW_S)})
    data = await body(request)
    s = await session(request)  # Сессию могли завершить, пока читалось тело.
    con = request.app.state.con
    try:
        item = community_eq.publish(con, s.user_id, data)
    except community_eq.InvalidPreset as err:
        raise ApiError(400, "bad_eq_preset", str(err)) from None
    except community_eq.PresetLimit:
        raise ApiError(409, "eq_preset_limit", "Сними старый пресет перед публикацией нового") from None
    if item is None:  # Аккаунт мог быть удален или заблокирован, пока читалось тело.
        ban = bans.of_user(con, s.user_id)
        if ban is not None:
            raise banned_error(ban)
        raise ApiError(401, "unauthorized", "Нет или неверная сессия")
    response.headers.update(_PRIVATE)
    return item


@router.delete("/community/eq-presets/{preset_id}", status_code=204, response_class=Response)
async def unpublish_eq_preset(preset_id: str, request: Request, s: Session = Depends(session)):
    if not community_eq.unpublish(request.app.state.con, s.user_id, preset_id):
        raise _missing_preset()
    return Response(status_code=204, headers=_PRIVATE)
