"""Sonar Deep в боте: уведомления об оплате, закрытая группа подписчиков (BOT.md §2.13).

Группа — `SONAR_DEEP_CHAT_ID`, бот в ней админ с правом приглашать, банить и одобрять заявки. Ссылка — с заявкой
на вступление (сутки): пустит только тот Telegram, которому бот её выдал, и только с действующей Deep (`join_request`),
пересланная ссылка чужого не впустит. Кому бот её выдал — того он и выгонит, когда Deep кончится (`deep_chat_loop`).
Без переменной группы нет — профиль просто не показывает кнопку «Sonar Deep Lounge».

Бот Deep не продаёт и не зовёт оплатить (решение 2026-12-06, правила Telegram: цифровое только за Stars): он держит
в курсе (экрана подписки и баланса в боте нет — всё в кабинете на сайте). Чек после оплаты, напоминания об
окончании (`send_reminders`), единственная кнопка про подписку — «Статус подписки» на сайт (`/account#subscription`);
в напоминаниях кнопка «Продлить» на тот же адрес. Слов «оплатить», «купить» и цен в напоминаниях нет.
"""
from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import Callable
from datetime import datetime, timedelta, timezone

from aiogram.exceptions import TelegramForbiddenError

from .. import payments, subs
from ..db import now_ms
from .emoji import e, h
from .screens import MONTHS
from .ui import Btn, Screen, quote

log = logging.getLogger(__name__)
INVITE_TTL_S = 86400
KICK_EVERY_S = 1800
DAY_MS = subs.DAY_MS
WEEK_DAYS = 7
ENDED_WINDOW_MS = 3 * DAY_MS     # «закончилась» шлём не позже трёх суток после конца: старых не будим при первом запуске
METHOD_NAMES = {2: "СБП", 3: "ЕРИП", 11: "карта", 12: "карта", 13: "крипта", 14: "SberPay"}   # методы Platega, payments.METHODS
MSK = timezone(timedelta(hours=3))
OUTCOMES = {"paid": ("success", "Оплата"), "refunded": ("warning", "Возврат"),
            "chargeback": ("warning", "Чарджбек"), "disputed": ("warning", "Спор по оплате"),
            "mismatch": ("warning", "Сумма не совпала — подписка не выдана")}


def date_ru(ms: int) -> str:
    """Дата по Москве (UTC+3): конец подписки в 01:00 МСК иначе показался бы вчерашним числом."""
    d = datetime.fromtimestamp(ms / 1000, tz=MSK)
    return f"{d.day} {MONTHS[d.month - 1]} {d.year}"


def _schedule_lines(con, user_id: str, deep: subs.Deep, now: int) -> list[str]:
    shown = subs.schedule_json(con, user_id, now, deep)
    plan_end, total_end = shown["plan_ends_at"], shown["subscription_ends_at"]
    lines = []
    if plan_end is not None:
        lines.append(f"Текущий тариф {subs.PLANS[deep.plan][0]} до: {date_ru(plan_end)}")
    if shown["next_plan"] is not None:
        lines.append(f"Затем {subs.PLANS[shown['next_plan']][0]} с: {date_ru(shown['next_plan_starts_at'])}")
    if total_end is not None:
        lines.append(f"Действует до: {date_ru(total_end)} (Sonar Deep в целом)")
    return lines


def status_btn(settings, user) -> Btn:
    """Единственная кнопка про подписку: бот не продаёт Deep и не зовёт оплатить (правила Telegram), только ведёт на сайт."""
    return Btn("Статус подписки", "web", url=f"{settings.site_url}/account#subscription")


def _current_recipient(con, user) -> bool:
    return bool(user.tg_id and con.execute(
        "SELECT 1 FROM users WHERE id = ? AND tg_id = ? AND banned = 0", (user.id, user.tg_id)
    ).fetchone())


