"""Ссылка на трек или плейлист в личке (BOT.md §2.14): разбор сообщения и кнопки списка (`sh:p:<код>:<стр>`,
`sh:t:<код>:<№ трека>`). Только чтение снимков: в медиатеку и в БД ничего не пишем, в сеть по ссылке не ходим."""
from __future__ import annotations

from aiogram.types import CallbackQuery, Message

from .. import list_shares, share_lookup, shares
from . import s_share as SS
from .h_base import Ctx
from .ui import Screen


def share_screen(ctx: Ctx, url: str) -> Screen:
    con = ctx.accounts.con
    parsed = share_lookup.parse_url(url)
    if parsed is None:
        return SS.notice(SS.UNSUPPORTED)
    kind = parsed[0]
    if kind == "t":
        data = shares.get(con, parsed[1])
        return SS.track_card(share_lookup.card_of(data)) if data else SS.notice(SS.NOT_FOUND)
    if kind == "p":
        data = list_shares.get(con, parsed[1])
        return SS.list_page(data, parsed[1], 0) if data else SS.notice(SS.NOT_FOUND)
    _, svc, ident = parsed
    card = share_lookup.direct_card(con, svc, ident)
    return SS.track_card(card) if card else SS.unknown_track(svc, ident)


async def share_message(ctx: Ctx, msg: Message) -> bool:
    """Личное сообщение со ссылкой → ответ-карточка. Нет ссылки — False (дальше «Не понял тебя»)."""
    url = share_lookup.find_url(msg.text)
    if url is None:
        return False
    await ctx.shower.send(msg.chat.id, share_screen(ctx, url), reply_to=msg.message_id)
    return True


def _num(text: str) -> int | None:
    return int(text) if text.isascii() and text.isdigit() and len(text) <= 4 else None


async def share_button(q: CallbackQuery, ctx: Ctx) -> None:
    parts = (q.data or "").split(":")
    if len(parts) != 4 or parts[1] not in ("p", "t") or _num(parts[3]) is None:
        return await q.answer()
    _, action, code, raw = parts
    n = _num(raw)
    data = list_shares.get(ctx.accounts.con, code)
    if data is None:
        await q.answer()
        return await ctx.shower.edit(q.message, SS.notice(SS.NOT_FOUND))
    if action == "p":
        await q.answer()
        return await ctx.shower.edit(q.message, SS.list_page(data, code, n))
    if n >= len(data["tracks"]):    # список изменился, пока сообщение висело: говорим и перерисовываем страницу
        await q.answer(SS.LIST_CHANGED)
        return await ctx.shower.edit(q.message, SS.list_page(data, code, n // SS.PAGE))
    await q.answer()
    card = share_lookup.ref_card(ctx.accounts.con, data["tracks"][n])
    await ctx.shower.edit(q.message, SS.track_card(card, back_cb=f"sh:p:{code}:{n // SS.PAGE}"))
