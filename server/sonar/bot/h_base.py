"""Общее для обработчиков бота: роутер, состояния ввода, контекст `Ctx`, мелкие помощники (BOT.md).

Модули `h_*` напрямую не импортировать — только через `handlers`: каждый при импорте вешает обработчики на `router`,
и порядок импорта в `handlers.py` — это порядок регистрации (тест `test_bot_handler_order.py`).
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING

from aiogram import Bot, Router
from aiogram.exceptions import TelegramBadRequest
from aiogram.fsm.state import State, StatesGroup
from aiogram.types import Message

from .. import builds, subs, web_login_codes
from ..accounts import Accounts, User
from ..config import Settings
from ..db import now_ms
from ..logs import LogGroup
from ..releases import Releases
from ..status import Status
from ..updater import Updater
from . import screens as S
from .emoji import e
from .support import Support
from .ui import Screen, Shower

if TYPE_CHECKING:
    from .closed_releases import ClosedReleases

router = Router()
LINK_TTL_S = 5 * 60
STATUS_GROUP_GAP_S = 45   # не чаще одного ответа /start и /status на группу


class Login(StatesGroup):
    login = State()
    password = State()


class Reg(StatesGroup):
    login = State()
    password = State()
    again = State()


class Report(StatesGroup):
    first = State()


class Post(StatesGroup):
    """Пост в канал с кнопками (BOT.md §2.6д)."""
    message = State()
    button_text = State()
    button_url = State()


class PackAdd(StatesGroup):
    wait = State()


class RelAdd(StatesGroup):
    """Владелец закрепляет проверенную версию (BOT.md §2.12)."""
    url = State()
    version = State()
    notes = State()
    targets = State()


@dataclass
class Ctx:
    bot: Bot
    settings: Settings
    accounts: Accounts
    shower: Shower
    status: Status
    support: Support
    logs: LogGroup
    releases: Releases | None = None
    bot_username: str = "SonarMusicApp"
    updater: Updater | None = None
    github: builds.GitHub | None = None     # выпуск сборок из бота (bot/publishing.py)
    closed_releases: ClosedReleases | None = None  # источник будущего закрытого тестового контура

    def is_owner(self, tg_id: int) -> bool:
        return bool(self.settings.owner_tg_id) and tg_id == self.settings.owner_tg_id


# ---- общие шаги ----

def profile_screen(ctx: Ctx, user: User, tg_id: int) -> Screen:
    """Профиль со свежим кодом входа на сайт: код выдаётся на каждое открытие экрана (web_login_codes.py)."""
    week = ctx.accounts.totals(user, now_ms() - 7 * 86400_000)
    code = web_login_codes.issue(ctx.accounts.con, user.id, tg_id)
    lounge = bool(ctx.settings.deep_chat_id) and subs.effective(ctx.accounts.con, user.id) is not None
    return S.profile(user, ctx.accounts.services(user), week, ctx.settings, code, lounge)


async def home(ctx: Ctx, tg_id: int) -> Screen:
    user = ctx.accounts.by_tg(tg_id)
    return S.main(user, ctx.settings) if user else S.guest(ctx.settings)


async def say(ctx: Ctx, chat_id: int, html: str, reply_to: int | None = None) -> Message:
    return await ctx.shower.send(chat_id, Screen(html=html), reply_to=reply_to)


async def delete_quietly(msg: Message) -> None:
    try:
        await msg.delete()
    except TelegramBadRequest:
        pass


def staff_only(ctx: Ctx):
    return lambda m: ctx.support.ticket_for_staff_message(m) is not None


async def report_gate(ctx: Ctx, chat_id: int, tg_id: int) -> bool:
    """Можно ли начать обращение: поддержка подключена, обращения не заблокированы, открытого обращения нет."""
    if not ctx.support.staff_chat:
        await say(ctx, chat_id, "Поддержка пока не подключена.")
        return False
    block = ctx.support.block_of(tg_id)
    if block:
        await ctx.shower.send(chat_id, S.report_blocked(block))
        return False
    t = ctx.support.open_ticket(tg_id)
    if t:
        await say(ctx, chat_id, f"{e('info')} У тебя уже открыто обращение <code>#{t['id']}</code> — пиши сюда, всё уйдёт в поддержку.")
        return False
    return True


GROUP_CACHE_MAX = 4096


def allow_group_reply(last: dict[int, float], chat_id: int, now: float) -> bool:
    """Записи идут по времени вставки. Активные паузы не вытесняем."""
    while last:
        oldest = next(iter(last))
        if now - last[oldest] < STATUS_GROUP_GAP_S:
            break
        del last[oldest]
    if chat_id in last or len(last) >= GROUP_CACHE_MAX:
        return False
    last[chat_id] = now
    return True
