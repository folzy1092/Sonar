"""Owner DM and opt-in giveaway screens; no broadcast on create, draw or preview."""
from __future__ import annotations

import hashlib
import re
from datetime import datetime, timedelta, timezone
from html import escape
from urllib.parse import quote

from aiogram.exceptions import TelegramAPIError, TelegramBadRequest, TelegramForbiddenError, TelegramRetryAfter

from .. import giveaways as g
from ..accounts import LOGIN_RE
from ..db import now_ms
from ..public_profile import SITE
from .ui import Btn, Screen

MSK = timezone(timedelta(hours=3))
NUMBER = r"[1-9][0-9]{0,15}"
PAGE = 15
HELP = ("Создай черновик сообщением:\n<code>/giveaway 5 30 48 Sonar Deep</code>\n"
        "5 победителей, подписка на 30 дней, прием заявок 48 часов. После предпросмотра открой прием и поделись ссылкой.")
PUBLICATION_UNKNOWN = "Отправка уже начата. Проверь канал: повторная отправка заблокирована, чтобы не создать дубль."


def dm(msg, uid):
    chat = getattr(msg, "chat", None)
    return getattr(chat, "type", None) == "private" and chat.id == uid


def button(text, action, gid, suffix=None):
    return Btn(text, cb=f"gv:{action}:{gid}" + (f":{suffix}" if suffix is not None else ""))


def details(r):
    deadline = datetime.fromtimestamp(r["ends_at"] / 1000, tz=MSK).strftime("%d.%m.%Y %H:%M МСК")
    return (f"<b>{escape(r['prize'])}</b> · {r['days']} дн.\n"
            f"Призовых мест: {r['places']}\nПрием заявок до {deadline}.")


def page_rows(con, sql, args, page):
    rows = con.execute(sql + " LIMIT ? OFFSET ?", (*args, PAGE + 1, page * PAGE)).fetchall()
    return rows[:PAGE], len(rows) > PAGE


def pages(action, gid, page, more):
    nav = []
    if page:
        nav.append(button("Назад", action, gid, page - 1))
    if more:
        nav.append(button("Далее", action, gid, page + 1))
    return [nav] if nav else []


def overview(con, page=0):
    rows, more = page_rows(con, "SELECT id,prize,state FROM giveaways ORDER BY id DESC", (), page)
    kb = [[button(f"#{r['id']} · {r['prize']}", "view", r["id"])] for r in rows]
    return Screen(html="<b>Розыгрыши</b>\n" + HELP,
                  kb=kb + pages("list", 0, page, more) + [[Btn("В админку", "back", "adm:menu")]])


def owner_card(ctx, r):
    gid, state = r["id"], r["state"]
    n = ctx.accounts.con.execute("SELECT COUNT(*) FROM giveaway_entries WHERE draw_id=?", (gid,)).fetchone()[0]
    text = f"<b>Розыгрыш #{gid}</b>\n" + details(r) + f"\nЗаявок: {n}."
    kb = []
    if state == "draft":
        text += "\nЧерновик. Участники его не видят."
        kb = [[button("Открыть прием", "open", gid)]]
    elif state in ("open", "closed"):
        if state == "open" and now_ms() < r["ends_at"]:
            url = f"https://t.me/{ctx.bot_username}?start=give_{gid}"
            text += "\nОтправь ссылку участникам. Переход по ней сам по себе не регистрирует.\n" + escape(url)
            kb = [[Btn("Скопировать ссылку", copy=url)]]
        else:
            kb = [[button("Подвести итоги", "askdraw", gid)]]
    else:
        text += f"\nИтоги зафиксированы · подходящих участников: {r['eligible']}."
        kb = [[button("Мой список победителей", "private", gid)], [button("Публичный результат", "result", gid)]]
    return Screen(html=text, kb=kb + [[button("Участники", "entries", gid, 0)], [button("Все розыгрыши", "list", 0)]])


def participants(con, gid, page):
    rows, more = page_rows(con, "SELECT u.username FROM giveaway_entries e LEFT JOIN users u "
                           "ON u.id=e.user_id AND u.tg_id=e.tg_id AND u.banned=0 "
                           "WHERE e.draw_id=? ORDER BY e.rowid", (gid,), page)
    names = "\n".join(f"<code>{escape(r[0])}</code>" if r[0] else "Привязка недоступна" for r in rows)
    return Screen(html="<b>Подали заявку</b>\n" + (names or "Пока никого.") + "\nУсловия проверяются повторно перед итогами.",
                  kb=pages("entries", gid, page, more) + [[button("К розыгрышу", "view", gid)]])


