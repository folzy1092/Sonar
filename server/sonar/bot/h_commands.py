"""Команды `/start`: в группе и в личке, быстрые ссылки `?start=…` (BOT.md)."""
from __future__ import annotations

import time

from aiogram import F
from aiogram.filters import Command, CommandObject, CommandStart
from aiogram.fsm.context import FSMContext
from aiogram.types import Message, InlineKeyboardButton, InlineKeyboardMarkup

from ..companion import issue_hq_link

from . import giveaway
from . import screens as S
from .h_base import allow_group_reply, Ctx, home, report_gate, router
from .h_link import start_link

_start_group_last: dict[int, float] = {}   # chat_id → time.monotonic() последнего ответа /start в группе


@router.message(F.chat.type == "private", F.text.lower().in_({"/славик", "/славик@sonarmusicapp", "/slavik", "/slavik@sonarmusicapp", "/hq"}))
async def cmd_slavik(msg: Message, ctx: Ctx):
    if (not msg.from_user or msg.chat.type != "private" or msg.chat.id != msg.from_user.id
            or not ctx.is_owner(msg.from_user.id) or msg.forward_origin or msg.via_bot or msg.business_connection_id):
        return
    try:
        url = issue_hq_link()
    except OSError:
        url = None
    if not url:
        await msg.answer("SlavaHQ сейчас недоступен.")
        return
    keyboard = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="Открыть SlavaHQ", url=url)]
    ])
    try:
        await msg.answer("Одноразовый вход на 5 минут. Открывай в своём браузере. "
                         "Он запомнит вход до выхода или очистки данных. Не делись ссылкой.",
                         protect_content=True, reply_markup=keyboard)
    except Exception:
        # Never put the login link in Telegram error reports.
        return


@router.message(CommandStart(), F.chat.type != "private")
async def cmd_start_group(msg: Message, ctx: Ctx):
    """В группах (чат «Sonar Chat», комментарии, закрытая группа Deep) меню не открываем: всё в личке.
    Не чаще одного ответа на чат за `STATUS_GROUP_GAP_S`, как у `/status`: иначе любой участник флудит ответами бота."""
    if not allow_group_reply(_start_group_last, msg.chat.id, time.monotonic()):
        return
    await ctx.shower.send(msg.chat.id, S.group_start(ctx.bot_username), reply_to=msg.message_id)


@router.message(CommandStart())
async def cmd_start(msg: Message, command: CommandObject, state: FSMContext, ctx: Ctx):
    await state.clear()
    arg = command.args or ""
    if arg.startswith("ref_"):
        await state.update_data(ref=arg[4:])
    action = start_action(arg)
    if arg.startswith("give_"):
        return await giveaway.start(ctx, msg, arg)
    if action == "link":
        return await start_link(ctx, msg, arg)
    if action == "report":
        return await start_report(ctx, msg)
    await ctx.shower.send(msg.chat.id, await home(ctx, msg.from_user.id))


def start_action(arg: str) -> str:
    """Что открыть по `t.me/SonarMusicApp?start=<arg>`: `link` (вход и привязка из приложения), `report` (ссылка «Баг или
    идея» с сайта, FIXES Э8 п. 3) или `home`; `ref_` — метка, после неё тоже главная."""
    if arg.startswith(("link_", "tg_")):
        return "link"
    if arg in ("report", "support"):      # support — ссылка «Поддержка» с сайта (2026-12-06): то же обращение
        return "report"
    return "home"


async def start_report(ctx: Ctx, msg: Message) -> None:
    """`start=report`: сразу выбор «Баг / Идея»; гостю — сначала привязать аккаунт."""
    if ctx.accounts.by_tg(msg.from_user.id) is None:
        await ctx.shower.send(msg.chat.id, S.report_guest(ctx.settings))
        return
    if await report_gate(ctx, msg.chat.id, msg.from_user.id):
        await ctx.shower.send(msg.chat.id, S.report_kind())


@router.message(Command("giveaway"), F.chat.type == "private")
async def cmd_giveaway(msg: Message, command: CommandObject, ctx: Ctx):
    return await giveaway.command(ctx, msg, command.args or "")
