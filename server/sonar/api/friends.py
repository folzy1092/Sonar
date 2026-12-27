"""Друзья (API.md «Друзья», `sonar/friends.py`): заявки, список, отношение, блокировка, поиск по нику, «Схожесть».
Новая заявка и принятие — уведомление ботом `@SonarMusicApp` (`app.state.on_friend`)."""
from __future__ import annotations

import asyncio
from typing import Literal

from fastapi import APIRouter, Depends, Request, Response

from .. import friends as F
from .. import public_profile, taste_match
from ..db import now_ms
from ..sessions import Session
from .auth import body as small_body
from .deps import session, session_write
from .errors import ApiError

router = APIRouter()


def _err(e: F.FriendError) -> ApiError:
    return ApiError(e.status, e.code, e.message)


def _notify(request: Request, kind: str, to_id: str, from_id: str, request_id: str | None = None) -> None:
    """Сказать в боте (если Telegram привязан): `request` — новая заявка с кнопками, `accepted` — заявку приняли."""
    hook = getattr(request.app.state, "on_friend", None)
    con = request.app.state.con
    to, who = F.user_row(con, to_id), F.user_row(con, from_id)
    if hook is None or to is None or who is None or not to["tg_id"]:
        return
    task = asyncio.ensure_future(hook(kind, to["tg_id"], who["username"], who["display_name"], request_id))
    # цикл держит задачу слабой ссылкой — храним до конца, иначе сборщик может прибить её до отправки
    pending = request.app.state.__dict__.setdefault("friend_tasks", set())
    pending.add(task)

    def done(t: asyncio.Task) -> None:
        pending.discard(t)
        if not t.cancelled():
            t.exception()  # бот не роняет ответ API, а исключение не висит в логе «never retrieved»

    task.add_done_callback(done)


@router.get("/friends")
async def list_friends(request: Request, s: Session = Depends(session)):
    return {"friends": F.listing(request.app.state.con, s.user_id)}


@router.get("/friends/now")
async def friends_now(request: Request, s: Session = Depends(session)):
    """Полоска «Сейчас слушают друзья»: трек с позицией (досчитывает клиент от `updated_at`), в сети ли, устройство."""
    return {"now": now_ms(), "friends": F.now_listening(request.app.state.con, s.user_id)}


@router.get("/friends/requests")
async def list_requests(request: Request, s: Session = Depends(session)):
    return F.requests(request.app.state.con, s.user_id)


@router.post("/friends/requests", status_code=201)
async def send_request(request: Request, response: Response, s: Session = Depends(session)):
    data = await small_body(request)
    name = data.get("username")
    if not isinstance(name, str) or not name.strip():
        raise ApiError(400, "bad_request", "Нужен username")
    try:
        sent = F.send(request.app.state.con, s.user_id, name)
    except F.FriendError as e:
        raise _err(e) from None
    if sent.friends:
        response.status_code = 200
        _notify(request, "accepted", sent.to_id, s.user_id)
        return {"relation": "friend", "request_id": None}
    _notify(request, "request", sent.to_id, s.user_id, sent.request_id)
    return {"relation": "pending_out", "request_id": sent.request_id}


@router.post("/friends/requests/{request_id}/accept")
async def accept(request_id: str, request: Request, s: Session = Depends(session)):
    try:
        who = F.accept(request.app.state.con, s.user_id, request_id)
    except F.FriendError as e:
        raise _err(e) from None
    _notify(request, "accepted", who, s.user_id)
    return {"relation": "friend"}


@router.post("/friends/requests/{request_id}/decline", status_code=204)
async def decline(request_id: str, request: Request, s: Session = Depends(session)):
    try:
        F.decline(request.app.state.con, s.user_id, request_id)
    except F.FriendError as e:
        raise _err(e) from None
    return Response(status_code=204)


@router.delete("/friends/{username}", status_code=204)
async def unfriend(username: str, request: Request, s: Session = Depends(session)):
    try:
        F.remove(request.app.state.con, s.user_id, username)
    except F.FriendError as e:
        raise _err(e) from None
    return Response(status_code=204)


@router.get("/users/search")
async def search(request: Request, q: str = "", s: Session = Depends(session)):
    return {"users": F.search(request.app.state.con, s.user_id, q[:40])}


@router.get("/users/{username}/relation")
async def relation(username: str, request: Request, s: Session = Depends(session)):
    try:
        return F.relation(request.app.state.con, s.user_id, username)
    except F.FriendError as e:
        raise _err(e) from None


