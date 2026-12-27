"""Вход и привязка из приложения через бота, уведомления о друзьях и сообщениях (BOT.md §3, API.md §1)."""
from __future__ import annotations

import asyncio
import hashlib
import json
import math
import secrets
from datetime import datetime, timedelta

from aiogram.exceptions import TelegramAPIError, TelegramBadRequest
from aiogram.types import CallbackQuery, Message

from .. import sessions
from ..accounts import User
from ..db import now_ms
from . import screens as S
from .emoji import h
from .h_base import LINK_TTL_S, Ctx

LINK_GONE = "Ссылка истекла или уже использована — сделай новую в приложении"
_countdowns: set[asyncio.Task] = set()  # ссылки на задачи отсчёта, чтобы сборщик мусора не снял их на середине
APPROVE_DELAY_MS = 3000  # «Разрешить» принимается не раньше, чем через столько от создания ссылки: защита от «нажми, не глядя»


def approve_left_s(link: sessions.Link) -> int:
    """Сколько целых секунд до «Разрешить»: от серверного `created_at`, а не от запуска процесса; 0 — можно."""
    left_ms = link.created_at + APPROVE_DELAY_MS - now_ms()
    return min(math.ceil(APPROVE_DELAY_MS / 1000), max(0, math.ceil(left_ms / 1000)))