def result(con, r, public):
    if r["state"] != "drawn":
        raise g.DrawError("Итоги еще не подведены.")
    lines = []
    for _, nick in g.winners(con, r["id"]):
        if not nick:
            lines.append("Профиль недоступен")
        elif public and LOGIN_RE.fullmatch(nick.lower()):
            lines.append(f'<a href="{SITE}/@{quote(nick, safe="")}">{escape(nick)}</a>')
        elif public:
            lines.append("Профиль недоступен")
        else:
            lines.append(f"<code>{escape(nick)}</code>")
    if not public:
        return "\n".join(lines) or "Нет победителей."
    return (f"<b>Итоги розыгрыша #{r['id']}</b>\n{escape(r['prize'])} · {r['days']} дн.\n\n"
            + ("\n".join(lines) or "Никто не выполнил условия."))


async def participant_screen(ctx, gid, uid):
    con = ctx.accounts.con
    r = g.one(con, gid)
    if r["state"] == "draft":
        raise g.DrawError("Розыгрыш еще не открыт.")
    text = details(r)
    if r["state"] != "open" or r["ends_at"] <= now_ms():
        return Screen(html=text + "\nПрием участников закрыт.")
    registered = con.execute("SELECT 1 FROM giveaway_entries e JOIN users u ON e.user_id=u.id AND u.tg_id=e.tg_id "
                             "WHERE e.draw_id=? AND e.tg_id=? AND u.banned=0", (gid, uid)).fetchone()
    text += ("\nУчастие бесплатное. Привяжи Telegram в Sonar и подпишись на канал. "
             "Проверим оба условия еще раз перед итогами. Нажимая «Участвовать», ты соглашаешься, "
             "что в случае выигрыша мы опубликуем твой ник и ссылку на профиль Sonar, но не твой Telegram.")
    kb = []
    if not registered:
        # Handles can move to another channel. Never send an entrant to the old handle on lookup failure.
        try:
            channel = await ctx.bot.get_chat(r["channel_id"])
            handle = channel.username if channel.id == r["channel_id"] and channel.type == "channel" else None
        except (TelegramAPIError, TimeoutError, OSError):
            handle = None
        if handle and re.fullmatch(r"[a-zA-Z0-9_]{3,32}", handle):
            kb.append([Btn("Канал Sonar", url="https://t.me/" + handle)])
        else:
            text += "\nПубличная ссылка на канал сейчас недоступна. Если ты уже подписан, можно участвовать."
        kb.append([button("Участвовать", "join", gid)])
    else:
        text += "\n\nТы уже участвуешь."
    return Screen(html=text, kb=kb)


async def start(ctx, msg, arg):
    uid = msg.from_user.id
    if not dm(msg, uid):
        return
    try:
        if not re.fullmatch("give_" + NUMBER, arg):
            raise g.DrawError("Некорректная ссылка розыгрыша.")
        screen = await participant_screen(ctx, int(arg[5:]), uid)
    except g.DrawError as exc:
        screen = Screen(html=str(exc))
    return await ctx.shower.send(uid, screen)


async def command(ctx, msg, arg):
    uid = msg.from_user.id
    if not ctx.is_owner(uid) or not dm(msg, uid):
        return
    con = ctx.accounts.con
    if not arg:
        return await ctx.shower.send(uid, overview(con))
    try:
        parts = arg.strip().split(maxsplit=3)
        if len(parts) not in (3, 4) or not all(re.fullmatch(r"[1-9][0-9]{0,3}", p) for p in parts[:3]):
            raise g.DrawError(HELP)
        gid = g.create(con, parts[3] if len(parts) == 4 else "Sonar Deep", *(int(p) for p in parts[:3]))
        screen = owner_card(ctx, g.one(con, gid))
    except g.DrawError as exc:
        screen = Screen(html=str(exc))
    return await ctx.shower.send(uid, screen)


async def check_admin(ctx, channel_id):
    role = await ctx.bot.get_chat_member(chat_id=channel_id, user_id=ctx.bot.id)
    if role.status not in ("administrator", "creator"):
        raise g.DrawError("Боту нужны права администратора канала для достоверной проверки подписки.")


async def membership(ctx, channel_id, uid):
    role = await ctx.bot.get_chat_member(chat_id=channel_id, user_id=uid)
    if role.status in ("creator", "administrator", "member"):
        return True
    if role.status in ("kicked", "left"):
        return False
    if role.status == "restricted":
        return role.is_member
    raise g.DrawError("Telegram не подтвердил статус подписки. Попробуй позже.")


def preview_key(text):
    # Confirmation refers to the displayed public names and links, not just to this campaign.
    return hashlib.sha256(text.encode()).hexdigest()[:16]


