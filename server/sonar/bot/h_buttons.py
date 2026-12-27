"""Единственный обработчик нажатий кнопок `on_button`: раздаёт по префиксу `callback_data`."""
from __future__ import annotations

import asyncio

from aiogram.exceptions import TelegramBadRequest
from aiogram.fsm.context import FSMContext
from aiogram.types import CallbackQuery

from .. import payments
from ..accounts import AccountError, User
from . import deep, giveaway
from . import screens as S
from .emoji import e
from .h_admin import admin_button, status_screen, update_button
from .h_base import Ctx, Login, Reg, Report, home, profile_screen, report_gate, router, say
from .h_link import dm_button, friend_button, link_button, quick_link
from .h_share import share_button
from .h_releases import post_button, rel_button, staff_button, versions_screen
from .ui import Btn, Screen

GUEST_OK = {"login", "register", "cancel", "quick", "noop", "status"}


@router.callback_query()
async def on_button(q: CallbackQuery, state: FSMContext, ctx: Ctx):
    data = q.data or "noop"
    msg = q.message
    if data.startswith("gv:"):
        return await giveaway.callback(ctx, q)
    if data.startswith("t:"):
        return await staff_button(q, ctx)
    if data.startswith("lk:"):
        return await link_button(q, ctx)
    if data.startswith("upd:"):
        return await update_button(q, ctx)
    if data.startswith("adm:"):
        return await admin_button(q, ctx)
    if data.startswith("fr:"):
        return await friend_button(q, ctx)
    if data.startswith("dm:"):
        return await dm_button(q, ctx)
    if data.startswith("sh:"):    # список по ссылке из личного чата — и гостям (BOT.md §2.14)
        return await share_button(q, ctx)
    user = ctx.accounts.by_tg(q.from_user.id)
    head, _, rest = data.partition(":")
    if user is None and head not in GUEST_OK:
        await q.answer("Сначала войди в Sonar", show_alert=True)
        return await ctx.shower.edit(msg, S.guest(ctx.settings))
    edit = lambda s: ctx.shower.edit(msg, s)  # noqa: E731

    if head == "noop":
        return await q.answer()
    await q.answer()

    if head == "login":
        await state.set_state(Login.login)
        return await edit(S.login_ask())
    if head == "register":
        if not ctx.settings.registration_open:
            return await say(ctx, q.message.chat.id, S.ERRORS["registration_closed"])
        await state.set_state(Reg.login)
        return await edit(S.register_ask())
    if head == "cancel":
        await state.clear()
        await edit(S.bye())
        await asyncio.sleep(0.9)
        return await ctx.shower.send(msg.chat.id, await home(ctx, q.from_user.id))
    if head == "quick":
        await state.clear()
        return await quick_link(ctx, msg, q.from_user)
    if head == "status":
        return await edit(await status_screen(ctx, q.from_user.id, fresh=True, group=msg.chat.type != "private"))
    if head == "main":
        await state.clear()
        return await edit(S.main(user, ctx.settings))
    if head == "profile":
        return await edit(profile_screen(ctx, user, q.from_user.id))
    if head == "integration":
        return await edit(S.integration(ctx.accounts.token(user), ctx.settings))
    if head == "token":
        if rest == "new":
            ctx.accounts.new_token(user)
        elif rest == "ask_new":
            return await edit(S.ask("Старый токен перестанет работать. Обновить?", "token:new", "integration"))
        elif rest == "ask_revoke":
            return await edit(S.ask("Отозвать токен? Всё, что им пользуется, перестанет работать.", "token:revoke", "integration"))
        elif rest == "revoke":
            ctx.accounts.revoke_token(user)
        return await edit(S.integration(ctx.accounts.token(user), ctx.settings))
    if head == "referral":
        return await edit(S.referral(user, ctx.accounts.referral_count(user), ctx.bot_username,
                                     payments.balance(ctx.accounts.con, user.id)))
    if head == "deep":
        if rest == "chat":
            link = await deep.invite(ctx, user)
            if link is None:
                return await edit(Screen(html=f"{e('warning')} <b>Sonar Deep Lounge</b>\n" + S.quote(
                    "Ссылку сейчас не выдать: нет действующей Deep или Telegram не ответил. Попробуй позже."),
                    kb=[[Btn("Назад", "back", "profile")]]))
            return await edit(Screen(html=f"{e('users')} <b>Sonar Deep Lounge</b>\n" + S.quote(
                "Ссылка только для тебя, живёт сутки: бот пустит по ней лишь твой Telegram. Кончится Deep — выведет из чата."),
                kb=[[Btn("Войти в Lounge", "users", url=link)], [Btn("Назад", "back", "profile")]]))
        return await edit(profile_screen(ctx, user, q.from_user.id))
    if head == "versions":
        return await edit(versions_screen(ctx, user, q.from_user.id))
    if head == "rel":
        return await rel_button(q, rest, state, ctx)
    if head == "post":
        return await post_button(q, rest, state, ctx)
    if head == "logout":
        if rest != "yes":
            return await edit(S.logout_ask())
        try:
            ctx.accounts.unlink_tg(user)
        except AccountError as err:
            return await say(ctx, msg.chat.id, S.ERRORS[err.code])
        await ctx.logs.event("🔚", "Выход из бота", q.from_user, [f"Аккаунт: <code>@{user.username}</code>"])
        return await edit(S.guest(ctx.settings))
    if head == "stats":
        period = rest if rest in S.PERIODS else "week"
        return await edit(S.stats(period, ctx.accounts.stats(user, S.PERIODS[period][1])))
    if head == "services":
        return await edit(S.services(rest or None))
    if head == "report":
        return await report_button(q, rest, state, ctx, user)
    if head == "ticket":
        _, _, tid = rest.partition(":")
        t = ctx.support.ticket(tid)
        if t and t["tg_id"] == q.from_user.id and t["status"] == "open":
            await ctx.support.close(tid, notify_user=True)
            try:
                await msg.edit_reply_markup(reply_markup=None)
            except TelegramBadRequest:
                pass
        return None
    return None


async def report_button(q: CallbackQuery, rest: str, state: FSMContext, ctx: Ctx, user: User):
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    if not await report_gate(ctx, q.message.chat.id, q.from_user.id):
        return
    parts = rest.split(":") if rest else []
    if not parts:
        return await edit(S.report_kind())
    kind = parts[0] if parts[0] in ("bug", "idea") else "bug"
    if len(parts) == 1:
        return await edit(S.report_platform(kind))
    platform = parts[1] if parts[1] in ("windows", "ios", "android") else "windows"
    await state.set_state(Report.first)
    await state.update_data(kind=kind, platform=platform)
    return await edit(S.report_prompt(kind))
