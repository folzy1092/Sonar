"""Входящие от друзей (API.md «Реакции и предложения», PACK_2 §12–§13): реакции на «сейчас играет» и «Предложить в
очередь». Доставка — живое событие `inbox.item` по `WS /api/live`, без соединения — опрос `GET /inbox?since=`; реакцию
тому, у кого Sonar не открыт, бот присылает в Telegram (`notify.reactions`, не чаще раза в 10 минут от одного к одному)."""
from __future__ import annotations

import time

from fastapi import APIRouter, Depends, Query, Request, Response

from .. import friends as F
from .. import inbox
from ..db import now_ms
from ..sessions import Session
from .auth import body as small_body
from .deps import session
from .dm import _keep
from .errors import ApiError

router = APIRouter()

PUSH_GAP_S = 600
_pushed: dict[tuple[str, str], float] = {}
# Sonar открыт и без сокета: iPhone опрашивает `GET /inbox` раз в минуту, пока на экране — тост покажет он сам.
POLL_FRESH_S = 90
_polled: dict[str, float] = {}


def _polling(user_id: str) -> bool:
    at = _polled.get(user_id)
    return at is not None and time.monotonic() - at < POLL_FRESH_S


def _err(e: inbox.InboxError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


def _deliver(request: Request, to_id: str, item: dict) -> None:
    async def send():
        con = request.app.state.con
        row = con.execute("SELECT from_id FROM inbox WHERE id=? AND to_id=?", (item["id"], to_id)).fetchone()
        if row and not F.either_blocked(con, row["from_id"], to_id):
            await request.app.state.hub.to_users([to_id], {"type": "inbox.item", "item": item})

    _keep(request, send())


def _push_reaction(request: Request, from_id: str, to_id: str, item: dict) -> None:
    """Бот — только тому, у кого Sonar закрыт (нет сокета и свежего опроса), есть Telegram и не выключено
    `notify.reactions`."""
    hook = getattr(request.app.state, "on_reaction", None)
    if hook is None or request.app.state.hub.online(to_id) or _polling(to_id):
        return
    key = (from_id, to_id)
    last = _pushed.get(key)
    if last is not None and time.monotonic() - last < PUSH_GAP_S:
        return
    con = request.app.state.con
    to = F.user_row(con, to_id)
    if to is None or not to["tg_id"] or F.setting(con, to_id, "notify.reactions", True) is False:
        return
    _pushed[key] = time.monotonic()
    if len(_pushed) > 5000:
        _pushed.clear()

    async def notify():
        if not F.either_blocked(con, from_id, to_id):
            await hook(to["tg_id"], item)

    _keep(request, notify())


@router.post("/reactions", status_code=201)
async def react(request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        item, to_id = inbox.react(request.app.state.con, s.user_id, data)
    except inbox.InboxError as e:
        raise _err(e) from None
    _deliver(request, to_id, item)
    _push_reaction(request, s.user_id, to_id, item)
    return item


@router.post("/suggestions", status_code=201)
async def suggest(request: Request, s: Session = Depends(session)):
    data = await small_body(request)
    try:
        item, to_id = inbox.suggest(request.app.state.con, s.user_id, data)
    except inbox.InboxError as e:
        raise _err(e) from None
    _deliver(request, to_id, item)
    return item


@router.post("/suggestions/{item_id}/answer")
async def answer(item_id: str, request: Request, s: Session = Depends(session)):
    """Ответ видят другие устройства получателя (событие ему же): карточка гаснет везде."""
    data = await small_body(request)
    try:
        item, _ = inbox.answer(request.app.state.con, s.user_id, item_id, data.get("action"))
    except inbox.InboxError as e:
        raise _err(e) from None
    _deliver(request, s.user_id, item)
    return item


@router.post("/inbox/{item_id}/read")
async def mark_read(item_id: str, request: Request, s: Session = Depends(session)):
    try:
        item = inbox.mark_read(request.app.state.con, s.user_id, item_id)
    except inbox.InboxError as e:
        raise _err(e) from None
    _deliver(request, s.user_id, item)
    return item


@router.get("/inbox")
async def listing(request: Request, response: Response, since: int = Query(0, ge=0, le=2**62),
                  since_id: str | None = Query(None, max_length=128), s: Session = Depends(session)):
    now = now_ms()
    if len(_polled) > 5000:
        _polled.clear()
    _polled[s.user_id] = time.monotonic()
    items = inbox.listing(request.app.state.con, s.user_id, since, now, since_id=since_id)
    response.headers["Cache-Control"] = "no-store"
    return {"items": items, "now": now}