async def count_down_approve(ctx: Ctx, shown, login: str, who: str, code: str, shown_left: int) -> None:
    """Раз в секунду правит кнопки экрана входа: (3) → (2) → (1) → «Разрешить». Остаток — каждый раз от `created_at`.
    Потолок итераций — на случай прыжка часов; любой сбой Telegram просто кончает отсчёт (кнопка и так работает
    после порога — сервер проверяет время сам)."""
    for _ in range(APPROVE_DELAY_MS // 1000 + 2):
        link = sessions.get_link(ctx.accounts.con, code)
        if link is None or link.status != "pending":
            return
        left = approve_left_s(link)
        if left != shown_left:
            try:
                await ctx.shower.edit_markup(shown, S.link_approve(login, who, left, code))
            except TelegramAPIError:
                return
        shown_left = left
        if left == 0:
            return
        await asyncio.sleep(1)


async def start_link(ctx: Ctx, msg: Message, arg: str) -> None:
    kind, _, code = arg.partition("_")
    con = ctx.accounts.con
    link = sessions.get_link(con, code)
    if link is None or link.status != "pending" or link.kind != ("device" if kind == "link" else "tg_link"):
        await ctx.shower.send(msg.chat.id, S.link_done(LINK_GONE, ok=False))
        return
    if kind == "tg":
        owner = ctx.accounts.by_id(link.user_id)
        await ctx.shower.send(msg.chat.id, S.tg_link_confirm(owner.login, code))
        return
    user = ctx.accounts.by_tg(msg.from_user.id)
    if user is None:
        await ctx.shower.send(msg.chat.id, S.link_done("Этот Telegram не привязан к аккаунту Sonar. Войди в приложении "
                                                       "логином и паролем, а Telegram привяжи в «Аккаунте».", ok=False))
        return
    who = sessions.DeviceInfo.parse(link.data, internal=True).label()
    left = approve_left_s(link)
    shown = await ctx.shower.send(msg.chat.id, S.link_approve(user.login, who, left, code))
    task = asyncio.create_task(count_down_approve(ctx, shown, user.login, who, code, left))
    _countdowns.add(task)
    task.add_done_callback(_countdowns.discard)


async def link_button(q: CallbackQuery, ctx: Ctx) -> None:
    _, action, code = (q.data.split(":", 2) + ["", ""])[:3]
    con = ctx.accounts.con
    link = sessions.get_link(con, code)
    if link is not None and link.status == "pending" and action == "a" and link.kind == "device":
        left = approve_left_s(link)
        if left > 0:  # ранний «Разрешить»: сервер не доверяет виду кнопки, статус и экран не трогаем
            return await q.answer(f"Подожди ещё {left} сек., потом можно разрешить вход", show_alert=False)
    await q.answer()
    if link is None or link.status != "pending":
        return await ctx.shower.edit(q.message, S.link_done(LINK_GONE, ok=False))
    if action == "r":
        sessions.decide(con, link, "rejected")
        return await ctx.shower.edit(q.message, S.link_done("Вход отклонён", ok=False))
    if action == "a" and link.kind == "device":
        user = ctx.accounts.by_tg(q.from_user.id)
        if user is None or not sessions.decide(con, link, "approved", user.id):
            return await ctx.shower.edit(q.message, S.link_done(LINK_GONE, ok=False))
        return await ctx.shower.edit(q.message, S.link_done(f"Вход разрешён: {h(sessions.DeviceInfo.parse(link.data, internal=True).label())}"))
    if action == "t" and link.kind == "tg_link":
        owner = ctx.accounts.by_id(link.user_id)
        if owner is None:
            return await ctx.shower.edit(q.message, S.link_done(LINK_GONE, ok=False))
        # Этот Telegram уже в другом аккаунте — молча не переносим: ссылку мог прислать кто угодно.
        held = ctx.accounts.by_tg(q.from_user.id)
        if held is not None and held.id != owner.id:
            sessions.decide(con, link, "rejected")
            return await ctx.shower.edit(q.message, S.link_done(
                "Этот Telegram уже привязан к другому аккаунту. Чтобы перенести его, сначала отвяжи Telegram там, "
                "в «Аккаунте» → «Telegram», и привяжи снова.", ok=False))
        if not sessions.decide(con, link, "approved"):
            return await ctx.shower.edit(q.message, S.link_done(LINK_GONE, ok=False))
        ctx.accounts.link_tg(owner, q.from_user.id, q.from_user.username)
        return await ctx.shower.edit(q.message, S.success_linked(owner.login))


async def friend_notice(ctx: Ctx, kind: str, tg_id: int, username: str, display: str, request_id: str | None) -> None:
    """Сервер сообщает о друзьях (`app.state.on_friend`): новая заявка с кнопками или «приняли». Сбой — молча."""
    try:
        screen = (S.friend_request(username, display, request_id) if kind == "request" and request_id
                  else S.friend_accepted(username, display))
        await ctx.shower.send(tg_id, screen)
    except Exception:  # noqa: BLE001 — бот не должен ронять ответ API
        pass


async def friend_button(q: CallbackQuery, ctx: Ctx):
    """«Принять» / «Отклонить» под уведомлением о заявке: тот же `friends.accept` / `decline`, что у API."""
    from .. import friends as F
    parts = (q.data or "").split(":", 2)
    action, rid = (parts[1], parts[2]) if len(parts) == 3 else ("", "")
    user = ctx.accounts.by_tg(q.from_user.id)
    if user is None:
        return await q.answer("Сначала войди в Sonar", show_alert=True)
    con = ctx.accounts.con
    await q.answer()
    try:
        if action == "acc":
            who = F.user_row(con, F.accept(con, user.id, rid))
            me = F.user_row(con, user.id)
            # сначала — отправителю «приняли»: правка старого или пересланного сообщения может не пройти
            if who is not None and who["tg_id"] and me is not None:
                await friend_notice(ctx, "accepted", who["tg_id"], me["username"], me["display_name"], None)
            screen = S.friend_answered(True, who["username"] if who else None)
        elif action == "dec":
            F.decline(con, user.id, rid)
            screen = S.friend_answered(False, None)
        else:
            return
    except F.FriendError:
        screen = S.friend_gone()
    try:
        await ctx.shower.edit(q.message, screen)
    except Exception:  # noqa: BLE001 — сообщение старше 48 ч или переслано: дело уже сделано
        await ctx.shower.send(q.from_user.id, screen)


async def dm_notice(ctx: Ctx, tg_id: int, username: str, display: str, msg: dict) -> None:
    """Новое личное сообщение, а Sonar у получателя закрыт (`app.state.on_dm`). Сбой — молча."""
    try:
        await ctx.shower.send(tg_id, S.dm_message(username, display, msg))
    except Exception:  # noqa: BLE001
        pass


async def group_notice(ctx: Ctx, tg_id: int, chat: str, msg: dict, mention: bool) -> None:
    """Пуш о групповом чате, а Sonar у получателя закрыт (`app.state.on_group`). Сбой — молча."""
    try:
        await ctx.shower.send(tg_id, S.group_message(chat, msg, mention))
    except Exception:  # noqa: BLE001
        pass


async def reaction_notice(ctx: Ctx, tg_id: int, item: dict) -> None:
    """Реакция друга, а Sonar у получателя закрыт (`app.state.on_reaction`). Сбой — молча."""
    try:
        await ctx.shower.send(tg_id, S.reaction(item))
    except Exception:  # noqa: BLE001
        pass


async def dm_button(q: CallbackQuery, ctx: Ctx):
    """«Пожаловаться» (сообщение уходит в группу поддержки) и «Заблокировать» под пушем о сообщении."""
    from .. import dm
    from .. import friends as F
    parts = (q.data or "").split(":", 2)
    action, value = (parts[1], parts[2]) if len(parts) == 3 else ("", "")
    user = ctx.accounts.by_tg(q.from_user.id)
    if user is None:
        return await q.answer("Сначала войди в Sonar", show_alert=True)
    con = ctx.accounts.con
    await q.answer()
    if action == "rep":
        msg = dm.get_message(con, value)
        # жаловаться можно только на сообщение из своего треда
        if msg is None or user.id not in dm.members(con, msg["thread_id"]):
            return
        chat = ctx.settings.support_group_id or ctx.settings.owner_tg_id
        if chat:
            try:
                await ctx.bot.send_message(chat, S.dm_report_card(user.username, msg["from"] or "?", msg["text"]), parse_mode="HTML")
            except Exception:  # noqa: BLE001
                pass
        screen = S.dm_reported()
    elif action == "blk":
        # по id сообщения, а не по нику: ник могли сменить, а старый — занять другой
        row = con.execute("SELECT thread_id, from_id FROM dm_messages WHERE id = ?", (value,)).fetchone()
        if row is None or user.id not in dm.members(con, row["thread_id"]) or row["from_id"] == user.id:
            return
        sender = F.user_row(con, row["from_id"])
        if sender is None:
            return
        try:
            change = F.block(con, user.id, sender["username"])
            if getattr(ctx, "hub", None) is not None:
                await change.publish(con, ctx.hub)
        except F.FriendError:
            return
        screen = S.dm_blocked(sender["username"])
    else:
        return
    try:
        await ctx.shower.edit(q.message, screen)
    except Exception:  # noqa: BLE001
        await ctx.shower.send(q.from_user.id, screen)


async def telegram_linked(ctx: Ctx, tg_id: int, user: User) -> None:
    """В приложении нажали «Разрешить» на быстрой ссылке из бота — сказать об этом в боте."""
    try:
        await ctx.shower.send(tg_id, S.success_linked(user.login))
    except Exception:  # noqa: BLE001 — бот не должен ронять ответ API
        pass


# ---- быстрая ссылка (BOT.md §3): подтверждение — в приложении, где уже вошли ----

async def quick_link(ctx: Ctx, msg: Message, tg_user) -> None:
    code = secrets.token_urlsafe(24)
    now = now_ms()
    ctx.accounts.con.execute(
        "INSERT INTO auth_links (code_hash, for_kind, for_json, status, created_at, expires_at) VALUES (?,?,?,?,?,?)",
        (hashlib.sha256(code.encode()).hexdigest(), "telegram", json.dumps({"id": tg_user.id, "username": tg_user.username}),
         "pending", now, now + LINK_TTL_S * 1000))
    until = (datetime.now() + timedelta(seconds=LINK_TTL_S)).strftime("%H:%M")
    shown = await ctx.shower.edit(msg, S.quick(f"{ctx.settings.site_url}/auth/{code}", until))

    async def expire():
        await asyncio.sleep(LINK_TTL_S)
        r = ctx.accounts.con.execute("SELECT status FROM auth_links WHERE code_hash = ?",
                                     (hashlib.sha256(code.encode()).hexdigest(),)).fetchone()
        if r and r["status"] == "pending":
            ctx.accounts.con.execute("UPDATE auth_links SET status = 'expired' WHERE code_hash = ?",
                                     (hashlib.sha256(code.encode()).hexdigest(),))
            try:
                await ctx.shower.edit(shown, S.quick_expired())
            except TelegramBadRequest:
                pass

    asyncio.create_task(expire())
