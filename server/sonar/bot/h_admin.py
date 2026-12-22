"""Обновление сервера из бота (`/update`), `/admin` владельца, `/status`."""
from __future__ import annotations

import asyncio
import time

from aiogram.exceptions import TelegramBadRequest
from aiogram.filters import Command
from aiogram.types import CallbackQuery, ChatJoinRequest, Message

from .. import staff
from ..admin import users as admin_users
from ..admin.auth import FACTORY_LOGIN, AdminAuth, AuthError
from ..db import now_ms
from ..updater import short
from . import deep
from . import screens as S
from .h_base import allow_group_reply, Ctx, router
from .ui import Btn, Screen

@router.chat_join_request()
async def deep_join(req: ChatJoinRequest, ctx: Ctx) -> None:
    await deep.join_request(ctx, req)


@router.message(Command("update"))
async def cmd_update(msg: Message, ctx: Ctx):
    if not staff.allowed(ctx, msg.from_user.id, "server"):
        return
    if ctx.updater is None or not ctx.updater.available():
        return await ctx.shower.send(msg.chat.id, S.update_unavailable())
    shown = await ctx.shower.send(msg.chat.id, S.update_checking())
    await ctx.shower.edit(shown, S.update_menu(await ctx.updater.check(force=True)))


async def update_button(q: CallbackQuery, ctx: Ctx) -> None:
    if not staff.allowed(ctx, q.from_user.id, "server"):
        return await q.answer("Только для владельца", show_alert=True)
    upd = ctx.updater
    if upd is None or not upd.available():
        await q.answer()
        return await ctx.shower.edit(q.message, S.update_unavailable())
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    action = (q.data or "").partition(":")[2]
    if upd.busy:
        return await q.answer("Перезапуск уже идёт", show_alert=True)
    await q.answer()
    if action in ("chk", "menu"):
        if action == "chk":
            await edit(S.update_checking())
        return await edit(S.update_menu(await upd.check(force=action == "chk")))
    if action == "rst":
        return await edit(S.update_restart_menu())
    if action == "rst_all":
        return await edit(S.update_confirm_restart())
    if action in ("rst_bot", "rst_api"):
        part = action[4:]
        _audit(ctx, q.from_user.id, "restart_" + part, part)
        await edit(S.update_part_pending(part))
        if part == "bot":
            notice = {"chat_id": q.message.chat.id, "message_id": q.message.message_id, "by": q.from_user.id}
            if not upd.restart_bot(notice):
                await edit(S.update_part_done(part, False))
            return None
        return await edit(S.update_part_done(part, await upd.restart_api()))
    if action == "site":
        await edit(S.update_checking())
        return await edit(S.update_site_done(await upd.update_site()))
    what = {"server": "server", "all": "all", "rst_yes": "restart"}.get(action)
    if what is None:
        return None
    st = await upd.check()
    await edit(S.update_pending(what, st))
    if not upd.request_restart(what, source="telegram", by=str(q.from_user.id), chat_id=q.message.chat.id,
                               message_id=q.message.message_id):
        await edit(S.update_unavailable())
    return None


def _audit(ctx: Ctx, tg_id: int, action: str, target: str) -> None:
    ctx.accounts.con.execute("INSERT INTO admin_audit (at, admin, action, target) VALUES (?,?,?,?)",
                             (now_ms(), f"telegram:{tg_id}", action, target))


async def announce_part(ctx: Ctx, part: str) -> None:
    """Опрос бота поднялся заново: итог — в то же сообщение, где нажали «Только бота»."""
    notice, ctx.updater.notice = ctx.updater.notice, None
    if notice:
        try:
            screen = S.update_part_done(part, True)
            await ctx.bot.edit_message_text(screen.html, chat_id=notice["chat_id"], message_id=notice["message_id"],
                                            parse_mode="HTML", reply_markup=screen.markup())
        except Exception:  # noqa: BLE001 — итог не должен ронять опрос
            pass
    await ctx.logs.event("🔄", "Бот перезапущен", lines=["опрос Telegram, HTTP не прерывался"])


async def announce_update(ctx: Ctx) -> None:
    """Первый старт после перезапуска из бота или админки: итог — в то же сообщение, и строкой в лог-группу."""
    if ctx.updater is None:
        return
    result = ctx.updater.take_result()
    if result is None:
        return
    screen = S.update_done(result)
    chat_id, message_id = result.get("chat_id"), result.get("message_id")
    try:
        if chat_id and message_id:
            await ctx.bot.edit_message_text(screen.html, chat_id=chat_id, message_id=message_id, parse_mode="HTML",
                                            reply_markup=screen.markup())
        elif result.get("source") != "telegram" and ctx.settings.owner_tg_id:
            await ctx.shower.send(ctx.settings.owner_tg_id, screen)
    except Exception:  # noqa: BLE001 — итог не должен ронять запуск
        pass
    word = {True: "ок", False: "версия не та", None: "версия не проверена"}[result["ok"]]
    await ctx.logs.event("🔄", "Сервер перезапущен" if result.get("what") == "restart" else "Сервер обновлён",
                         lines=[f"{short(result.get('old'))} → {short(result.get('current'))} · {word}",
                                f"запросил: {result.get('source')}"])


