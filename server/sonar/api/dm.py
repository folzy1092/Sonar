"""Личные сообщения (API.md «Личные сообщения», docs/DM.md §2): REST + живые события через `live.Hub`.
**Без сквозного шифрования** — сервер видит текст (написано в API.md и на сайте /privacy). Хранение — 30 дней."""
from __future__ import annotations

import time

from fastapi import APIRouter, Depends, Request, Response

from .. import dm
from .. import friends as F
from ..sessions import Session
from .auth import body as small_body
from .deps import _keep, session, session_write
from .errors import ApiError

router = APIRouter()

# пуш ботом — тому, у кого Sonar не открыт, не чаще раза в 10 минут на тред
PUSH_GAP_S = 600
_pushed: dict[tuple[str, str], float] = {}


def _err(e: dm.DMError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


def _publish(request: Request, thread_id: str, event: dict, sender: str | None = None) -> None:
    """Живое событие участникам — в фоне: медленный получатель не держит ответ отправителю. Пуш ботом — тем, у кого
    нет живого соединения и не выключено `notify.messages`."""
    con = request.app.state.con
    hub = request.app.state.hub
    who = dm.members(con, thread_id)

    async def deliver():
        if not dm.hidden(con, thread_id):
            await hub.to_users(who, event)

    _keep(request, deliver())
    if sender is None or event.get("type") != "dm.message":
        return
    hook = getattr(request.app.state, "on_dm", None)
    if hook is None:
        return
    for uid in who:
        if uid == sender or hub.online(uid):
            continue
        to = F.user_row(con, uid)
        if to is None or not to["tg_id"] or F.setting(con, uid, "notify.messages", True) is False:
            continue
        _keep(request, _deliver_notice(request.app.state, thread_id, sender, uid, to["tg_id"], event["message"]["id"]))


async def _deliver_notice(state, tid: str, sender: str, uid: str, tg_id: int, mid: str) -> None:
    """К началу фоновой задачи могли прочитать, исправить или удалить сообщение."""
    hook = getattr(state, "on_dm", None)
    if hook is None or state.hub.online(uid):
        return
    key = (tid, uid)
    now = time.monotonic()
    last = _pushed.get(key)
    if last is not None and now - last < PUSH_GAP_S:
        return
    con = state.con
    row = con.execute(
        "SELECT t.room_id, u.username, u.display_name FROM dm_messages m"
        " JOIN dm_threads t ON t.id = m.thread_id"
        " JOIN dm_members recipient ON recipient.thread_id = m.thread_id AND recipient.user_id = ?"
        " JOIN users r ON r.id = recipient.user_id AND r.tg_id = ? AND r.banned = 0"
        " JOIN users u ON u.id = m.from_id AND u.banned = 0"
        " WHERE m.id = ? AND m.thread_id = ? AND m.from_id = ? AND m.deleted = 0"
        " AND m.sent_at > recipient.read_at", (uid, tg_id, mid, tid, sender),
    ).fetchone()
    if row is None or F.setting(con, uid, "notify.messages", True) is False:
        return
    if not row["room_id"] and not dm.can_write(con, sender, uid):
        return
    msg = dm.get_message(con, mid)
    if msg is None or msg["deleted"]:
        return
    # Сохраняем интервал только для уведомлений, переданных в транспорт.
    if len(_pushed) >= 5000 and key not in _pushed:
        del _pushed[min(_pushed, key=_pushed.get)]
    _pushed[key] = now
    await hook(tg_id, row["username"], row["display_name"], msg)


@router.get("/dm/threads")
async def list_threads(request: Request, s: Session = Depends(session)):
    return {"threads": dm.threads(request.app.state.con, s.user_id)}


@router.post("/dm/threads")
async def open_thread(request: Request, s: Session = Depends(session)):
    """Личный тред с другом по нику: есть — тот же, нет — новый."""
    data = await small_body(request)
    name = data.get("username")
    if not isinstance(name, str) or not name.strip():
        raise ApiError(400, "bad_request", "Нужен username")
    try:
        with session_write(request, s) as con:
            tid = dm.thread_with(con, s.user_id, name)
    except dm.DMError as e:
        raise _err(e) from None
    return {"id": tid}


@router.get("/dm/threads/{thread_id}/messages")
async def list_messages(thread_id: str, request: Request, before: int | None = None, limit: int = dm.PAGE,
                        before_id: str | None = None, s: Session = Depends(session)):
    try:
        return dm.message_page(request.app.state.con, s.user_id, thread_id, before, limit, before_id)
    except dm.DMError as e:
        raise _err(e) from None


@router.post("/dm/threads/{thread_id}/messages")
async def send(thread_id: str, request: Request, response: Response, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            msg, fresh = dm.send(con, s.user_id, thread_id, data)
    except dm.DMError as e:
        raise _err(e) from None
    if fresh:
        response.status_code = 201
        _publish(request, thread_id, {"type": "dm.message", "message": msg}, sender=s.user_id)
    return msg


@router.patch("/dm/messages/{message_id}")
async def edit(message_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            msg = dm.edit(con, s.user_id, message_id, data.get("text"))
    except dm.DMError as e:
        raise _err(e) from None
    _publish(request, msg["thread_id"], {"type": "dm.edit", "message": msg})
    return msg


@router.delete("/dm/messages/{message_id}")
async def delete(message_id: str, request: Request, s: Session = Depends(session)):
    try:
        with session_write(request, s) as con:
            msg = dm.delete(con, s.user_id, message_id)
    except dm.DMError as e:
        raise _err(e) from None
    _publish(request, msg["thread_id"], {"type": "dm.delete", "message": msg})
    return msg


@router.post("/dm/threads/{thread_id}/read")
async def read(thread_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            at = dm.read(con, s.user_id, thread_id, data.get("at"))
    except dm.DMError as e:
        raise _err(e) from None
    me = F.user_row(request.app.state.con, s.user_id)
    _publish(request, thread_id, {"type": "dm.read", "thread_id": thread_id, "user": me["username"] if me else None, "at": at})
    return {"at": at}
