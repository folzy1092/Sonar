"""Комнаты совместного прослушивания (API.md «Комнаты», docs/ROOMS.md): создать, позвать, посмотреть — REST.
Сама игра (`room.join`, `room.op`, …) идёт по `WS /api/live` — `sonar/rooms.py`."""
from __future__ import annotations

from contextlib import contextmanager

from fastapi import APIRouter, Depends, Request

from .. import friends as F
from .. import room_seeds, rooms, sessions
from ..db import tx
from ..sessions import Session
from .auth import body as small_body
from .deps import _keep, bearer, session
from .errors import ApiError

router = APIRouter()


def _err(e: rooms.RoomError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


@contextmanager
def _room_session_write(request: Request, expected: Session):
    """После чтения тела сверяем исходную сессию под тем же замком, что и запись комнаты."""
    con = request.app.state.con
    with tx(con):
        token = bearer(request)
        if not token or sessions.app_session(con, token) != expected:
            raise ApiError(401, "unauthorized", "Сессия завершена")
        yield con


def _invite_event(request: Request, room_id: str, from_id: str, to_ids: list[str]) -> None:
    """`room.invite {room_id, from}` приглашённым — в фоне: медленный получатель не держит ответ."""
    if not to_ids:
        return
    me = F.user_row(request.app.state.con, from_id)
    _keep(request, request.app.state.hub.to_users(to_ids, {"type": "room.invite", "room_id": room_id,
                                                           "from": me["username"] if me else ""}))


@router.post("/rooms", status_code=201)
async def create_room(request: Request, s: Session = Depends(session)):
    """Новая комната: хост — я, на паузе. `invite` — ники друзей, проверяются все до создания."""
    data = await small_body(request)
    invite = data.get("invite") or []
    if not isinstance(invite, list) or not all(isinstance(u, str) for u in invite):
        raise ApiError(400, "bad_request", "invite — список ников")
    try:
        with _room_session_write(request, s) as con:
            room, peers = rooms.create(con, s.user_id, invite)
    except rooms.RoomError as e:
        raise _err(e) from None
    rooms.watch(con, request.app.state.hub, room["id"])   # хост не пришёл по сокету за 2 минуты — комната закроется
    _invite_event(request, room["id"], s.user_id, peers)
    return room


@router.post("/rooms/queue/part")
async def stage_queue(request: Request, s: Session = Depends(session)):
    """До последней части новая комната недоступна даже хосту."""
    data = await small_body(request)
    try:
        with _room_session_write(request, s) as con:
            return room_seeds.put_part(con, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None


@router.post("/rooms/queue/create", status_code=201)
async def create_with_queue(request: Request, s: Session = Depends(session)):
    """Завершение переноса отдельным запросом. Старый сервер не создаст пустую комнату."""
    data = await small_body(request)
    try:
        with _room_session_write(request, s) as con:
            room, peers = room_seeds.finish(con, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None
    if not room["closed"]:
        rooms.watch(con, request.app.state.hub, room["id"])
    if peers:
        _invite_event(request, room["id"], s.user_id, peers)
    return room


@router.get("/rooms")
async def my_rooms(request: Request, s: Session = Depends(session)):
    """Мои открытые комнаты и приглашения, на которые я ещё не ответил."""
    con, hub = request.app.state.con, request.app.state.hub
    out = rooms.mine(con, s.user_id)
    for room in out["rooms"]:
        rooms.watch(con, hub, room["id"])
    return out


@router.get("/rooms/{room_id}")
async def get_room(room_id: str, request: Request, s: Session = Depends(session)):
    try:
        room = rooms.for_member(request.app.state.con, room_id, s.user_id)
    except rooms.RoomError as e:
        raise _err(e) from None
    if not room["closed"]:
        rooms.watch(request.app.state.con, request.app.state.hub, room_id)
    return room


@router.post("/rooms/{room_id}/invite")
async def invite(room_id: str, request: Request, s: Session = Depends(session)):
    """Позвать друга (может любой участник): `{username}` → `{username, sent}`; уже в комнате — `sent: false`."""
    data = await small_body(request)
    name = data.get("username")
    if not isinstance(name, str) or not name.strip():
        raise ApiError(400, "bad_request", "Нужен username")
    try:
        with _room_session_write(request, s) as con:
            peer = rooms.invite_to(con, room_id, s.user_id, name)
    except rooms.RoomError as e:
        raise _err(e) from None
    _invite_event(request, room_id, s.user_id, [peer] if peer else [])
    return {"username": name.strip().removeprefix("@").lower(), "sent": peer is not None}
