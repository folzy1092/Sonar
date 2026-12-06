"""Модерация в группах Telegram: /ban /unban /mute /unmute /kick (BOT.md §2.12м, решение владельца 2026-12-06).

Работает в любой группе, где бот админ (Sonar Chat, Sonar Deep Lounge). Команды берут владелец и помощник с правом
`moderation` (staff.py) или админ самого чата; остальным бот молчит. Это не блокировка аккаунта Sonar: команды в личке
(`bot/moderation.py`) — про аккаунт, эти — про человека в одном чате.

    /ban  [кто] [срок] [причина]   бан в чате; срок не указан — навсегда
    /mute [кто] [срок] [причина]   запрет писать
    /kick [кто] [причина]          убрать из чата, вернуться по ссылке можно
    /unban [кто]   /unmute [кто]

«Кто» — ответ на сообщение, иначе `@ник` или Telegram ID. Bot API не ищет по нику, поэтому ник → ID берём из `tg_seen`
(заполняется из сообщений в группах) и из привязанных аккаунтов Sonar.
Роутер подключается раньше `moderation_router`: иначе /ban в группе ушёл бы в блокировку аккаунта.
"""
from __future__ import annotations

import logging
import re
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

from aiogram import F, Router
from aiogram.exceptions import TelegramAPIError, TelegramForbiddenError
from aiogram.filters import Command, CommandObject
from aiogram.types import ChatPermissions, Message

from .. import bans, staff
from ..db import now_ms
from .emoji import e, h
from .ui import Screen

log = logging.getLogger("sonar.chatmod")
router = Router()

GROUPS = {"group", "supergroup"}
ACTIONS = ("ban", "unban", "mute", "unmute", "kick")
CHAT_ADMINS = {"creator", "administrator"}
ADMIN_TTL_S = 60                        # «автор команды — админ чата» помним минуту; «не админ» не помним совсем
SEEN_TTL_S = 3600                       # ник того же человека в базу не пишем чаще раза в час
TG_MIN_MS, TG_MAX_MS = 30_000, 366 * bans.DAY   # Telegram: короче 30 с или длиннее 366 дней = навсегда
TELEGRAM_ID = 777000                    # служебный аккаунт «Telegram»: от его имени идут посты канала в обсуждении
MSK = timezone(timedelta(hours=3))
USERNAME_RE = re.compile(r"^@?([A-Za-z0-9_]{3,32})$")

_status_cache: dict[tuple[int, int], tuple[str, float]] = {}
_seen_cache: dict[int, tuple[str, float]] = {}


@dataclass(frozen=True)
class Target:
    id: int
    label: str                  # уже HTML-безопасный: «@ник (ID 123)», «@ник», имя или «ID 123»
    is_bot: bool = False
    nick: str | None = None     # ник, по которому нашли цель (из tg_seen / аккаунтов) — его надо сверить со свежим


# ---- ник → ID ----

def remember(con, user) -> None:
    """Запомнить «ник → ID» из сообщения в группе. Раз в час на человека, чтобы не писать в базу на каждую реплику."""
    if user is None or getattr(user, "is_bot", False) or not getattr(user, "username", None):
        return
    name, now = user.username, time.monotonic()
    hit = _seen_cache.get(user.id)
    if hit and hit[0] == name.lower() and now - hit[1] < SEEN_TTL_S:
        return
    con.execute("INSERT INTO tg_seen (username, tg_id, seen_at) VALUES (?,?,?)"
                " ON CONFLICT(username) DO UPDATE SET tg_id = excluded.tg_id, seen_at = excluded.seen_at",
                (name, user.id, now_ms()))
    con.execute("DELETE FROM tg_seen WHERE tg_id = ? AND username != ?", (user.id, name))   # человек сменил ник
    if len(_seen_cache) > 5000:
        _seen_cache.clear()
    _seen_cache[user.id] = (name.lower(), now)


async def seen_gate(handler, event, data):
    """Outer-middleware: подсмотреть ник автора (и того, на кого ответили) и пустить событие дальше как было."""
    chat = getattr(event, "chat", None)
    if chat is not None and chat.type in GROUPS:
        try:
            con = data["ctx"].accounts.con
            remember(con, event.from_user)
            reply = getattr(event, "reply_to_message", None)
            if reply is not None:
                remember(con, reply.from_user)
        except Exception:  # noqa: BLE001 — ник не записался, команды и остальные хендлеры от этого не страдают
            log.warning("tg_seen: не записал ник", exc_info=True)
    return await handler(event, data)