async def invite(ctx, user, *, still_current: Callable[[], bool] | None = None) -> str | None:
    """Ссылка-заявка в группу подписчиков. None — нет группы, нет Deep или Telegram не дал ссылку."""
    chat = ctx.settings.deep_chat_id
    con = ctx.accounts.con
    if not chat or not _current_recipient(con, user) or subs.effective(con, user.id) is None:
        return None
    try:
        link = await ctx.bot.create_chat_invite_link(chat, name=f"deep #{user.number}", creates_join_request=True,
                                                     expire_date=int(time.time()) + INVITE_TTL_S)
    except Exception:  # noqa: BLE001
        log.exception("ссылка в группу Deep для #%s", user.number)
        return None
    # За время запроса могли отвязать Telegram или забрать место.
    if not _current_recipient(con, user) or subs.effective(con, user.id) is None:
        return None
    if still_current is not None and not still_current():
        return None
    con.execute("INSERT INTO deep_chat (user_id, tg_id, invited_at) VALUES (?,?,?)"
                " ON CONFLICT(user_id) DO UPDATE SET tg_id = excluded.tg_id, invited_at = excluded.invited_at",
                (user.id, user.tg_id, now_ms()))
    return link.invite_link


def may_join(con, tg_id: int) -> bool:
    """Заявку в группу одобряем, только если ссылку бот выдавал этому Telegram и у аккаунта сейчас есть Deep."""
    rows = con.execute("SELECT d.user_id FROM deep_chat d JOIN users u ON u.id = d.user_id"
                       " WHERE d.tg_id = ? AND u.tg_id = d.tg_id AND u.banned = 0", (tg_id,)).fetchall()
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
    now = now_ms()
    deep = subs.effective(con, user.id, now)
    receipt = [f"Заказ: <code>{h(order.id[-8:])}</code>", f"Тариф: {subs.PLANS[order.plan][0]}",
               f"Срок: {order.months} мес.", f"Сумма: {order.amount} ₽",
               f"Способ: {METHOD_NAMES.get(order.method, 'Platega')}", f"Дата: {date_ru(now_ms())}"]
    if deep:
        receipt.extend(_schedule_lines(con, user.id, deep, now))
    text = f"{e('success')} <b>Sonar Deep подключена</b>\n" + quote("\n".join(receipt), "Чек")
    kb = []
    link = await invite(ctx, user)
    if not _current_recipient(con, user):
        return
    if link:
        text += quote("Закрытый чат подписчиков. Ссылка действует 24 часа.", "Доступ в Sonar Deep Lounge")
        kb.append([Btn("Sonar Deep Lounge", "users", url=link)])
    try:
        await ctx.shower.send(user.tg_id, Screen(html=text, kb=kb))
    except Exception:  # noqa: BLE001
        log.exception("оплатившему #%s", user.number)


def _balance_period(con, user_id: str, subscription_id: int | None):
    """Период конкретной оплаты, в том числе если продление ещё не началось."""
    row = con.execute("SELECT id, plan, started_at, ends_at FROM subscriptions"
                      " WHERE user_id = ? AND source = 'balance' AND (? IS NULL OR id = ?)"
                      " ORDER BY id DESC LIMIT 1", (user_id, subscription_id, subscription_id)).fetchone()
    if row is None or row["ends_at"] <= max(now_ms(), row["started_at"]):
        return None
    return row


def _notice_access(ctx, user, kind: str, by: str | None) -> subs.Deep | None:
    con = ctx.accounts.con
    if not _current_recipient(con, user):
        return None
    if kind == "seat":
        seat = subs.effective_seat(con, user.id)
        if seat is None:
            return None
        owner = ctx.accounts.by_id(seat.owner_id)
        return seat if owner and (not by or owner.username == by) else None
    deep = subs.effective(con, user.id)
    return deep if deep and deep.via == "own" else None


