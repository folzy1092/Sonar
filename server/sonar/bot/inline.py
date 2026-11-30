"""Инлайн-режим бота (docs/PACK_2.md §9): `@SonarMusicApp ник` в любом чате → карточка «сейчас слушает» или «последнее».

Карточку отправляют в чат, где её видят все, поэтому приватность — глазами гостя сайта (`privacy.now_playing`,
«только друзья» тут не открывается никому, даже про себя). Пустой запрос — свой профиль, если Telegram привязан к
аккаунту (ответ `is_personal`); не привязан — кнопка «Привязать аккаунт» в бота; своё «сейчас играет» закрыто — только
кнопка-подсказка, без карточки (чтобы не отправить её в чат). Закрытый, забаненный и несуществующий ник — одна строка
«Профиль закрыт или не найден», их не различаем.

«Слушать» — короткая ссылка трека от имени хозяина профиля (он открыл «сейчас играет» всем — значит, трек можно
показать и ссылкой; тот же трек — тот же код). Готовый код не переписывается (`refresh=False`): ссылку, которой хозяин
поделился сам, инлайн не портит. Разбор запроса и сборка ответа — чистые функции (`answer`), aiogram только отправляет.
"""
from __future__ import annotations

import hashlib
import logging
import re
import sqlite3
from dataclasses import dataclass

from aiogram import Router
from aiogram.exceptions import TelegramBadRequest
from aiogram.types import (InlineKeyboardButton, InlineKeyboardMarkup, InlineQuery, InlineQueryResultArticle,
                           InlineQueryResultPhoto, InlineQueryResultsButton, InputTextMessageContent)

from .. import api  # noqa: F401 — раньше public_profile: тот иначе замыкает круг импорта через sonar.api
from .. import public_profile, shares
from ..db import now_ms
from .emoji import h

router = Router()
log = logging.getLogger(__name__)

CACHE_S = 15
QUERY_MAX = 64
BAR_CELLS = 10
CLOSED = "Профиль закрыт или не найден"
SELF_CLOSED = "«Сейчас играет» скрыто приватностью"
NOTHING = "ещё ничего не слушал(а)"
LINK_TEXT = "Привязать аккаунт Sonar"
LINK_START = "inline"   # /start inline — главный экран бота, там вход и привязка Telegram
SITE_PREFIX = re.compile(r"^(?:https?://)?(?:www\.)?try-sonar\.ru(?:/[a-z]{2})?/", re.IGNORECASE)


@dataclass(frozen=True)
class Card:
    """Один результат: есть `photo` и `thumb` — карточка с обложкой, иначе текстом."""
    id: str
    title: str
    description: str
    html: str
    photo: str | None = None
    thumb: str | None = None
    buttons: tuple[tuple[str, str], ...] = ()


@dataclass(frozen=True)
class Answer:
    cards: tuple[Card, ...]
    personal: bool = False
    button: str | None = None     # кнопка над результатами → /start inline


def parse(query: str) -> str | None:
    """Ник из запроса: `ник`, `@ник` или ссылка `try-sonar.ru/@ник`. Пусто — "" (свой профиль), мусор — None."""
    q = (query or "").strip()[:QUERY_MAX]
    if not q:
        return ""
    nick = SITE_PREFIX.sub("", q).split()[0].removeprefix("@").rstrip("/")
    return nick if shares.BY_RE.fullmatch(nick) else None


def clock(ms: int) -> str:
    s = max(ms, 0) // 1000
    return f"{s // 3600}:{s // 60 % 60:02d}:{s % 60:02d}" if s >= 3600 else f"{s // 60}:{s % 60:02d}"


def progress(position_ms: int, duration_ms: int | None) -> str:
    """«1:23 ▰▰▰▱▱▱▱▱▱▱ 3:45»; длина неизвестна — только позиция."""
    if not duration_ms or duration_ms <= 0:
        return clock(position_ms)
    pos = min(max(position_ms, 0), duration_ms)
    filled = round(BAR_CELLS * pos / duration_ms)
    return f"{clock(pos)} {'▰' * filled}{'▱' * (BAR_CELLS - filled)} {clock(duration_ms)}"


def ago(ms: int) -> str:
    m = max(ms, 0) // 60000
    if m < 1:
        return "только что"
    if m < 60:
        return f"{m} мин назад"
    if m < 24 * 60:
        return f"{m // 60} ч назад"
    return f"{m // (24 * 60)} дн назад"


def _share_raw(track: dict) -> dict | None:
    """Трек профиля → данные короткой ссылки; сервис, которого не умеет страница `/t/`, — None."""
    src, _, tid = (track.get("ref") or "").partition(":")
    if src not in shares.SERVICES or not tid:
        return None
    if not shares.ID_RE[src].fullmatch(tid):
        return None
    raw = {"v": shares.VERSION, "t": track["title"], "a": track.get("artist") or "", "src": src, "ids": {src: tid}}
    if src == "yt":
        raw["play"] = "yt"          # SoundCloud встраиваем только полным треком — сервер этого не знает (pickPlay)
    if track.get("duration_ms"):
        raw["d"] = round(track["duration_ms"] / 1000)
    if track.get("cover_url"):
        raw["c"] = track["cover_url"]
    return raw


