"""Лог-группа владельца (SONAR_LOG_CHAT_ID, форум): как у LGU-бота и selfbot (их log_topic.py).

* Свои темы бот создаёт сам: «Sonar» — события, «Sonar · Ошибки» — ошибки. ID тем — в kv
  (`topic:<chat>:<имя>`); тему удалили — создаётся заново, отправка повторяется один раз.
* Темы нельзя создать (не форум, нет права can_manage_topics) — пишем в General, новая попытка
  не раньше чем через RETRY_S.
* Иконки: цвет задаётся только при создании, эмодзи — editForumTopic из стандартного набора.
* Лог никогда не ломает бота: любая ошибка здесь проглатывается.
"""
from __future__ import annotations

import asyncio
import logging
import sqlite3
import time
from html import escape
from pathlib import Path

from aiogram import Bot, exceptions as telegram_errors
from aiogram.types import User as TgUser

from .config import BACKUP_DATA_TOPIC_ID, LOG_CHAT_ID
from .backup_telegram import DeliveryError
from .db import kv_get, kv_set
from .premium import premiumize
from .report_fields import error_kind

log = logging.getLogger("sonar.logs")

TOPIC = "Sonar"
ERROR_TOPIC = f"{TOPIC} · Ошибки"
REPORT_TOPIC = f"{TOPIC} · Отчёты"
ADMIN_TOPIC = f"{TOPIC} · Админка"
RETRY_S = 300
GONE = ("thread not found", "topic_deleted", "topic_id_invalid")
ICONS = {TOPIC: ("🎵", "🎧", "🎶"), ERROR_TOPIC: ("❗", "‼", "🔥"), REPORT_TOPIC: ("📝", "📄", "📎"),
         ADMIN_TOPIC: ("🛡", "🚨", "🔐")}


def person(u: TgUser | None, owner_id: int | None = None) -> str:
    """«<code>Имя</code> (@user | ID: 1)» как у selfbot; владелец — Dev, чтобы не пинговать его в группе."""
    if u is None:
        return "неизвестно"
    who = "Dev" if owner_id and u.id == owner_id else f"@{u.username or 'нет'}"
    return f"<code>{escape(u.full_name or '')}</code> ({escape(who)} | ID: <code>{u.id}</code>)"


def card(icon: str, title: str, user: TgUser | None = None, lines: list[str] | None = None,
         owner_id: int | None = None) -> str:
    """Карточка лога в фирменном стиле владельца (selfbot access.py): каждая строка — своя цитата,
    сверху имя бота, обычные эмодзи → премиум из общей таблицы."""
    parts = ["<blockquote><b>Sonar</b></blockquote>", f"<blockquote>{icon} {escape(title)}</blockquote>"]
    if user is not None:
        parts.append(f"<blockquote>👤 {person(user, owner_id)}</blockquote>")
        parts.append("<blockquote>💬 Личные сообщения</blockquote>")
    parts += [f"<blockquote>{x}</blockquote>" for x in (lines or []) if x]
    return premiumize("\n".join(parts))[:4096]


# Exact known Telegram categories. Never stringify the exception, its cause or
# request: an API error can contain a bot token, URL, message or user input.
_TELEGRAM_ERROR_KINDS = (
    "TelegramBadRequest", "TelegramForbiddenError", "TelegramUnauthorizedError",
    "TelegramNetworkError", "TelegramRetryAfter", "TelegramNotFound",
    "TelegramServerError", "TelegramConflictError", "TelegramAPIError",
)
# These are source-controlled module basenames and functions only, scoped to
# callback handling and publication. Unknown frames never appear in the report.
_BOT_ERROR_FRAMES = {
    "bot.h_buttons": {"on_button"},
    "bot.h_releases": {"post_button", "rel_button", "published", "published_url", "preset_url",
                       "rel_admin_screen", "send_post", "post_markup", "save_and_show", "send_alert"},
    "bot.publishing": {"bld_button", "_inbox", "_choose", "_db_screen", "_bulk_candidates", "_bulk_verify",
                       "_confirm_bulk_release", "_bulk_release_confirmed", "_bulk_error",
                       "_bulk_packages_now", "_release_confirmed", "_promote_checked", "_review_beta", "_accept_review", "_grant_testers", "_channels", "_home"},
    "bot.s_releases": {"post_builder", "rel_admin", "rel_ask_url", "download_url", "rel_confirm"},
    "bot.s_builds": {"builds_home", "builds_channels", "builds_inbox", "personal_build", "build_release_confirm"},
    "bot.ui": {"edit", "send", "markup", "build", "edit_markup"},
    "posts": {"set_template", "add", "rows", "of"},
    "releases": {"add", "current_public", "check_installer_url", "check_url", "recipients"},
    "builds": {"current", "listing", "pinned", "selected_id", "inbox_page", "windows_inbox_page", "publish"},
}


