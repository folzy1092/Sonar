"""Личные сообщения (API.md «Личные сообщения», docs/DM.md §2): REST + живые события через `live.Hub`.
**Без сквозного шифрования** — сервер видит текст (написано в API.md и на сайте /privacy). Хранение — 30 дней."""
from __future__ import annotations

import asyncio
import time

from fastapi import APIRouter, Depends, Request, Response

from .. import dm
from .. import friends as F
from ..sessions import Session
from .auth import body as small_body
from .deps import session
from .errors import ApiError

router = APIRouter()

# пуш ботом — тому, у кого Sonar не открыт, не чаще раза в 10 минут на тред
PUSH_GAP_S = 600
_pushed: dict[tuple[str, str], float] = {}


def _err(e: dm.DMError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


def _keep(request: Request, coro) -> None:
    pending = request.app.state.__dict__.setdefault("bg_tasks", set())
    task = asyncio.ensure_future(coro)
    pending.add(task)
    task.add_done_callback(lambda t: (pending.discard(t), None if t.cancelled() else t.exception()))


def _publish(request: Request, thread_id: str, event: dict, sender: str | None = None) -> None:
    """Живое событие участникам — в фоне: медленный получатель не держит ответ отправителю. Пуш ботом — тем, у кого
    нет живого соединения и не выключено `notify.messages`."""
    con = request.app.state.con
    hub = request.app.state.hub
    who = dm.members(con, thread_id)
    _keep(request, hub.to_users(who, event))
    if sender is None or event.get("type") != "dm.message":
        return
    hook = getattr(request.app.state, "on_dm", None)
    if hook is None:
        return
    msg = event["message"]
    me = F.user_row(con, sender)
    for uid in who:
        if uid == sender or hub.online(uid):
            continue
        key = (thread_id, uid)
        last = _pushed.get(key)
        # не `get(key, 0)`: monotonic считается от загрузки машины, на свежем контейнере он меньше PUSH_GAP_S
        if last is not None and time.monotonic() - last < PUSH_GAP_S:
            continue
        to = F.user_row(con, uid)
        if to is None or not to["tg_id"] or me is None or F.setting(con, uid, "notify.messages", True) is False:
            continue
        _pushed[key] = time.monotonic()
        if len(_pushed) > 5000:
            _pushed.clear()
        _keep(request, hook(to["tg_id"], me["username"], me["display_name"], msg))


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
        tid = dm.thread_with(request.app.state.con, s.user_id, name)
    except dm.DMError as e:
        raise _err(e) from None
    return {"id": tid}


@router.get("/dm/threads/{thread_id}/messages")
async def list_messages(thread_id: str, request: Request, before: int | None = None, limit: int = dm.PAGE,
                        before_id: str | None = None, s: Session = Depends(session)):
    try:
        return {"messages": dm.messages(request.app.state.con, s.user_id, thread_id, before, limit, before_id)}
    except dm.DMError as e:
        raise _err(e) from None


@router.post("/dm/threads/{thread_id}/messages")
async def send(thread_id: str, request: Request, response: Response, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        msg, fresh = dm.send(request.app.state.con, s.user_id, thread_id, data)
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
        msg = dm.edit(request.app.state.con, s.user_id, message_id, data.get("text"))
    except dm.DMError as e:
        raise _err(e) from None
    _publish(request, msg["thread_id"], {"type": "dm.edit", "message": msg})
    return msg


@router.delete("/dm/messages/{message_id}")
async def delete(message_id: str, request: Request, s: Session = Depends(session)):
    try:
        msg = dm.delete(request.app.state.con, s.user_id, message_id)
    except dm.DMError as e:
        raise _err(e) from None
    _publish(request, msg["thread_id"], {"type": "dm.delete", "message": msg})
    return msg


@router.post("/dm/threads/{thread_id}/read")
async def read(thread_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        at = dm.read(request.app.state.con, s.user_id, thread_id, data.get("at"))
    except dm.DMError as e:
        raise _err(e) from None
    me = F.user_row(request.app.state.con, s.user_id)
    _publish(request, thread_id, {"type": "dm.read", "thread_id": thread_id, "user": me["username"] if me else None, "at": at})
    return {"at": at}