async def action(ctx, act, gid, uid, *, page=0, confirm=None):
    con = ctx.accounts.con
    if act == "list":
        return overview(con, page)
    r = g.one(con, gid)
    if act == "join":
        g.accepting(r)
        user = ctx.accounts.by_tg(uid)
        if not user or not g.linked(con, user.id, uid):
            raise g.DrawError("Сначала привяжи Telegram в своем профиле Sonar и вернись по ссылке розыгрыша.")
        await check_admin(ctx, r["channel_id"])
        if not await membership(ctx, r["channel_id"], uid):
            raise g.DrawError("Сначала подпишись на канал Sonar, затем снова нажми «Участвовать».")
        g.enter(con, gid, user.id, uid)
        return await participant_screen(ctx, gid, uid)
    if act == "view":
        return owner_card(ctx, r)
    if act == "entries":
        return participants(con, gid, page)
    if act == "open":
        chat = await ctx.bot.get_chat(ctx.settings.channel)
        if chat.type != "channel":
            raise g.DrawError("В настройке канала не найден Telegram-канал.")
        await check_admin(ctx, chat.id)
        g.open_draw(con, gid, chat.id, chat.username)
    elif act == "askdraw":
        if r["state"] not in ("closed", "open") or now_ms() < r["ends_at"]:
            raise g.DrawError("Срок приема еще не истек или итоги уже зафиксированы.")
        return Screen(html="Проверить привязки и подписку на канал, затем один раз выбрать победителей? "
                           "Это не выдает подписки и не публикует пост.",
                      kb=[[button("Да, выбрать победителей", "draw", gid)], [button("Назад", "view", gid)]])
    elif act == "draw":
        g.close(con, gid)
        if g.one(con, gid)["state"] != "drawn":
            await check_admin(ctx, r["channel_id"])
            verified = set()
            candidates = g.entrants(con, gid)
            for user, tg in candidates:
                if await membership(ctx, r["channel_id"], tg):
                    verified.add((user, tg))
            if g.finalize(con, gid, verified, set(candidates)):
                await ctx.shower.send(uid, Screen(html=result(con, g.one(con, gid), False)))
    elif act == "private":
        return Screen(html=result(con, r, False), kb=[[button("Назад", "view", gid)]])
    elif act == "result":
        text = result(con, r, True)
        kb = []
        if r["publication"] == "none":
            kb = [[button("Опубликовать этот результат в канале", "publish", gid, preview_key(text))]]
            text = "<b>Предпросмотр для канала</b>\n\n" + text
        elif r["publication"] == "sent":
            text += "\n\nУже опубликовано."
        else:
            text += "\n\n" + PUBLICATION_UNKNOWN
        return Screen(html=text, kb=kb + [[button("Назад", "view", gid)]])
    elif act == "publish":
        text = result(con, r, True)
        if confirm != preview_key(text):
            raise g.DrawError("Предпросмотр устарел. Открой публичный результат еще раз.")
        if not g.claim_publication(con, gid):
            raise g.DrawError("Уже опубликовано." if r["publication"] == "sent" else PUBLICATION_UNKNOWN)
        try:
            sent = await ctx.shower.send(r["channel_id"], Screen(html=text))
        except (TelegramBadRequest, TelegramForbiddenError, TelegramRetryAfter) as exc:
            # Telegram explicitly rejected this individual request. Transport errors are ambiguous; never auto-retry.
            con.execute("UPDATE giveaways SET publication='none' WHERE id=? AND publication='sending'", (gid,))
            if isinstance(exc, TelegramRetryAfter):
                raise g.DrawError(f"Telegram временно ограничил отправку. Повтори публикацию через {exc.retry_after} сек.") from exc
            raise g.DrawError("Telegram отклонил публикацию. Проверь права бота в канале.")
        except (TelegramAPIError, TimeoutError, OSError):
            raise g.DrawError(PUBLICATION_UNKNOWN)
        con.execute("UPDATE giveaways SET publication='sent',post_id=? WHERE id=?", (sent.message_id, gid))
    else:
        raise g.DrawError("Неизвестная кнопка.")
    return owner_card(ctx, g.one(con, gid))


async def callback(ctx, q):
    uid, msg = q.from_user.id, q.message
    m = re.fullmatch(r"gv:([a-z]+):([0-9]{1,16})(?::([a-f0-9]{1,16}))?", q.data or "")
    if not m or not dm(msg, uid) or (m[1] != "join" and not ctx.is_owner(uid)):
        return await q.answer("Эта кнопка недоступна.", show_alert=True)
    suffix = m[3] or ""
    valid = (bool(re.fullmatch(r"[a-f0-9]{16}", suffix)) if m[1] == "publish" else
             bool(re.fullmatch(r"[0-9]{1,6}", suffix or "0")) if m[1] in ("list", "entries") else not suffix)
    if not valid:
        return await q.answer("Открой актуальную карточку розыгрыша.", show_alert=True)
    await q.answer()
    try:
        screen = await action(ctx, m[1], int(m[2]), uid, page=int(suffix or 0) if m[1] in ("list", "entries") else 0,
                              confirm=suffix if m[1] == "publish" else None)
    except (g.DrawError, TelegramAPIError) as exc:
        # Keep the original actionable buttons in place when a transient check/eligibility fails.
        note = str(exc) if isinstance(exc, g.DrawError) else "Telegram не ответил. Неполная проверка не выбирает победителей. Попробуй позже."
        return await ctx.shower.send(uid, Screen(html=note))
    return await ctx.shower.edit(msg, screen)