def bot_error_detail(error: BaseException) -> str:
    """Safe diagnosis of a callback error, with no exception text or raw path."""
    category = error_kind(error)
    for name in _TELEGRAM_ERROR_KINDS:
        kind = getattr(telegram_errors, name, None)
        if isinstance(kind, type) and isinstance(error, kind):
            category = name
            break
    frames = []
    root = Path(__file__).absolute().parent
    tb = error.__traceback__
    while tb is not None:
        frame = tb.tb_frame
        module = frame.f_globals.get("__name__", "")
        if isinstance(module, str) and module.startswith("sonar."):
            module = module.removeprefix("sonar.")
            name = frame.f_code.co_name
            if name in _BOT_ERROR_FRAMES.get(module, ()) and (
                Path(frame.f_code.co_filename).absolute() == root.joinpath(*module.split(".")).with_suffix(".py")
            ):
                frames.append(f"{module.rsplit('.', 1)[-1]}.{name}:{tb.tb_lineno}")
        tb = tb.tb_next
    return category + (" | " + " → ".join(frames[-4:]) if frames else "")


def _plain(e: str) -> str:
    return e.replace("️", "")


class LogGroup:
    def __init__(self, bot: Bot, con: sqlite3.Connection, chat_id: int | None, owner_id: int | None = None):
        self.bot, self.con, self.chat_id, self.owner_id = bot, con, chat_id, owner_id
        self._blocked: dict[str, float] = {}
        self._icon_ids: dict[str, str] | None = None
        self._lock = asyncio.Lock()

    # ---- темы ----

    async def _icon(self, name: str, thread: int) -> None:
        key = f"topic-icon:{self.chat_id}:{name}"
        if (kv_get(self.con, key) or "").split(":")[0] == str(thread):
            return
        try:
            if self._icon_ids is None:
                stickers = await self.bot.get_forum_topic_icon_stickers()
                self._icon_ids = {_plain(s.emoji or ""): s.custom_emoji_id for s in stickers}
            icon = next((self._icon_ids[_plain(e)] for e in ICONS.get(name, ()) if _plain(e) in self._icon_ids), None)
            if icon:
                await self.bot.edit_forum_topic(chat_id=self.chat_id, message_thread_id=thread, icon_custom_emoji_id=icon)
            kv_set(self.con, key, f"{thread}:{icon}")
        except Exception as e:  # noqa: BLE001
            log.warning("иконка темы %s не поставлена: %s", name, error_kind(e))
            kv_set(self.con, key, f"{thread}:fail")

    async def thread(self, name: str) -> int | None:
        key = f"topic:{self.chat_id}:{name}"
        async with self._lock:
            known = kv_get(self.con, key)
            if known:
                return int(known)
            if time.monotonic() < self._blocked.get(key, 0):
                return None
            try:
                topic = await self.bot.create_forum_topic(chat_id=self.chat_id, name=name)
            except Exception as e:  # noqa: BLE001
                self._blocked[key] = time.monotonic() + RETRY_S
                log.warning("тема %s не создана: %s", name, error_kind(e))
                return None
            kv_set(self.con, key, str(topic.message_thread_id))
        await self._icon(name, topic.message_thread_id)
        return topic.message_thread_id

    def _forget(self, name: str) -> None:
        self.con.execute("DELETE FROM kv WHERE key = ?", (f"topic:{self.chat_id}:{name}",))

    async def _send(self, name: str, method, **kw):
        thread = await self.thread(name)
        try:
            return await method(chat_id=self.chat_id, message_thread_id=thread, **kw)
        except Exception as e:  # noqa: BLE001
            if not thread or not any(g in str(e).lower() for g in GONE):
                raise
        self._forget(name)
        return await method(chat_id=self.chat_id, message_thread_id=await self.thread(name), **kw)

    # ---- отчёты приложений («Отправить лог», api/reports.py) ----

    async def report(self, caption: str, name: str, body: bytes) -> tuple[int, int] | None:
        """Журнал ошибок из приложения — файлом в тему отчётов; лог-группы нет — владельцу в личку.
        Возвращает (chat_id, message_id) отправленного сообщения — по нему код журнала ведёт к файлу; нет данных — None.
        Не дошло — исключение: клиент должен узнать и отправить другим путём."""
        from aiogram.types import BufferedInputFile
        file = BufferedInputFile(body, filename=name)
        if self.chat_id:
            sent = await self._send(REPORT_TOPIC, self.bot.send_document, document=file, caption=caption[:1000])
        elif self.owner_id:
            sent = await self.bot.send_document(chat_id=self.owner_id, document=file, caption=caption[:1000])
        else:
            raise RuntimeError("некуда слать отчёт: нет ни лог-группы, ни владельца")
        chat, message_id = getattr(getattr(sent, "chat", None), "id", None), getattr(sent, "message_id", None)
        return (chat, message_id) if isinstance(chat, int) and isinstance(message_id, int) else None

    # ---- события ----

    async def event(self, icon: str, title: str, user: TgUser | None = None, lines: list[str] | None = None,
                    error: bool = False) -> None:
        if not self.chat_id:
            return
        try:
            await self._send(ERROR_TOPIC if error else TOPIC, self.bot.send_message,
                             text=card(icon, title, user, lines, self.owner_id),
                             parse_mode="HTML", link_preview_options={"is_disabled": True})
        except Exception as e:  # noqa: BLE001
            log.warning("лог не отправлен: %s", error_kind(e))

    async def startup_notice(self, text: str) -> None:
        """Sanitized startup report, same event topic as the normal startup message."""
        if not self.chat_id:
            raise RuntimeError("Не задана лог-группа")
        await self._send(TOPIC, self.bot.send_message, text=text)

    async def backup_document(self, path: Path, caption: str) -> None:
        """Only the owner's known private forum and existing Data topic; no fallback."""
        from aiogram.types import FSInputFile

        if self.chat_id != LOG_CHAT_ID or not self.owner_id:
            raise DeliveryError("Лог-группа не совпадает с подтвержденной группой Data.")
        chat = await self.bot.get_chat(self.chat_id)
        if (chat.id != self.chat_id or chat.type != "supergroup" or not chat.is_forum
                or getattr(chat, "username", None) or getattr(chat, "active_usernames", None)
                or getattr(chat, "linked_chat_id", None)):
            raise DeliveryError("Группа Data не подтверждена как закрытый форум.")
        owner = await self.bot.get_chat_member(self.chat_id, self.owner_id)
        if (owner.user.id != self.owner_id or owner.user.is_bot
                or owner.status not in ("creator", "administrator")):
            raise DeliveryError("Владелец не подтвержден в группе Data.")
        sent = await self.bot.send_document(chat_id=self.chat_id, message_thread_id=BACKUP_DATA_TOPIC_ID,
                                            document=FSInputFile(path), caption=caption, parse_mode=None,
                                            request_timeout=300)
        if (getattr(getattr(sent, "chat", None), "id", None) != self.chat_id
                or getattr(sent, "message_thread_id", None) != BACKUP_DATA_TOPIC_ID
                or not getattr(sent, "message_id", None)
                or getattr(getattr(sent, "document", None), "file_size", None) != path.stat().st_size):
            raise DeliveryError("Telegram не подтвердил точную тему и размер архива.")

    async def backup_notice(self, state: str, message: str) -> None:
        """Только статус, в существующие темы. Планировщик должен узнать об отказе Telegram."""
        if not self.chat_id:
            raise RuntimeError("Не задана лог-группа резервных копий")
        ok = state == "ok"
        text = (card("✅", message) if ok else
                card("❌", "Резервная копия Sonar", lines=[f"<code>{escape(message)}</code>"]))
        await self._send(TOPIC if ok else ERROR_TOPIC, self.bot.send_message,
                         text=text, parse_mode="HTML", link_preview_options={"is_disabled": True})

    async def admin_alarm(self, text: str) -> None:
        """Тревога о входе в админку — в свою тему «Админка» (admin/alarm.py). Текст — готовый HTML."""
        if not self.chat_id:
            return
        try:
            await self._send(ADMIN_TOPIC, self.bot.send_message, text=text[:4096],
                             parse_mode="HTML", link_preview_options={"is_disabled": True})
        except Exception as e:  # noqa: BLE001
            log.warning("тревога админки не отправлена: %s", error_kind(e))

    async def error(self, title: str, err: BaseException | str, user: TgUser | None = None) -> None:
        text = error_kind(err)
        await self.event("❌", title, user, [f"<code>{escape(text[:3000])}</code>"], error=True)

    async def bot_error(self, err: BaseException, user: TgUser | None = None) -> None:
        await self.event("❌", "Ошибка в боте", user, [f"<code>{escape(bot_error_detail(err))}</code>"], error=True)

    async def start_icons(self) -> None:
        """При старте — иконки всем уже известным темам."""
        if not self.chat_id:
            return
        for name in (TOPIC, ERROR_TOPIC, ADMIN_TOPIC):
            t = kv_get(self.con, f"topic:{self.chat_id}:{name}")
            if t:
                await self._icon(name, int(t))