async def sub_notice(ctx, user_id: str, kind: str, by: str | None = None, *,
                     subscription_id: int | None = None) -> None:
    """`app.state.on_sub_granted`: Deep выдали не через Platega — тому, кому выдали, пишем в Telegram.

    kind: admin — вручную из админки, balance — оплачено с баланса, seat — друг поделился местом (by — его ник).
    Нет аккаунта или привязанного Telegram — молча выходим. Отзыв подписки и снятие места не уведомляем.
    """
    con = ctx.accounts.con
    user = ctx.accounts.by_id(user_id)
    if user is None or not user.tg_id:
        return
    deep = _notice_access(ctx, user, kind, by)
    if deep is None:
        return
    period = _balance_period(con, user.id, subscription_id) if kind == "balance" else None
    if kind == "balance" and period is None:
        return

    def still_current():
        return (_notice_access(ctx, user, kind, by) == deep
                and (period is None or _balance_period(con, user.id, period["id"]) == period))

    lines = []
    if kind == "seat":
        title = f"@{h(by)} поделился местом в Sonar Deep" if by else "Тебе дали место в Sonar Deep"
    else:
        title = "Sonar Deep оплачена с баланса" if kind == "balance" else "Sonar Deep подключена"
        plan = period["plan"] if period else deep.plan
        lines.append(f"Тариф: {subs.PLANS[plan][0]}")
        if period:
            months = max(1, round((period["ends_at"] - period["started_at"]) / (subs.MONTH_DAYS * DAY_MS)))
            lines.append(f"Срок: {months} мес.")
    lines.extend(_schedule_lines(con, user.id, deep, now_ms()))
    text = f"{e('success')} <b>{title}</b>\n" + (quote("\n".join(lines)) if lines else "")
    kb = []
    try:
        link = await invite(ctx, user, still_current=still_current)
        if not still_current():
            return
        if link:
            text += quote("Закрытый чат подписчиков. Ссылка действует 24 часа.", "Доступ в Sonar Deep Lounge")
            kb.append([Btn("Sonar Deep Lounge", "users", url=link)])
        await ctx.shower.send(user.tg_id, Screen(html=text, kb=kb))
    except Exception:  # noqa: BLE001
        log.exception("о выдаче Deep (%s) для #%s", kind, user.number)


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


def _days_word(n: int) -> str:
    if n % 10 == 1 and n % 100 != 11:
        return "день"
    return "дня" if n % 10 in (2, 3, 4) and n % 100 not in (12, 13, 14) else "дней"


def renew_btn(settings) -> Btn:
    """«Продлить» в напоминании: ведёт в кабинет на сайте, оплаты и цен в боте нет (правила Telegram)."""
    return Btn("Продлить", "web", url=f"{settings.site_url}/account#subscription")


