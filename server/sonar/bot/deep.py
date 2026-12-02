"""Sonar Deep в боте: экран подписки и баланса, уведомления об оплате, закрытая группа подписчиков (BOT.md §2.13).

Группа — `SONAR_DEEP_CHAT_ID`, бот в ней админ с правом приглашать, банить и одобрять заявки. Ссылка — с заявкой
на вступление (сутки): пустит только тот Telegram, которому бот её выдал, и только с действующей Deep (`join_request`),
пересланная ссылка чужого не впустит. Кому бот её выдал — того он и выгонит, когда Deep кончится (`deep_chat_loop`).
Без переменной группы нет — экран просто не показывает кнопку.
"""
from __future__ import annotations

import asyncio
import logging
import time

from .. import payments, subs
from ..db import now_ms
from .emoji import e, h
from .screens import date_ru
from .ui import Btn, Screen, quote

log = logging.getLogger(__name__)
INVITE_TTL_S = 86400
KICK_EVERY_S = 1800
OUTCOMES = {"paid": ("success", "Оплата"), "refunded": ("warning", "Возврат"),
            "chargeback": ("warning", "Чарджбек"), "disputed": ("warning", "Спор по оплате"),
            "mismatch": ("warning", "Сумма не совпала — подписка не выдана")}


def deep_screen(con, user, settings) -> Screen:
    deep = subs.effective(con, user.id)
    bal = payments.balance(con, user.id)
    if deep is None:
        state = "Не подключена."
    elif deep.via == "seat":
        owner = con.execute("SELECT username FROM users WHERE id = ?", (deep.owner_id,)).fetchone()
        state = f"Место в подписке @{h(owner[0]) if owner else '?'} · до {date_ru(deep.ends_at)}"
    else:
        state = f"{subs.PLANS[deep.plan][0]} · до {date_ru(deep.ends_at)}"
    html = (f"{e('badge_diamond')} <b>Sonar Deep</b>\n" + quote(state, "Подписка")
            + quote(f"{bal} ₽ — копится с рефералки, тратится только на Deep, вывести нельзя.", "Баланс"))
    kb = [[Btn("Оформить на сайте", "web", url=f"{settings.site_url}/pay?u={user.username}")]]
    if deep is not None and settings.deep_chat_id:
        kb.append([Btn("Чат подписчиков", "users", "deep:chat")])
    kb.append([Btn("Назад", "back", "profile")])
    return Screen(html=html, kb=kb)


async def invite(ctx, user) -> str | None:
    """Ссылка-заявка в группу подписчиков. None — нет группы, нет Deep или Telegram не дал ссылку."""
    chat = ctx.settings.deep_chat_id
    con = ctx.accounts.con
    if not chat or not user.tg_id or subs.effective(con, user.id) is None:
        return None
    try:
        link = await ctx.bot.create_chat_invite_link(chat, name=f"deep #{user.number}", creates_join_request=True,
                                                     expire_date=int(time.time()) + INVITE_TTL_S)
    except Exception:  # noqa: BLE001
        log.exception("ссылка в группу Deep для #%s", user.number)
        return None
    con.execute("INSERT INTO deep_chat (user_id, tg_id, invited_at) VALUES (?,?,?)"
                " ON CONFLICT(user_id) DO UPDATE SET tg_id = excluded.tg_id, invited_at = excluded.invited_at",
                (user.id, user.tg_id, now_ms()))
    return link.invite_link


def may_join(con, tg_id: int) -> bool:
    """Заявку в группу одобряем, только если ссылку бот выдавал этому Telegram и у аккаунта сейчас есть Deep."""
    rows = con.execute("SELECT d.user_id FROM deep_chat d JOIN users u ON u.id = d.user_id"
                       " WHERE d.tg_id = ? AND u.banned = 0", (tg_id,)).fetchall()
    return any(subs.effective(con, r["user_id"]) is not None for r in rows)


