"""Запасные обработчики сообщений: ответы поддержки, личка без команды, группы. Подключаются последними."""
from __future__ import annotations

import time

from aiogram import F
from aiogram.types import Message

from ..accounts import looks_like_token
from . import screens as S
from .emoji import e
from .h_base import Ctx, delete_quietly, router, say
from .h_share import share_message
from .h_support import ack
from .support import REPLY_FAILED, REPLY_SITE_ONLY

def reply_result_text(result: str) -> str:
    """Что сказать сотруднику после ответа пользователю (`Support.reply`)."""
    if result == REPLY_FAILED:
        return f"{e('warning')} В Telegram не дошло (бот заблокирован?) — ответ виден на сайте в кабинете"
    if result == REPLY_SITE_ONLY:
        return f"{e('sent')} Сохранено — человек увидит ответ на сайте"
    return f"{e('sent')} Ушло пользователю"


@router.message(F.chat.type == "private")
async def any_message(msg: Message, ctx: Ctx):
    # Ответ владельца на пересланное обращение (пока нет группы поддержки).
    t = ctx.support.ticket_for_staff_message(msg)
    if t:
        result = await ctx.support.reply(t, msg)
        return await say(ctx, msg.chat.id, reply_result_text(result), reply_to=msg.message_id)
    t = ctx.support.open_ticket(msg.from_user.id)
    if t:
        block = ctx.support.block_of(msg.from_user.id)
        if block:   # спам в открытое обращение: дальше не пересылаем
            return await ctx.shower.send(msg.chat.id, S.report_blocked(block))
        await ctx.support.forward(t, msg)
        return await ack(ctx, msg)
    if msg.text and looks_like_token(msg.text):
        await delete_quietly(msg)
        return await say(ctx, msg.chat.id, f"{e('warning')} Токены вставляй в приложении, не сюда. Сообщение удалил.")
    if msg.text and await share_message(ctx, msg):    # ссылка на трек или плейлист — карточкой (BOT.md §2.14)
        return
    await say(ctx, msg.chat.id, f"Не понял тебя {e('info')} Нажми /start — там всё кнопками.")


@router.message(F.chat.type.in_({"group", "supergroup"}))
async def group_message(msg: Message, ctx: Ctx):
    """Ответ в теме группы поддержки → пользователю."""
    if msg.from_user and msg.from_user.is_bot:
        return
    t = ctx.support.ticket_for_staff_message(msg)
    if not t or t["status"] != "open":
        return
    if msg.text and msg.text.strip().startswith("/close"):
        return await ctx.support.close(t["id"], notify_user=True)
    result = await ctx.support.reply(t, msg)
    if result == REPLY_FAILED:    # удачную доставку не комментируем; при сбое — коротко в тему
        await say(ctx, msg.chat.id, reply_result_text(result), reply_to=msg.message_id)


_started = time.monotonic()