def reminder_screen(kind: str, user, settings, plan: str, ends_at: int, now: int) -> Screen:
    """Карточка напоминания (BOT.md §2.13): заголовок, выделенная строка с тарифом и сроком, фраза, кнопка «Продлить».

    kind: week (до 7 дней), day (меньше суток), ended (закончилась). Без цен и слов про оплату: бот Deep не продаёт.
    """
    name = f"Sonar Deep · {subs.PLANS[plan][0]}"
    until = date_ru(ends_at)
    if kind == "ended":
        lost = ["эффекты звука: объёмный звук и реверб", "сведение треков", "безлимит плейлистов"]
        if settings.deep_chat_id:
            lost.append("чат подписчиков Sonar Deep Lounge")
        html = (f"{e('warning')} <b>Подписка истекла</b>\n"
                + quote(f"{name} — закончилась {until}")
                + quote("\n".join(f"· {x}" for x in lost), "Что перестало работать")
                + "Продлить можно в кабинете на сайте.")
    else:
        if kind == "day":
            left = "меньше суток"
        else:
            n = max(1, -(-(ends_at - now) // DAY_MS))
            left = f"осталось {n} {_days_word(n)}"
        html = (f"{e('time')} <b>Подписка скоро закончится</b>\n"
                + quote(f"{name} — {left}, до {until}")
                + "Продли в кабинете, чтобы ничего не отключилось.")
    return Screen(html=html, kb=[[renew_btn(settings)]])


def _has_seat(con, user_id: str, now: int) -> bool:
    row = con.execute("SELECT owner_id FROM sub_seats WHERE member_id = ?", (user_id,)).fetchone()
    return row is not None and user_id in subs.valid_seats(con, row[0], now)


def _just_started(con, user_id: str, now: int) -> bool:
    """Идущий период начался меньше суток назад и перед ним подписки не было (продление — не новая выдача)."""
    cur = con.execute("SELECT id, started_at FROM subscriptions WHERE user_id = ? AND started_at <= ? AND ends_at > ?"
                      " ORDER BY started_at DESC LIMIT 1", (user_id, now, now)).fetchone()
    if cur is None or now - cur["started_at"] >= DAY_MS:
        return False
    before = con.execute("SELECT 1 FROM subscriptions WHERE user_id = ? AND id != ? AND ends_at >= ? AND started_at < ?",
                         (user_id, cur["id"], cur["started_at"], cur["started_at"])).fetchone()
    return before is None


def due_reminders(con, now: int) -> list[tuple[str, str, int, str]]:
    """Кому что напомнить: (user_id, вид, конец подписки, тариф). Только своя подписка, место в чужой не считаем.

    Конец берём по последней строке подписки, так что оплаченное продление само сдвигает конец и старое напоминание
    не уходит. Тем, у кого только место в чужой подписке, не шлём ничего: у них нет своей строки в `subscriptions`.
    «Неделя» и «сутки» не уходят, если у человека есть ещё и место в чужой подписке (кончится своя — Deep останется),
    и если подписка началась меньше суток назад (ручная выдача на пару дней: напоминать о конце в день выдачи глупо).
    """
    out = []
    rows = con.execute("SELECT user_id, MAX(ends_at) AS e FROM subscriptions GROUP BY user_id"
                       " HAVING e > ? AND e <= ?", (now, now + WEEK_DAYS * DAY_MS)).fetchall()
    for r in rows:
        own = subs.active(con, r["user_id"], now)
        if own is None:
            continue
        if _has_seat(con, r["user_id"], now) or _just_started(con, r["user_id"], now):
            continue
        kind = "day" if own.ends_at - now <= DAY_MS else "week"
        out.append((r["user_id"], kind, own.ends_at, own.plan))
    rows = con.execute("SELECT user_id, MAX(ends_at) AS e FROM subscriptions GROUP BY user_id"
                       " HAVING e <= ? AND e > ?", (now, now - ENDED_WINDOW_MS)).fetchall()
    for r in rows:
        last = con.execute("SELECT plan FROM subscriptions WHERE user_id = ? AND ends_at = ? ORDER BY started_at DESC LIMIT 1",
                           (r["user_id"], r["e"])).fetchone()
        out.append((r["user_id"], "ended", r["e"], last["plan"]))
    return out


async def send_reminders(ctx, now: int | None = None) -> int:
    """Раз в проход: напоминания об окончании своей Deep, по одному на (человек, конец, вид). Вернёт, сколько ушло."""
    now = now or now_ms()
    con = ctx.accounts.con
    sent = 0
    for user_id, kind, ends_at, plan in due_reminders(con, now):
        user = ctx.accounts.by_id(user_id)
        if user is None or not user.tg_id or con.execute("SELECT banned FROM users WHERE id = ?", (user_id,)).fetchone()[0]:
            continue
        if kind == "ended" and subs.effective(con, user_id, now) is not None:
            continue    # своя кончилась, но остался доступ по месту в чужой подписке
        # запись до отправки: два процесса не пошлют одно и то же дважды
        if con.execute("INSERT OR IGNORE INTO deep_reminders (user_id, ends_at, kind, sent_at) VALUES (?,?,?,?)",
                       (user_id, ends_at, kind, now)).rowcount == 0:
            continue
        try:
            await ctx.shower.send(user.tg_id, reminder_screen(kind, user, ctx.settings, plan, ends_at, now))
            sent += 1
        except TelegramForbiddenError:
            log.warning("напоминание о Deep (%s) для #%s: бот заблокирован, больше не пробуем", kind, user.number)
        except Exception:  # noqa: BLE001
            # сбой сети — не съедаем напоминание: убираем запись, следующий проход повторит
            con.execute("DELETE FROM deep_reminders WHERE user_id=? AND ends_at=? AND kind=?", (user_id, ends_at, kind))
            log.warning("напоминание о Deep (%s) для #%s не дошло, повторим", kind, user.number)
    return sent


async def deep_chat_loop(ctx) -> None:
    while True:
        try:
            n = await kick_expired(ctx)
            if n:
                log.info("из группы Deep выгнано: %s", n)
        except Exception:  # noqa: BLE001
            log.exception("чистка группы Deep")
        try:
            n = await send_reminders(ctx)
            if n:
                log.info("напоминаний о конце Deep: %s", n)
        except Exception:  # noqa: BLE001
            log.exception("напоминания о Deep")
        await asyncio.sleep(KICK_EVERY_S)