router.message.outer_middleware(seen_gate)


def resolve_username(con, name: str) -> int | None:
    """@ник → Telegram ID: сначала то, что видели в группах, потом привязанные аккаунты Sonar."""
    r = con.execute("SELECT tg_id FROM tg_seen WHERE username = ?", (name,)).fetchone()
    if r:
        return r["tg_id"]
    r = con.execute("SELECT tg_id FROM users WHERE tg_id IS NOT NULL AND tg_username = ? COLLATE NOCASE", (name,)).fetchone()
    return r["tg_id"] if r else None


def _person(user) -> Target:
    label = f"@{h(user.username)}" if getattr(user, "username", None) else h(getattr(user, "full_name", None) or f"ID {user.id}")
    return Target(user.id, label, bool(getattr(user, "is_bot", False)) or user.id == TELEGRAM_ID)


def find_target(ctx, msg: Message, args: str | None) -> tuple[Target | None, str, str | None]:
    """→ (цель, остаток строки после неё, текст отказа). Ответ на сообщение главнее ника в тексте."""
    reply = getattr(msg, "reply_to_message", None)
    # В теме форума любое сообщение «отвечает» на служебное сообщение создания темы — это не адресат.
    if reply is not None and getattr(reply, "forum_topic_created", None) is None:
        if getattr(reply, "sender_chat", None) is not None or reply.from_user is None:
            return None, "", f"{e('cancel')} Это сообщение не от человека."
        return _person(reply.from_user), (args or "").strip(), None
    parts = (args or "").split(maxsplit=1)
    if not parts:
        return None, "", f"{e('info')} Ответь на сообщение или укажи @ник или ID."
    token, rest = parts[0], (parts[1] if len(parts) > 1 else "")
    if token.isdigit() and int(token) > 0:
        return Target(int(token), f"ID {int(token)}"), rest, None
    m = USERNAME_RE.match(token)
    if m:
        tg_id = resolve_username(ctx.accounts.con, m.group(1))
        if tg_id is not None:
            return Target(tg_id, f"@{h(m.group(1))} (ID {tg_id})", nick=m.group(1)), rest, None
        return None, "", f"{e('cancel')} Не знаю @{h(m.group(1))}: пусть напишет в чат или укажи ID."
    return None, "", f"{e('info')} Ответь на сообщение или укажи @ник или ID."


# ---- кто может ----

async def fetch_member(ctx, chat_id: int, user_id: int):
    """Свежий `ChatMember` или None, если Telegram отказал."""
    try:
        return await ctx.bot.get_chat_member(chat_id=chat_id, user_id=user_id)
    except TelegramAPIError as err:
        log.info("chatmod: get_chat_member %s в %s: %s", user_id, chat_id, err)
        return None


def status_of(member) -> str | None:
    return None if member is None else str(getattr(member.status, "value", member.status))


def moderator_status(member) -> str | None:
    """Статус для права модерировать: админ без права банить (`can_restrict_members`) — как обычный участник."""
    status = status_of(member)
    if status == "administrator" and not getattr(member, "can_restrict_members", False):
        return "member"
    return status


async def member_status(ctx, chat_id: int, user_id: int) -> str | None:
    """Статус в чате (`creator`, `administrator`, `member`…) для права модерировать; сбой запроса — None.
    Админ без права банить участников считается `member`. В кэше (`ADMIN_TTL_S`) — только «админ»: новый админ
    может сразу, снятый — максимум через минуту."""
    key, now = (chat_id, user_id), time.monotonic()
    hit = _status_cache.get(key)
    if hit and now - hit[1] < ADMIN_TTL_S:
        return hit[0]
    status = moderator_status(await fetch_member(ctx, chat_id, user_id))
    if status in CHAT_ADMINS:
        if len(_status_cache) > 2000:
            _status_cache.clear()
        _status_cache[key] = (status, now)
    else:
        _status_cache.pop(key, None)
    return status


