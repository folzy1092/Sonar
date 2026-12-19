"""Обращения «Баг / Идея» (BOT.md §2.10): одно обращение = одна тема в группе поддержки.

Пока группы нет (SUPPORT_GROUP_ID пуст), обращения приходят владельцу в личку: ответ на
пересланное сообщение (reply) уходит пользователю. С группой — всё, что пишут в теме.
"""
from __future__ import annotations

import logging
import secrets
import sqlite3

from aiogram import Bot
from aiogram.exceptions import TelegramAPIError, TelegramBadRequest
from aiogram.types import FSInputFile, InlineKeyboardButton, InlineKeyboardMarkup, Message

from .. import bans, log_codes
from ..accounts import User
from ..config import Settings
from ..db import kv_get, kv_set, now_ms, tx
from .emoji import e, h, icon
from .screens import PLATFORMS, code, quote

log = logging.getLogger("sonar.support")

KIND = {"bug": "🐞 Баг", "idea": "💡 Идея", "support": "💬 Поддержка"}
KIND_NAME = {"bug": "Баг", "idea": "Идея", "support": "Поддержка"}          # для заголовка темы — без значка
TOPIC_NAME = {"error": "Ошибка", "payment": "Оплата", "account": "Аккаунт", "question": "Вопрос"}
PLATFORM_NAME = {**PLATFORMS, "web": "Сайт"}
TELEGRAM_FILE_MAX = 50 * 1024 * 1024    # Bot API не шлёт файлы крупнее; дальше — ссылка на файл на сервере
TELEGRAM_PHOTO_MAX = 10 * 1024 * 1024   # у send_photo предел меньше
REPLY_SENT, REPLY_SITE_ONLY, REPLY_FAILED = "sent", "site_only", "failed"     # итог `Support.reply`
PHOTO_MIME = ("image/jpeg", "image/png", "image/webp")