async def join_request(ctx, req) -> None:
    """`chat_join_request` из группы подписчиков: свой — впустить, чужой (пересланная ссылка) — отклонить."""
    chat = ctx.settings.deep_chat_id
    if not chat or req.chat.id != chat:
        return
    tg_id = req.from_user.id
    try:
        if may_join(ctx.accounts.con, tg_id):
            await ctx.bot.approve_chat_join_request(chat, tg_id)
        else:
            log.info("заявка в группу Deep от %s отклонена: ссылку выдавали не ему или Deep нет", tg_id)
            await ctx.bot.decline_chat_join_request(chat, tg_id)
    except Exception:  # noqa: BLE001
        log.exception("заявка в группу Deep от %s", tg_id)


async def payment_notice(ctx, order_id: str, outcome: str) -> None:
    """`app.state.on_payment`: владельцу — что случилось с оплатой; оплатившему — спасибо и ссылка в группу."""
    con = ctx.accounts.con
    order = payments.get(con, order_id)
    if order is None:
        return
    user = ctx.accounts.by_id(order.user_id) if order.user_id else None
    icon, title = OUTCOMES.get(outcome, ("info", outcome))
    who = f"@{h(user.username)} (#{user.number})" if user else "удалённый аккаунт"
    if ctx.settings.owner_tg_id:
        line = f"{who} · {subs.PLANS[order.plan][0]} · {order.months} мес. · {order.amount} ₽\n{order.id}"
        try:
            await ctx.shower.send(ctx.settings.owner_tg_id, Screen(html=f"{e(icon)} <b>{title}</b>\n" + quote(line)))
        except Exception:  # noqa: BLE001
            log.exception("владельцу об оплате %s", order_id)
    if outcome != "paid" or user is None or not user.tg_id:
        return
    deep = subs.effective(con, user.id)
    text = f"{e('success')} <b>Sonar Deep подключена</b>\n" + quote(
        f"{subs.PLANS[order.plan][0]} до {date_ru(deep.ends_at)}." if deep else "Спасибо за оплату!")
    kb = []
    link = await invite(ctx, user)
    if link:
        kb.append([Btn("Чат подписчиков", "users", url=link)])
    try:
        await ctx.shower.send(user.tg_id, Screen(html=text, kb=kb))
    except Exception:  # noqa: BLE001
        log.exception("оплатившему #%s", user.number)


async def kick_expired(ctx) -> int:
    """Кого бот пускал в группу, а Deep у них кончился (или аккаунт удалён) — выгнать. Вернёт, скольких."""
    chat = ctx.settings.deep_chat_id
    if not chat:
        return 0
    con = ctx.accounts.con
    rows = con.execute("SELECT d.user_id, d.tg_id, COALESCE(u.banned, 1) AS gone FROM deep_chat d"
                       " LEFT JOIN users u ON u.id = d.user_id").fetchall()
    alive = subs.deep_ids(con, [r["user_id"] for r in rows if not r["gone"]])
    kicked = 0
    for r in rows:
        if r["user_id"] in alive:
            continue
        try:
            await ctx.bot.ban_chat_member(chat, r["tg_id"])
            await ctx.bot.unban_chat_member(chat, r["tg_id"], only_if_banned=True)   # выгнать, а не забанить навсегда
        except Exception:  # noqa: BLE001
            log.warning("не выгнал из группы Deep tg %s", r["tg_id"])
            continue
        con.execute("DELETE FROM deep_chat WHERE user_id = ?", (r["user_id"],))
        kicked += 1
    return kicked


async def deep_chat_loop(ctx) -> None:
    while True:
        try:
            n = await kick_expired(ctx)
            if n:
                log.info("из группы Deep выгнано: %s", n)
        except Exception:  # noqa: BLE001
            log.exception("чистка группы Deep")
        await asyncio.sleep(KICK_EVERY_S)