async def may_moderate(ctx, msg: Message) -> bool:
    """Владелец / помощник с правом `moderation` или админ этого чата. От имени чата (анонимные админы) — нет."""
    user = msg.from_user
    if user is None or user.is_bot or getattr(msg, "sender_chat", None) is not None:
        return False
    if staff.allowed(ctx, user.id, "moderation"):
        return True
    return await member_status(ctx, msg.chat.id, user.id) in CHAT_ADMINS


# Кто должен быть в чате до команды, чтобы ему ушла личка: иначе чужой чат стал бы способом слать фишинг от имени бота.
DM_ONLY_IF_WAS = {"ban": {"member", "restricted"}, "mute": {"member", "restricted"}, "kick": {"member", "restricted"},
                  "unban": {"kicked"}, "unmute": {"restricted"}}


async def refusal(ctx, msg: Message, target: Target) -> tuple[str | None, str | None]:
    """→ (текст отказа или None, статус цели в чате до команды — для решения, слать ли личку)."""
    if target.id == msg.from_user.id:
        return "Себя не трогаю.", None
    if target.is_bot or target.id == ctx.bot.id:
        return "Ботов не трогаю.", None
    if ctx.is_owner(target.id):
        return "Владельца не трогаю.", None
    member = await fetch_member(ctx, msg.chat.id, target.id)
    status = status_of(member)
    if status in CHAT_ADMINS:
        return "Админов чата не трогаю.", status
    if target.nick is not None and member is not None:
        fresh = getattr(getattr(member, "user", None), "username", None)
        if (fresh or "").lower() != target.nick.lower():
            return "Ник сменился, укажи ID.", status
    return None, status


# ---- срок ----

def parse_tail(text: str) -> tuple[int | None, str]:
    """«7д спам» → (длительность мс, причина). Срок не указан — навсегда (None)."""
    _, duration, reason = bans.split_args("x " + text)
    return duration, reason


def until_for(duration_ms: int | None, now: int) -> tuple[int, int | None]:
    """→ (`until_date` для Bot API: секунды или 0, конец в мс или None — навсегда). Короче 30 с и длиннее 366 дней
    Telegram сам считает «навсегда» — так и пишем, а не обещаем дату, которой не будет."""
    if duration_ms is None or duration_ms < TG_MIN_MS or duration_ms > TG_MAX_MS:
        return 0, None
    until = now + duration_ms
    return until // 1000, until


def when_msk(until: int, now: int) -> str:
    d = datetime.fromtimestamp(until / 1000, MSK)
    year = datetime.fromtimestamp(now / 1000, MSK).year
    return d.strftime("%d.%m %H:%M" if d.year == year else "%d.%m.%Y %H:%M") + " МСК"


# ---- действия ----

def muted() -> ChatPermissions:
    return ChatPermissions(**{field: False for field in ChatPermissions.model_fields})


def open_permissions() -> ChatPermissions:
    """Обычные права участника — если у чата не удалось узнать свои."""
    return ChatPermissions(can_send_messages=True, can_send_audios=True, can_send_documents=True, can_send_photos=True,
                           can_send_videos=True, can_send_video_notes=True, can_send_voice_notes=True,
                           can_send_polls=True, can_send_other_messages=True, can_add_web_page_previews=True)


class KickHalfDone(Exception):
    """/kick: забанили, а разбанить не вышло — человек остался в бане."""


async def apply(ctx, chat_id: int, user_id: int, action: str, until_date: int) -> None:
    bot = ctx.bot
    if action == "ban":
        await bot.ban_chat_member(chat_id=chat_id, user_id=user_id, until_date=until_date)
    elif action == "unban":
        await bot.unban_chat_member(chat_id=chat_id, user_id=user_id, only_if_banned=True)
    elif action == "kick":
        await bot.ban_chat_member(chat_id=chat_id, user_id=user_id)
        try:
            await bot.unban_chat_member(chat_id=chat_id, user_id=user_id, only_if_banned=True)
        except TelegramAPIError as err:
            raise KickHalfDone from err
    elif action == "mute":
        await bot.restrict_chat_member(chat_id=chat_id, user_id=user_id, permissions=muted(), until_date=until_date)
    elif action == "unmute":
        perms = getattr((await bot.get_chat(chat_id)), "permissions", None) or open_permissions()
        await bot.restrict_chat_member(chat_id=chat_id, user_id=user_id, permissions=perms)