PASSWORD_SHOWN_S = 120   # сколько живёт сообщение с новым паролем админки


def _https_base(ctx: Ctx) -> str:
    base = (ctx.settings.public_url or ctx.settings.site_url or "").rstrip("/")
    return base if base.startswith("https://") else ""


def _admin_url(ctx: Ctx) -> str:
    """Ссылка на скрытую админку (свой хост и секретный путь); выключена — пусто, и кнопки «Открыть админку» нет."""
    st = ctx.settings
    return f"https://{st.admin_host}/{st.admin_path}/" if st.admin_host and st.admin_path else ""


def _owner_dm(msg: Message | None, uid: int) -> bool:
    # Called after ctx.is_owner(uid). Never put private admin controls in a group/forwarded menu.
    chat = getattr(msg, "chat", None)
    return getattr(chat, "type", None) == "private" and chat.id == uid


def _admin_menu(ctx: Ctx, private: bool) -> Screen:
    base = _https_base(ctx)
    return S.admin_menu(_admin_url(ctx) if private else "", f"{base}/diag" if base else "", allow_reset=private)


@router.message(Command("admin"))
async def cmd_admin(msg: Message, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    await ctx.shower.send(msg.chat.id, _admin_menu(ctx, _owner_dm(msg, msg.from_user.id)))


async def _delete_later(ctx: Ctx, chat_id: int, message_id: int, seconds: int) -> None:
    await asyncio.sleep(seconds)
    try:
        await ctx.bot.delete_message(chat_id, message_id)
    except TelegramBadRequest:
        pass


async def admin_button(q: CallbackQuery, ctx: Ctx) -> None:
    if not ctx.is_owner(q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    action = (q.data or "").partition(":")[2]
    private = _owner_dm(q.message, q.from_user.id)
    if action in {"pw", "pw_yes"}:
        # The new password is shown by editing the very same message. Owner identity
        # alone does not make that message private; check before rotating any credentials.
        if not private:
            return await q.answer("Сброс доступен только в личном чате с ботом. Открой там /admin.", show_alert=True)
    await q.answer()
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    if action == "menu":
        return await edit(_admin_menu(ctx, private))
    if action == "help":
        from .moderation import HELP
        return await edit(Screen(html=HELP, kb=[[Btn("Назад", "back", "adm:menu")]]))
    if action == "pw":
        return await edit(S.admin_reset_confirm(FACTORY_LOGIN))
    if action != "pw_yes":
        return None
    con = ctx.accounts.con
    try:
        password = AdminAuth(con).reset_password(FACTORY_LOGIN)   # argon2 ~0,1 с — раз в жизни, поток не нужен
    except AuthError:
        return await edit(_admin_menu(ctx, private))
    admin_users.audit(con, f"telegram:{q.from_user.id}", "reset_admin_password", FACTORY_LOGIN)
    shown = await edit(S.admin_reset_done(FACTORY_LOGIN, password, _admin_url(ctx), PASSWORD_SHOWN_S // 60))
    chat_id = q.message.chat.id
    asyncio.create_task(_delete_later(ctx, chat_id, getattr(shown, "message_id", q.message.message_id), PASSWORD_SHOWN_S))
    return None


_status_group_last: dict[int, float] = {}   # chat_id → time.monotonic() последнего ответа /status в группе


@router.message(Command("status"))
async def cmd_status(msg: Message, ctx: Ctx):
    tg_id = msg.from_user.id if msg.from_user else 0
    group = msg.chat.type != "private"
    if group:
        # В группе не чаще одного ответа за 45 с: остальные /status молча игнорируем, чтобы не флудить чат.
        if not allow_group_reply(_status_group_last, msg.chat.id, time.monotonic()):
            return
    await ctx.shower.send(msg.chat.id, await status_screen(ctx, tg_id, group=group),
                          reply_to=msg.message_id if group else None)


async def status_screen(ctx: Ctx, tg_id: int, fresh: bool = False, group: bool = False) -> Screen:
    """В группе — публичный вид, как у любого пользователя: подробности владельца (хранилище, ошибки) в чат не выводим.
    Принудительную проверку по кнопке «Обновить» (max_age_s=0) делает только владелец и только в личке; остальным —
    кэш на 60 с, иначе любой участник мог бы гонять проверки без конца."""
    owner = ctx.is_owner(tg_id)
    items = await ctx.status.current(max_age_s=0 if fresh and owner and not group else 60)
    return S.status(items, ctx.accounts.listening_now(), ctx.accounts.users_count(), ctx.status.uptime(),
                    ctx.is_owner(tg_id) and not group, ctx.status.never_ok(), day=ctx.accounts.listeners_24h())
