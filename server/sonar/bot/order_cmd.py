"""Команда `/order <номер заказа или transactionId>` (Э6, пункт G): карточка заказа оплаты прямо в боте.

Скрытая команда, только в личке: владелец и помощники с правом `panel` (`staff.allowed`); остальным бот молчит,
как на другие админ-команды. Номер — полный или последние 8 знаков (как в чеке и в уведомлениях `pay_notify`),
или `transactionId` кассы. Только чтение: кнопок с деньгами нет, зачесть и вернуть можно в админке (владелец).
В ответе нет почты покупателя и ключей: их в базе и не лежит (`admin/payments.py`).
"""
from __future__ import annotations

import sqlite3

from aiogram import F, Router
from aiogram.filters import Command, CommandObject
from aiogram.types import Message

from .. import payments, staff
from ..admin.payments import METHOD_NAMES, STATUS_NAMES
from ..pay_notify import _when
from .emoji import h
from .ui import Screen, quote

router = Router()

HELP = ("<b>Заказ оплаты</b>\n" + quote(
    "<code>/order номер</code> — заказ по номеру (целиком или последние 8 знаков, как в чеке) "
    "или по <code>transactionId</code> кассы"))
NOT_FOUND = "Заказ не найден."


def order_screen(con: sqlite3.Connection, order: payments.Order) -> Screen:
    row = con.execute("SELECT paid_at FROM payments WHERE id = ?", (order.id,)).fetchone()
    paid_at = row["paid_at"] if row else None
    u = con.execute("SELECT username, number FROM users WHERE id = ?", (order.user_id,)).fetchone() if order.user_id else None
    who = f"@{h(u['username'])} · #{u['number']}" if u else "аккаунт удалён"
    method = METHOD_NAMES.get(order.method, "не выбран" if order.method is None else "Platega")
    lines = [
        f"Заказ: <code>{h(order.id)}</code> (в чеке {h(order.id[-payments.SHORT_ID:])})",
        f"Статус: {h(STATUS_NAMES.get(order.status, order.status))}",
        f"Сумма: {order.amount} ₽",
        f"Способ: {h(method)}",
        f"Пользователь: {who}",
        f"Создан: {_when(order.created_at)}",
        f"Оплачен: {_when(paid_at) if paid_at else 'нет'}",
        f"transactionId: <code>{h(order.provider_id)}</code>" if order.provider_id else "transactionId: в кассе ещё не создан",
    ]
    return Screen(html="<b>Заказ оплаты</b>\n" + quote("\n".join(lines)))


@router.message(Command("order"), F.chat.type == "private")
async def cmd_order(msg: Message, command: CommandObject, ctx):
    if msg.from_user is None or not staff.allowed(ctx, msg.from_user.id, "panel"):
        return
    query = (command.args or "").strip()
    if not query:
        return await ctx.shower.send(msg.chat.id, Screen(html=HELP))
    order = payments.find(ctx.accounts.con, query.split()[0])
    if order is None:
        return await ctx.shower.send(msg.chat.id, Screen(html=NOT_FOUND))
    await ctx.shower.send(msg.chat.id, order_screen(ctx.accounts.con, order))