def explain(err: Exception, action: str) -> str:
    text = str(getattr(err, "message", err)).lower()
    verb = "ограничивать" if action in ("mute", "unmute") else "банить"
    if "administrator of the chat" in text or "chat owner" in text:
        return "Админов чата не трогаю."
    if isinstance(err, TelegramForbiddenError) or any(w in text for w in ("not enough rights", "admin_required", "administrator rights", "no rights")):
        return f"Не вышло: у бота нет прав {verb}."
    if any(w in text for w in ("user not found", "participant_id_invalid", "user_id_invalid")):
        return "Не вышло: Telegram не знает такого пользователя."
    return "Не вышло: Telegram отказал."


# ---- тексты ----

def _sentence(text: str) -> str:
    return text if text.endswith((".", "!", "?", "…")) else text + "."


def chat_line(action: str, target: Target, until: int | None, reason: str, now: int) -> str:
    span = f"до {when_msk(until, now)}" if until is not None else "навсегда"
    body = {"ban": f"бан {span}", "mute": f"мут {span}", "kick": "кикнут", "unban": "разбанен", "unmute": "мут снят"}[action]
    icon = e("ok") if action in ("unban", "unmute") else e("cancel")
    line = f"{icon} {target.label} — {body}"
    return line + (f". Причина: {_sentence(h(reason))}" if reason else ".")


def dm_line(action: str, title: str, until: int | None, reason: str, now: int) -> str:
    chat = f"«{h(title)}»"
    if action == "kick":
        text = f"Тебя удалили из чата {chat}."
    elif action in ("unban", "unmute"):
        return f"Ограничение в чате {chat} снято."
    else:
        span = f"до {when_msk(until, now)}" if until is not None else "навсегда"
        text = f"Доступ к чату {chat} ограничен: {'мут' if action == 'mute' else 'бан'} {span}."
    return text + (f" Причина: {_sentence(h(reason))}" if reason else "")


async def _say(ctx, msg: Message, html: str) -> None:
    await ctx.shower.send(msg.chat.id, Screen(html=html), reply_to=msg.message_id)


# ---- команды ----

@router.message(Command(*ACTIONS), F.chat.type.in_(GROUPS))
async def cmd_moderate(msg: Message, command: CommandObject, ctx):
    if not await may_moderate(ctx, msg):
        return                                   # чужим — тишина, сообщение не трогаем
    action = command.command
    target, rest, error = find_target(ctx, msg, command.args)
    if target is None:
        return await _say(ctx, msg, error)
    no, was = await refusal(ctx, msg, target)
    if no:
        return await _say(ctx, msg, f"{e('cancel')} {no}")
    if action in ("ban", "mute"):
        duration, reason = parse_tail(rest)
    else:                                        # срок берут только ban и mute; у kick остаток — причина
        duration, reason = None, (rest.strip()[:bans.REASON_MAX] if action == "kick" else "")
    now = now_ms()
    until_date, until = until_for(duration, now) if action in ("ban", "mute") else (0, None)
    try:
        await apply(ctx, msg.chat.id, target.id, action, until_date)
    except KickHalfDone:
        log.info("chatmod: kick %s в %s — забанен, разбанить не вышло", target.id, msg.chat.id)
        return await _say(ctx, msg, f"{e('cancel')} {target.label} забанен, а не кикнут: разбанить не вышло.")
    except TelegramAPIError as err:
        log.info("chatmod: %s %s в %s: %s", action, target.id, msg.chat.id, err)
        return await _say(ctx, msg, f"{e('cancel')} {explain(err, action)}")
    log.info("chatmod: %s %s в %s от %s", action, target.id, msg.chat.id, msg.from_user.id)
    await _say(ctx, msg, chat_line(action, target, until, reason, now))
    if was not in DM_ONLY_IF_WAS[action]:        # человека не было в чате — лички нет (не слать «от бота» кому попало)
        return
    try:                                         # не стартовал бота — личку не получит, и это нормально
        await ctx.shower.send(target.id, Screen(html=dm_line(action, msg.chat.title or "чат", until, reason, now)))
    except TelegramAPIError as err:
        log.debug("chatmod: личка %s не дошла: %s", target.id, err)
