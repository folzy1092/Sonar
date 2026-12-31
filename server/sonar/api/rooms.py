"""Комнаты совместного прослушивания (API.md «Комнаты», docs/ROOMS.md): создать, позвать, посмотреть — REST.
Сама игра (`room.join`, `room.op`, …) идёт по `WS /api/live` — `sonar/rooms.py`."""
from __future__ import annotations


from fastapi import APIRouter, Depends, Request

from .. import friends as F
from .. import accounts, room_queue_batches, room_seeds, rooms
from ..db import now_ms
from ..sessions import Session
from .auth import body as small_body
from .deps import Limiter, _keep, session, session_write
from .errors import ApiError

router = APIRouter()


def _err(e: rooms.RoomError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


def _invite_event(request: Request, room_id: str, from_id: str, to_ids: list[str]) -> None:
    """`room.invite {room_id, from}` приглашённым — в фоне: медленный получатель не держит ответ."""
    if not to_ids:
        return
    me = F.user_row(request.app.state.con, from_id)

    async def deliver():
        con = request.app.state.con
        active = [uid for uid in to_ids if rooms.invited(con, room_id, uid, now_ms())]
        if active and me:
            await request.app.state.hub.to_users(active, {"type": "room.invite", "room_id": room_id,
                                                          "from": me["username"]})

    _keep(request, deliver())


@router.post("/rooms", status_code=201)
async def create_room(request: Request, s: Session = Depends(session)):
    """Новая комната: хост — я, на паузе. `invite` — ники друзей, проверяются все до создания."""
    data = await small_body(request)
    invite = data.get("invite") or []
    if not isinstance(invite, list) or not all(isinstance(u, str) for u in invite):
        raise ApiError(400, "bad_request", "invite — список ников")
    try:
        with session_write(request, s) as con:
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
        with session_write(request, s) as con:
            return room_seeds.put_part(con, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None


@router.post("/rooms/queue/create", status_code=201)
async def create_with_queue(request: Request, s: Session = Depends(session)):
    """Завершение переноса отдельным запросом. Старый сервер не создаст пустую комнату."""
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            room, peers = room_seeds.finish(con, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None
    if not room["closed"]:
        rooms.watch(con, request.app.state.hub, room["id"])
    if peers:
        _invite_event(request, room["id"], s.user_id, peers)
    return room


@router.post("/rooms/{room_id}/queue/part")
async def stage_active_queue(room_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            return room_queue_batches.put_part(con, room_id, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None


@router.post("/rooms/{room_id}/queue/finish")
async def finish_active_queue(room_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            result, publish = room_queue_batches.finish(con, room_id, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None
    if publish is not None:
        await rooms.publish(request.app.state.hub, publish)
    return result


@router.get("/rooms/{room_id}/queue/proposals")
async def active_queue_proposals(room_id: str, request: Request, s: Session = Depends(session)):
    try:
        with session_write(request, s) as con:
            return room_queue_batches.proposals(con, room_id, s.user_id)
    except rooms.RoomError as e:
        raise _err(e) from None


@router.post("/rooms/{room_id}/queue/resolve")
async def resolve_active_queue(room_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            result, publish = room_queue_batches.resolve(con, room_id, s.user_id, data)
    except rooms.RoomError as e:
        raise _err(e) from None
    if publish is not None:
        await rooms.publish(request.app.state.hub, publish)
    return result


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
        with session_write(request, s) as con:
            peer = rooms.invite_to(con, room_id, s.user_id, name)
    except rooms.RoomError as e:
        raise _err(e) from None
    _invite_event(request, room_id, s.user_id, [peer] if peer else [])
    return {"username": name.strip().removeprefix("@").lower(), "sent": peer is not None}


# Как при входе в аккаунт, ограничиваем запросы до обращения к Argon2.
_entry_attempts = Limiter(limit=5, window_s=60)
_access_changes = Limiter(limit=5, window_s=60)


def _invalid_text(value: str) -> bool:
    # JSON может содержать непарный суррогат, который нельзя передать в Argon2.
    return any(0xD800 <= ord(char) <= 0xDFFF for char in value)


def _host_access(con, room_id: str, user_id: str) -> dict:
    if not con.execute("SELECT 1 FROM rooms WHERE id=? AND host_id=? AND closed_at IS NULL",
                       (room_id, user_id)).fetchone():
        raise ApiError(404, "not_found", "Такой комнаты нет")
    version, paused, password_hash = rooms.access(con, room_id)
    return {"version": version, "paused": paused, "password_required": password_hash is not None, "can_remove": True}


@router.post("/rooms/{room_id}/remove")
async def remove_member(room_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    name, rev = data.get("username"), data.get("rev")
    if type(rev) is not int or not isinstance(name, str) or not name or _invalid_text(name):
        raise ApiError(400, "bad_request", "Нужны участник и версия комнаты")
    with session_write(request, s) as con:
        _host_access(con, room_id, s.user_id)
        current = rooms.load(con, room_id)
        if current["rev"] != rev:
            raise ApiError(409, "stale", "Состав комнаты изменился")
        target = con.execute("SELECT m.user_id FROM room_members m JOIN users u ON m.user_id=u.id"
                             " WHERE m.room_id=? AND u.username=? AND m.user_id<>?",
                             (room_id, name, s.user_id)).fetchone()
        if not target:
            raise ApiError(409, "not_member", "Нужен другой участник комнаты")
        # Уход лидера возвращает пульт хосту. Вместе с членством снимаются голос и права.
        user_id = target["user_id"]
        room, err = rooms.apply(con, room_id, user_id, {"type": "leave"})
        if room is None:
            raise ApiError(409, err or "not_member", "Состав комнаты изменился")
        con.execute("DELETE FROM room_invites WHERE room_id=? AND user_id=?", (room_id, user_id))
    await rooms.publish(request.app.state.hub, room, left=user_id)
    return room


@router.get("/rooms/{room_id}/access")
async def room_access(room_id: str, request: Request, s: Session = Depends(session)):
    return _host_access(request.app.state.con, room_id, s.user_id)


@router.post("/rooms/{room_id}/access")
async def change_access(room_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    version, password = data.get("version"), data.get("password")
    if type(version) is not int or not ("password" in data or "paused" in data):
        raise ApiError(400, "bad_request", "Нужны версия и настройки входа")
    if "paused" in data and type(data["paused"]) is not bool:
        raise ApiError(400, "bad_request", "Неверный режим входа")
    if password is not None and (not isinstance(password, str) or not password.strip() or len(password) > 128 or _invalid_text(password)):
        raise ApiError(400, "bad_request", "Пароль комнаты должен содержать от 1 до 128 символов")

    def current(con):
        state = _host_access(con, room_id, s.user_id)
        if state["version"] != version:
            raise ApiError(409, "stale", "Настройки уже изменились")
        return state

    with session_write(request, s) as con:
        current(con)
    if password is not None and not _access_changes.take(s.user_id):
        raise ApiError(429, "too_many", "Попробуй через минуту", {"Retry-After": "60"})
    encoded = await accounts.hash_password(password) if password is not None else None
    with session_write(request, s) as con:
        state = current(con)
        paused = data.get("paused", state["paused"])
        if "password" not in data:
            encoded = rooms.access(con, room_id)[2]
        con.execute("INSERT INTO room_access(room_id,version,paused,password_hash) VALUES (?,?,?,?)"
                    " ON CONFLICT(room_id) DO UPDATE SET version=excluded.version,"
                    " paused=excluded.paused, password_hash=excluded.password_hash",
                    (room_id, version + 1, int(paused), encoded))
        return _host_access(con, room_id, s.user_id)


@router.post("/rooms/{room_id}/enter")
async def enter(room_id: str, request: Request, s: Session = Depends(session)):
    """Принять приглашение. После подтверждения клиент подписывается обычным room.join."""
    data = await small_body(request)
    password = data.get("password")
    with session_write(request, s) as con:
        member = con.execute("SELECT 1 FROM room_members WHERE room_id=? AND user_id=?",
                             (room_id, s.user_id)).fetchone()
        if not member and not rooms.invited(con, room_id, s.user_id, now_ms()):
            raise ApiError(404, "not_member", "Приглашение недоступно")
        version, paused, encoded = rooms.access(con, room_id)
    verified = None
    if not member and encoded is not None and not paused:
        if not isinstance(password, str) or not 1 <= len(password) <= 128 or _invalid_text(password):
            raise ApiError(403, "password_required", "Нужен пароль комнаты")
        if not _entry_attempts.take(s.user_id):
            raise ApiError(429, "too_many", "Попробуй через минуту", {"Retry-After": "60"})
        if not await accounts.check_password(encoded, password):
            raise ApiError(403, "wrong_password", "Неверный пароль комнаты")
        verified = version
    with session_write(request, s) as con:
        transport = data.get("transport_version")
        room, err, changed = rooms.join(con, room_id, s.user_id, verified_version=verified,
                                        speed_supported=type(transport) is int and transport >= 2,
                                        blend_supported=type(transport) is int and transport >= 3)
        if room is None:
            raise ApiError(404 if err == "not_member" else 409, err or "not_member", "Не удалось войти в комнату")
    if changed:
        await rooms.publish(request.app.state.hub, room)
    return room
