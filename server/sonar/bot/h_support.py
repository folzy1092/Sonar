"""Обращения в поддержку: первое сообщение и подтверждение «Отправлено»."""
from __future__ import annotations

import asyncio

from aiogram.fsm.context import FSMContext
from aiogram.types import Message

from . import screens as S
from .emoji import e
from .h_base import Ctx, Report, router, say

_albums: dict[str, int] = {}


async def ack(ctx: Ctx, msg: Message) -> None:
    """«✉️ Отправлено» / «📎 Прикреплено» — альбом одним «Прикреплено: N»."""
    media = bool(msg.photo or msg.video or msg.document or msg.voice or msg.animation or msg.audio or msg.video_note)
    if msg.media_group_id:
        first = msg.media_group_id not in _albums
        _albums[msg.media_group_id] = _albums.get(msg.media_group_id, 0) + 1
        if not first:
            return
        try:
            await asyncio.sleep(1.2)
        finally:
            n = _albums.pop(msg.media_group_id, 1)
        return await say(ctx, msg.chat.id, f"{e('attached')} Прикреплено: {n}", reply_to=msg.message_id)
    await say(ctx, msg.chat.id, f"{e('attached')} Прикреплено" if media else f"{e('sent')} Отправлено", reply_to=msg.message_id)


@router.message(Report.first)
async def report_first(msg: Message, state: FSMContext, ctx: Ctx):
    data = await state.get_data()
    await state.clear()
    block = ctx.support.block_of(msg.from_user.id)
    if block:      # заблокировали, пока человек писал
        return await ctx.shower.send(msg.chat.id, S.report_blocked(block))
    user = ctx.accounts.by_tg(msg.from_user.id)
    tid = await ctx.support.create(user, msg, data.get("kind", "bug"), data.get("platform", "windows"))
    kind = data.get("kind", "bug")
    await ctx.logs.event("🔧" if kind == "bug" else "💡", "Новое обращение", msg.from_user,
                         [f"<code>#{tid}</code> · {S.PLATFORMS.get(data.get('platform', 'windows'))}"])
    await ctx.shower.send(msg.chat.id, S.ticket_opened(tid))