def listen_url(con: sqlite3.Connection, owner_id: str, track: dict) -> str | None:
    raw = _share_raw(track)
    if raw is None:
        return None
    try:
        return shares.url(shares.create(con, owner_id, raw, refresh=False))
    except shares.ShareError:
        return None


def _closed() -> Answer:
    return Answer(cards=(Card(id="closed", title=CLOSED, description="", html=h(CLOSED)),))


def card(con: sqlite3.Connection, user: sqlite3.Row, now: int, own: bool = False) -> Answer:
    nick = user["username"]
    seen = public_profile.for_viewer(con, user["id"], None, public_profile._settings(con, user["id"]))
    if seen.get("privacy.now_playing") != "everyone":
        return Answer(cards=(), personal=True, button=SELF_CLOSED) if own else _closed()
    playing, last = public_profile.player(con, user["id"], now)
    profile = (("Профиль", f"{public_profile.SITE}/@{nick}"),)
    if playing is None and last is None:
        return Answer(cards=(Card(id=f"none-{nick}", title=f"@{nick}", description=NOTHING,
                                  html=f"<b>@{h(nick)}</b> — {NOTHING}", buttons=profile),), personal=own)
    track = playing or last["track"]
    title, artist = shares._clip(track.get("title")), shares._clip(track.get("artist"))
    song = f"{title} — {artist}" if artist else title
    if playing:
        pos = playing["position_ms"] + max(now - playing["updated_at"], 0)
        head, line = f"@{nick} слушает", progress(pos, track.get("duration_ms"))
    else:
        head, line = f"Последний трек @{nick}", ago(now - last["at"])
    listen = listen_url(con, user["id"], track)
    cover = track.get("cover_url") if shares.valid_cover(track.get("cover_url")) else None
    rid = hashlib.sha256(f"{nick}|{track.get('ref')}|{bool(playing)}".encode()).hexdigest()[:32]
    return Answer(cards=(Card(id=rid, title=head, description=f"{song} · {line}",
                              html=f"🎧 <b>{h(head)}:</b>\n{h(song)}\n<code>{h(line)}</code>",
                              photo=shares.big_cover(cover), thumb=cover,
                              buttons=profile + ((("Слушать", listen),) if listen else ())),), personal=own)


def answer(con: sqlite3.Connection, query: str, tg_id: int, now: int | None = None) -> Answer:
    now = now or now_ms()
    nick = parse(query)
    if nick is None:
        return _closed()
    if nick == "":
        me = con.execute("SELECT id, username, banned FROM users WHERE tg_id = ?", (tg_id,)).fetchone()
        if me is None:
            return Answer(cards=(), personal=True, button=LINK_TEXT)
        return card(con, me, now, own=True) if not me["banned"] else Answer(cards=(), personal=True)
    user = con.execute("SELECT id, username FROM users WHERE username = ? AND banned = 0", (nick,)).fetchone()
    return card(con, user, now) if user else _closed()


def _markup(c: Card) -> InlineKeyboardMarkup | None:
    if not c.buttons:
        return None
    return InlineKeyboardMarkup(inline_keyboard=[[InlineKeyboardButton(text=t, url=u) for t, u in c.buttons]])


def _result(c: Card) -> InlineQueryResultPhoto | InlineQueryResultArticle:
    if c.photo and c.thumb:
        return InlineQueryResultPhoto(id=c.id, photo_url=c.photo, thumbnail_url=c.thumb, title=c.title,
                                      description=c.description, caption=c.html, parse_mode="HTML",
                                      reply_markup=_markup(c))
    return InlineQueryResultArticle(id=c.id, title=c.title, description=c.description or None,
                                    input_message_content=InputTextMessageContent(message_text=c.html,
                                                                                  parse_mode="HTML"),
                                    reply_markup=_markup(c))


def _plain(c: Card) -> Card:
    return Card(id=c.id, title=c.title, description=c.description, html=c.html, buttons=c.buttons)


@router.inline_query()
async def on_inline(q: InlineQuery, ctx) -> None:
    """Ошибки Telegram в лог-группу не шлём: запросы приходят от кого угодно. Обложку не принял — повтор без неё."""
    a = answer(ctx.accounts.con, q.query, q.from_user.id)
    button = InlineQueryResultsButton(text=a.button, start_parameter=LINK_START) if a.button else None
    cards = a.cards
    for attempt in range(2):
        try:
            await q.answer([_result(c) for c in cards], cache_time=CACHE_S, is_personal=a.personal, button=button)
            return
        except TelegramBadRequest as e:
            if attempt or "too old" in str(e) or not any(c.photo for c in cards):
                log.info("inline answer failed: %s", e)
                return
            cards = tuple(_plain(c) for c in cards)