@router.get("/blocks")
async def list_blocks(request: Request, s: Session = Depends(session)):
    return {"users": F.blocks(request.app.state.con, s.user_id)}


@router.post("/users/{username}/block", status_code=204)
async def block(username: str, request: Request, s: Session = Depends(session)):
    try:
        with session_write(request, s) as con:
            change = F.block(con, s.user_id, username)
        await change.publish(con, request.app.state.hub)
    except F.FriendError as e:
        raise _err(e) from None
    return Response(status_code=204)


@router.delete("/users/{username}/block", status_code=204)
async def unblock(username: str, request: Request, s: Session = Depends(session)):
    try:
        F.unblock(request.app.state.con, s.user_id, username)
    except F.FriendError as e:
        raise _err(e) from None
    return Response(status_code=204)


@router.get("/friends/preview/{as_viewer}")
async def profile_preview(as_viewer: Literal["guest", "friend", "blocked"], request: Request, response: Response,
                          s: Session = Depends(session)):
    """Только собственная страница. Клиент не задаёт ни профиль, ни id друга."""
    response.headers["Cache-Control"] = "private, no-store"
    if as_viewer == "blocked":
        return {"visible": False}
    con = request.app.state.con
    owner = con.execute("SELECT id, username, display_name, number, created_at FROM users WHERE id = ? AND banned = 0",
                        (s.user_id,)).fetchone()
    if owner is None:
        raise ApiError(404, "not_found", "Такого профиля нет")
    return public_profile.preview(con, owner, now_ms(), friend=as_viewer == "friend")


@router.get("/friends/preview/{as_viewer}/likes")
async def preview_likes(as_viewer: Literal["guest", "friend"], request: Request, response: Response,
                        after: int = 0, s: Session = Depends(session)):
    response.headers["Cache-Control"] = "private, no-store"
    page = public_profile.likes_page(request.app.state.con, s.user_id, None, after, 50, preview_friend=as_viewer == "friend")
    if page is None:
        raise ApiError(404, "not_found", "Такого раздела нет")
    return page


@router.get("/users/{username}/taste")
async def taste(username: str, request: Request, response: Response, s: Session = Depends(session)):
    """«Схожесть»: только другу (`403 not_friends`), себе — `400 self`; учитывает настройки обоих друзей."""
    response.headers["Cache-Control"] = "private, no-store"
    con = request.app.state.con
    try:
        owner = F.user_by_name(con, username)
    except F.FriendError as e:
        raise _err(e) from None
    if owner["id"] == s.user_id:
        raise ApiError(400, "self", "Это твой профиль")
    if not F.are_friends(con, s.user_id, owner["id"]):
        raise ApiError(403, "not_friends", "Схожесть видят только друзья")
    settings = public_profile._settings(con, owner["id"])
    mine = public_profile._settings(con, s.user_id)

    def shared(section: str) -> bool:
        key = "privacy." + section
        return (F.visible(con, owner["id"], s.user_id, settings.get(key))
                and F.visible(con, s.user_id, owner["id"], mine.get(key)))

    stats_open, likes_open = shared("stats"), shared("likes")
    if not stats_open and not likes_open:
        raise ApiError(403, "private", "Профиль закрыт")

    def compute():
        me = taste_match.side(con, s.user_id, stats_open, likes_open)
        them = taste_match.side(con, owner["id"], stats_open, likes_open)
        return taste_match.match(me, them)

    # в ключе кэша — и что открыто: закрыл друг Любимые — старый ответ с общими лайками не отдаём
    result = taste_match.cached((s.user_id, owner["id"], stats_open, likes_open), compute)
    if result is None:
        return Response(status_code=204, headers={"Cache-Control": "private, no-store"})
    # Карточки не в часовом кэше схожести: скрытый прямо сейчас плейлист/лайк больше не источник фото и ссылки.
    if stats_open and result["artists"]:
        visible = public_profile.for_viewer(con, owner["id"], s.user_id, settings)
        peer_visible = public_profile.for_viewer(con, s.user_id, owner["id"], mine)
        if not likes_open:
            visible["privacy.likes"] = peer_visible["privacy.likes"] = "nobody"
        if not shared("playlists"):
            peer_visible["privacy.playlists"] = "nobody"
        cards = public_profile.artist_cards(con, owner["id"], [a["name"] for a in result["artists"]], visible,
                                            peer=(s.user_id, peer_visible))
        result = {**result, "artists": [{**a, **cards.get(a["name"], {})} for a in result["artists"]]}
    return {**result, "user": F.member(con, owner)}
