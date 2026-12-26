"""Групповые чаты «Общий» / «Deep» (API.md «Групповые чаты», docs/COMMUNITY.md Э4): REST + живые события
`group.message` / `group.edit` / `group.delete` через `live.Hub`. Правила — в `sonar/groups.py`."""
from __future__ import annotations

import time

from fastapi import APIRouter, Depends, Request, Response

from .. import groups
from ..sessions import Session
from .auth import body as small_body
from .deps import _keep, session, session_write
from .errors import ApiError

router = APIRouter()

# пуш ботом — не чаще раза в 10 минут на чат и получателя (как у ЛС, api/dm.py)
PUSH_GAP_S = 600
_pushed: dict[tuple[str, str, bool], float] = {}
# упоминаний-пушей от одного автора — не больше MENTION_MAX за PUSH_GAP_S (иначе @-спам по всем подряд)
MENTION_MAX = 5
_mentions: dict[str, list[float]] = {}


def _err(e: groups.GroupError) -> ApiError:
    headers = {"Retry-After": str(e.extra["retry_after"])} if e.extra and "retry_after" in e.extra else None
    return ApiError(e.status, e.code, e.message, headers=headers, extra=e.extra)


def _owner(request: Request) -> int | None:
    return request.app.state.settings.owner_tg_id


def _publish(request: Request, chat: str, event: dict, author_id: str, push: bool = False) -> None:
    """Живое событие тем подключённым, у кого есть доступ к чату и кто не заблокировал автора, — в фоне.
    Пуш ботом (`push`) — упомянутым и тем, у кого включён `notify.group_chats`, если Sonar у них закрыт."""
    con, hub = request.app.state.con, request.app.state.hub
    online = list(hub.users)
    targets = groups.live_targets(con, chat, author_id, online, _owner(request))
    if targets:
        _keep(request, hub.to_users(targets, event))
    hook = getattr(request.app.state, "on_group", None)
    if not push or hook is None:
        return
    msg = event["message"]
    for user, mention in groups.push_targets(con, chat, msg["text"], author_id, online, _owner(request)):
        _keep(request, _deliver_notice(request.app.state, chat, msg["id"], author_id,
                                       user["id"], user["tg_id"], mention))


async def _deliver_notice(state, chat: str, mid: str, author_id: str, uid: str, tg_id: int, mention: bool) -> None:
    hook = getattr(state, "on_group", None)
    if hook is None or state.hub.online(uid):
        return
    key = (chat, uid, mention)
    now = time.monotonic()
    last = _pushed.get(key)
    if last is not None and now - last < PUSH_GAP_S:
        return
    msg = groups.notice_message(state.con, chat, mid, author_id, uid, tg_id, mention, state.settings.owner_tg_id)
    if msg is None:
        return
    # Отменённые уведомления не расходуют лимит автора и интервал получателя.
    if mention:
        log = [t for t in _mentions.get(author_id, []) if now - t < PUSH_GAP_S]
        if len(log) >= MENTION_MAX:
            return
        if len(_mentions) >= 5000 and author_id not in _mentions:
            del _mentions[min(_mentions, key=lambda author: _mentions[author][-1])]
        _mentions[author_id] = log + [now]
    if len(_pushed) >= 5000 and key not in _pushed:
        del _pushed[min(_pushed, key=_pushed.get)]
    _pushed[key] = now
    await hook(tg_id, chat, msg, mention)


@router.get("/groups")
async def list_chats(request: Request, s: Session = Depends(session)):
    con = request.app.state.con
    on, until = groups.muted_until(con, s.user_id)
    return {"chats": groups.chats(con, s.user_id, _owner(request)), "muted": on, "muted_until": until}


@router.post("/groups/mute")
async def mute(request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            return groups.mute(con, s.user_id, _owner(request), data.get("username"),
                               data.get("minutes"), data.get("reason"))
    except groups.GroupError as e:
        raise _err(e) from None


@router.delete("/groups/mute/{username}")
async def unmute(username: str, request: Request, s: Session = Depends(session)):
    try:
        groups.unmute(request.app.state.con, s.user_id, _owner(request), username)
    except groups.GroupError as e:
        raise _err(e) from None
    return {"ok": True}


@router.get("/groups/{chat}/messages")
async def list_messages(chat: str, request: Request, before: int | None = None, limit: int = groups.PAGE,
                        before_id: str | None = None, s: Session = Depends(session)):
    try:
        return {"messages": groups.messages(request.app.state.con, s.user_id, chat, _owner(request), before, limit, before_id)}
    except groups.GroupError as e:
        raise _err(e) from None


@router.post("/groups/{chat}/messages")
async def send(chat: str, request: Request, response: Response, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            msg, fresh = groups.send(con, s.user_id, chat, data, _owner(request))
    except groups.GroupError as e:
        raise _err(e) from None
    if fresh:
        response.status_code = 201
        _publish(request, chat, {"type": "group.message", "message": msg}, s.user_id, push=True)
    return msg


@router.patch("/groups/{chat}/messages/{message_id}")
async def edit(chat: str, message_id: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            msg = groups.edit(con, s.user_id, chat, message_id, data.get("text"), _owner(request))
    except groups.GroupError as e:
        raise _err(e) from None
    _publish(request, chat, {"type": "group.edit", "message": msg}, _author_id(request, message_id))
    return msg


@router.delete("/groups/{chat}/messages/{message_id}")
async def delete(chat: str, message_id: str, request: Request, s: Session = Depends(session)):
    try:
        msg = groups.delete(request.app.state.con, s.user_id, chat, message_id, _owner(request))
    except groups.GroupError as e:
        raise _err(e) from None
    _publish(request, chat, {"type": "group.delete", "message": msg}, _author_id(request, message_id))
    return msg


@router.post("/groups/{chat}/read")
async def read(chat: str, request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        with session_write(request, s) as con:
            return {"at": groups.read(con, s.user_id, chat, data.get("at"), _owner(request))}
    except groups.GroupError as e:
        raise _err(e) from None


def _author_id(request: Request, message_id: str) -> str:
    r = request.app.state.con.execute("SELECT from_id FROM group_messages WHERE id = ?", (message_id,)).fetchone()
    return r["from_id"] if r else ""