class Support:
    def __init__(self, bot: Bot, con: sqlite3.Connection, settings: Settings):
        self.bot, self.con, self.s = bot, con, settings

    @property
    def staff_chat(self) -> int | None:
        return self.s.support_group_id or self.s.owner_tg_id

    @property
    def topics(self) -> bool:
        return bool(self.s.support_group_id)

    def open_ticket(self, tg_id: int) -> sqlite3.Row | None:
        # открытых может быть несколько (с сайта обращение заводится и при открытом из бота): бот пишет в самое свежее
        return self.con.execute("SELECT * FROM tickets WHERE tg_id = ? AND status = 'open' ORDER BY created_at DESC LIMIT 1",
                                (tg_id,)).fetchone()

    def ticket(self, tid: str) -> sqlite3.Row | None:
        return self.con.execute("SELECT * FROM tickets WHERE id = ?", (tid,)).fetchone()

    def blocked(self, tg_id: int) -> bool:
        return self.block_of(tg_id) is not None

    def block_of(self, tg_id: int):
        """Блок обращений (`bans.report_block_of`): причина и срок, или None."""
        return bans.report_block_of(self.con, tg_id)

    def _staff_kb(self, tid: str) -> InlineKeyboardMarkup:
        b = lambda t, k, a: InlineKeyboardButton(text=t, icon_custom_emoji_id=icon(k), callback_data=f"t:{a}:{tid}")  # noqa: E731
        return InlineKeyboardMarkup(inline_keyboard=[[b("Принять", "confirm", "acc"), b("Отклонить", "cancel", "rej")],
                                                     [b("Закрыть", "closed", "cls")]])

    async def create(self, user: User | None, msg: Message, kind: str, platform: str) -> str:
        tid = secrets.token_hex(4)
        tg = msg.from_user
        who = h(tg.full_name) + (f" (@{h(tg.username)})" if tg.username else "")
        title = f"#{tid} · {KIND[kind]} · {PLATFORMS.get(platform, platform)} — {tg.full_name}"[:128]
        topic_id = None
        if self.topics:
            topic = await self.bot.create_forum_topic(chat_id=self.staff_chat, name=title)
            topic_id = topic.message_thread_id
        self.con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, topic_id, status, created_at) VALUES (?,?,?,?,?,?,?,?)",
                         (tid, user.id if user else None, tg.id, kind, platform, topic_id, "open", now_ms()))
        acc = (f"Логин: {code('@' + user.username)} · {code(f'#{user.number}')}\n"
               f"Профиль: {self.s.site_url}/@{h(user.username)}") if user else "Без аккаунта"
        card = (f"{e('support')} <b>Обращение {code('#' + tid)}</b> · {KIND[kind]} · {PLATFORMS.get(platform, platform)}\n"
                + quote(f"Кто: {who} · ID {code(tg.id)}\n{acc}")
                + ("" if self.topics else "\nОтветь реплаем на сообщение ниже — ответ уйдёт пользователю."))
        await self.bot.send_message(self.staff_chat, card, parse_mode="HTML", message_thread_id=topic_id,
                                    reply_markup=self._staff_kb(tid))
        await self.forward(self.ticket(tid), msg)
        return tid

    async def forward(self, t: sqlite3.Row, msg: Message) -> None:
        """Сообщение пользователя → в тему (или владельцу), копия — в support_messages."""
        sent = await self.bot.copy_message(chat_id=self.staff_chat, from_chat_id=msg.chat.id, message_id=msg.message_id,
                                           message_thread_id=t["topic_id"])
        kv_set(self.con, f"relay:{self.staff_chat}:{sent.message_id}", t["id"])
        file_id, kind = _file(msg)
        self.con.execute("INSERT INTO support_messages (ticket_id, author, text, file_id, file_kind, created_at) VALUES (?,?,?,?,?,?)",
                         (t["id"], "user", msg.text or msg.caption, file_id, kind, now_ms()))

    def ticket_for_staff_message(self, msg: Message) -> sqlite3.Row | None:
        if self.topics and msg.chat.id == self.s.support_group_id and msg.message_thread_id:
            return self.con.execute("SELECT * FROM tickets WHERE topic_id = ?", (msg.message_thread_id,)).fetchone()
        if self._relay_chat(msg) and msg.reply_to_message:
            tid = kv_get(self.con, f"relay:{msg.chat.id}:{msg.reply_to_message.message_id}")
            return self.ticket(tid) if tid else None
        return None

    def _relay_chat(self, msg: Message) -> bool:
        """Чат, где ответ реплаем находит обращение по сообщению: личка владельца без тем или общий чат группы
        (карточка ушла без темы, когда её создание упало)."""
        if not self.topics:
            return msg.chat.id == self.s.owner_tg_id
        return msg.chat.id == self.s.support_group_id and not msg.message_thread_id

    async def reply(self, t: sqlite3.Row, msg: Message) -> str:
        """Ответ поддержки → пользователю: «💬 Поддержка:» + текст или медиа.
        Сначала запись в базу — ответ виден на сайте, даже если Telegram доставку не принял.
        Итог: REPLY_SENT (дошло в Telegram), REPLY_SITE_ONLY (у обращения нет Telegram — человек увидит ответ
        на сайте), REPLY_FAILED (Telegram отказал: бот заблокирован и т. п.)."""
        file_id, kind = _file(msg)
        self.con.execute("INSERT INTO support_messages (ticket_id, author, text, file_id, file_kind, created_at) VALUES (?,?,?,?,?,?)",
                         (t["id"], "admin", msg.text or msg.caption, file_id, kind, now_ms()))
        if not t["tg_id"]:
            return REPLY_SITE_ONLY
        try:
            await self._deliver(t["tg_id"], msg)
        except TelegramAPIError as err:
            log.warning("ответ по обращению %s не дошёл в Telegram: %s", t["id"], type(err).__name__)  # текст сообщения не пишем
            return REPLY_FAILED
        return REPLY_SENT

    async def _deliver(self, tg_id: int, msg: Message) -> None:
        head = f"{e('support')} <b>Поддержка:</b>"
        if msg.text:
            await self.bot.send_message(tg_id, f"{head}\n{h(msg.text)}", parse_mode="HTML")
        else:
            cap = f"{head}\n{h(msg.caption)}" if msg.caption else head
            await self.bot.copy_message(chat_id=tg_id, from_chat_id=msg.chat.id, message_id=msg.message_id,
                                        caption=cap, parse_mode="HTML")

    async def verdict(self, tid: str, accepted: bool) -> str:
        """Записать решение один раз и затем уведомить автора. Статус обращения не меняется."""
        with tx(self.con):
            t = self.ticket(tid)
            if not t or t["kind"] not in ("idea", "bug"):
                return "missing"
            if t["verdict"] is not None:
                return "already"
            idea = t["kind"] == "idea"
            what = "Твоя идея" if idea else "Твой баг-репорт"
            word = ("принята" if idea else "принят") if accepted else ("отклонена" if idea else "отклонён")
            self.con.execute("UPDATE tickets SET verdict = ? WHERE id = ?", ("accepted" if accepted else "rejected", tid))
            self.con.execute(
                "INSERT INTO support_messages (ticket_id, author, text, created_at) VALUES (?, 'admin', ?, ?)",
                (tid, f"{what} #{tid} {word}.", now_ms()),
            )
        if not t["tg_id"]:
            return REPLY_SITE_ONLY
        try:
            badge = e("success") if accepted else e("cancel")
            await self.bot.send_message(t["tg_id"], f"{badge} {what} {code('#' + tid)} {word}", parse_mode="HTML")
        except TelegramAPIError as err:
            log.warning("решение по обращению %s не дошло в Telegram: %s", tid, type(err).__name__)
            return REPLY_FAILED
        return REPLY_SENT

    async def close(self, tid: str, notify_user: bool) -> None:
        from .screens import ticket_closed
        t = self.ticket(tid)
        self.con.execute("UPDATE tickets SET status = CASE WHEN status = 'open' THEN 'closed' ELSE status END,"
                         " closed_at = COALESCE(closed_at, ?) WHERE id = ?", (now_ms(), tid))
        if notify_user and t and t["tg_id"]:
            await self.bot.send_message(t["tg_id"], ticket_closed(tid), parse_mode="HTML")
        if t and t["topic_id"]:
            try:
                await self.bot.close_forum_topic(self.staff_chat, t["topic_id"])
            except TelegramBadRequest:
                pass
        if t:
            await self.bot.send_message(self.staff_chat, f"{e('closed')} Обращение {code('#' + tid)} закрыто.",
                                        parse_mode="HTML", message_thread_id=t["topic_id"])

    # ---- обращения с сайта (api/web_support.py): в базе они уже есть, здесь — тема в группе и файлы ----

    async def create_web(self, user: User, t: sqlite3.Row, text: str, files: list[sqlite3.Row],
                         code_row: sqlite3.Row | None = None) -> None:
        """Новое обращение с сайта → тема форума (или личка владельца) с карточкой, текстом и файлами.
        Тема не создалась — карточка с «#номером» уходит в общий чат, ответ реплаем находит обращение по сообщению."""
        if not self.staff_chat:
            return
        t = await self._ensure_topic(user, t)
        await self._send_card(user, t, code_row)
        await self._to_staff(t, text, files)

    async def post_web(self, user: User, t: sqlite3.Row, text: str, files: list[sqlite3.Row]) -> None:
        """Новое сообщение человека в обращение с сайта → в ту же тему. Темы у обращения нет, хотя они включены
        (прошлая попытка упала), — пробуем создать снова и кладём в неё карточку."""
        if not self.staff_chat:
            return
        fresh = await self._ensure_topic(user, t)
        if fresh["topic_id"] and not t["topic_id"]:
            await self._send_card(user, fresh, log_codes.lookup(self.con, fresh["log_code"]))
        await self._to_staff(fresh, text, files)

    async def _ensure_topic(self, user: User, t: sqlite3.Row) -> sqlite3.Row:
        """Обращение со свежей строкой из базы; при включённых темах и пустом `topic_id` — с новой темой.
        Сбой Telegram не бросаем: обращение уже в базе, владелец получит его в общий чат."""
        if not self.topics or t["topic_id"]:
            return t
        title = " · ".join([f"#{t['id']}", KIND_NAME[t["kind"]], *([TOPIC_NAME[t["topic"]]] if t["topic"] else []),
                            PLATFORM_NAME.get(t["platform"], t["platform"])]) + f" — @{user.username}"
        try:
            topic = await self.bot.create_forum_topic(chat_id=self.staff_chat, name=title[:128])
        except Exception:  # noqa: BLE001 — Telegram может упасть как угодно, обращение не теряем
            log.exception("тема для обращения %s не создалась, шлём в общий чат", t["id"])
            return t
        self.con.execute("UPDATE tickets SET topic_id = ? WHERE id = ?", (topic.message_thread_id, t["id"]))
        return self.ticket(t["id"])

    async def _send_card(self, user: User, t: sqlite3.Row, code_row: sqlite3.Row | None) -> None:
        sent = await self.bot.send_message(self.staff_chat, self._web_card(user, t, code_row), parse_mode="HTML",
                                           message_thread_id=t["topic_id"], reply_markup=self._staff_kb(t["id"]),
                                           disable_web_page_preview=True)
        self._remember(sent, t["id"])

    def _web_card(self, user: User, t: sqlite3.Row, code_row: sqlite3.Row | None) -> str:
        what = [KIND[t["kind"]]] + ([TOPIC_NAME[t["topic"]]] if t["topic"] else []) + [PLATFORM_NAME.get(t["platform"], t["platform"])]
        tg = f"ID {code(user.tg_id)}" if t["tg_id"] else "не привязан"
        who = f"Кто: {code('@' + user.username)} · {code(f'#{user.number}')} · Telegram: {tg} · с сайта"
        lines = [who, f"Профиль: {self.s.site_url}/@{h(user.username)}"]
        if t["log_code"]:
            url, mark = log_codes.link(code_row), code(t["log_code"])
            lines.append("Код журнала: " + (f'<a href="{url}">{mark}</a>' if url else mark))
        hint = "" if t["topic_id"] else "\nОтветь реплаем на сообщение ниже — ответ уйдёт на сайт."
        return f"{e('support')} <b>Обращение {code('#' + t['id'])}</b> · {' · '.join(what)}\n{quote(chr(10).join(lines))}{hint}"

    async def _to_staff(self, t: sqlite3.Row, text: str, files: list[sqlite3.Row]) -> None:
        body = text if t["topic_id"] else f"#{t['id']}\n{text}"    # без темы (личка владельца, сбой) — номер обращения в тексте
        self._remember(await self.bot.send_message(self.staff_chat, body, message_thread_id=t["topic_id"]), t["id"])
        for f in files:
            await self._send_file(t, f)

    def _remember(self, sent: Message, tid: str) -> None:
        """Без тем ответ владельца реплаем находит обращение по сообщению (`ticket_for_staff_message`)."""
        kv_set(self.con, f"relay:{self.staff_chat}:{sent.message_id}", tid)

    async def _send_file(self, t: sqlite3.Row, f: sqlite3.Row) -> None:
        """До 50 МБ — самим файлом, крупнее (или Telegram не принял) — ссылкой на файл на сервере."""
        if f["size"] <= TELEGRAM_FILE_MAX:
            try:
                return self._remember(await self._upload(t, f), t["id"])
            except TelegramAPIError:
                log.warning("файл %s обращения %s не ушёл в Telegram, шлём ссылку", f["id"], t["id"], exc_info=True)
        link = f"{self.s.site_url}/api/support/files/{f['token']}"
        text = f"Файл {f['name']}, {_size(f['size'])}: {link} (30 дней)"
        self._remember(await self.bot.send_message(self.staff_chat, text, message_thread_id=t["topic_id"]), t["id"])

    async def _upload(self, t: sqlite3.Row, f: sqlite3.Row) -> Message:
        media = FSInputFile(f["path"], filename=f["name"])
        args = {"chat_id": self.staff_chat, "message_thread_id": t["topic_id"], "caption": f["name"]}
        if f["mime"] in PHOTO_MIME and f["size"] <= TELEGRAM_PHOTO_MAX:
            return await self.bot.send_photo(photo=media, **args)
        if f["mime"] == "video/mp4":
            return await self.bot.send_video(video=media, **args)
        return await self.bot.send_document(document=media, **args)


def _size(n: int) -> str:
    return f"{n / 1024 ** 3:.1f} ГБ" if n >= 1024 ** 3 else f"{max(1, round(n / 1024 ** 2))} МБ"


def _file(msg: Message) -> tuple[str | None, str | None]:
    if msg.photo:
        return msg.photo[-1].file_id, "photo"
    for kind in ("video", "document", "voice", "animation", "video_note", "audio"):
        f = getattr(msg, kind, None)
        if f:
            return f.file_id, kind
    return None, None
