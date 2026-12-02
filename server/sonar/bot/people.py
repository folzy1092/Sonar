"""Пользователи и рассылка в боте (ADMIN.md §6, BOT.md §2.12ж).

- `/users [поиск]` — владелец и помощники с правом `moderation`: список аккаунтов страницами (тот же поиск, что в админке:
  логин, `@username`, `#номер`, Telegram), под ним кнопки ‹ ›; у каждого — /who.
- Рассылка: админка («Рассылка», «Разослать» при выпуске сборки) зовёт `app.state.on_broadcast(html, user_ids)` — бот
  сам рассылает в фоне, не чаще `RATE` сообщений в секунду (лимит Telegram — 30), не прерывая ответ админки.
  Получатели — у кого привязан Telegram и кто не забанен; `user_ids=None` — все такие.
- `/broadcast текст` — только владелец и только в личке: превью с числом получателей и кнопки «Разослать» / «Отмена»
  (`bc:go:<n>` / `bc:no:<n>`, `n` — номер черновика); текст ждёт подтверждения в памяти (в callback_data он не влезает)
  не дольше `PENDING_S`. Кнопка старого превью ничего не шлёт, повторное нажатие — «Уже разослано». В журнал админки —
  `broadcast` с `via: bot` и началом текста.
- Рассылки идут по одной (`_send_lock`): админка и бот вместе не превышают `RATE`.
- CI выложил сборку в бету (`POST /api/updates/ci`) — владельцу сообщение с кнопкой «В релиз» (`bld:prom:<id>`).
"""
from __future__ import annotations

import asyncio
import hashlib
import itertools
import logging
import sqlite3
import time

from aiogram import F, Router
from aiogram.exceptions import TelegramForbiddenError, TelegramRetryAfter
from aiogram.filters import Command, CommandObject
from aiogram.types import CallbackQuery, Message

from .. import staff
from ..admin import users as admin_users
from .emoji import e, h
from .ui import Btn, Screen, quote

router = Router()
log = logging.getLogger("sonar.people")
PAGE = 15
RATE = 20            # сообщений рассылки в секунду
QUERY_MAX = 40       # символов поиска; в кнопке ‹ › ещё и по байтам — в callback_data влезает 64 байта
CB_QUERY_BYTES = 52  # 64 − «ppl:<стр>:»
DUP_WINDOW_S = 120   # тот же текст повторно (двойной клик, повтор формы) — не рассылаем
TEXT_MAX = 3000      # как в форме «Рассылка» админки
PENDING_S = 600      # сколько текст /broadcast ждёт «Разослать»
AUDIT_TEXT = 200     # сколько символов текста рассылки пишем в журнал


def _allowed(ctx, tg_id: int) -> bool:
    return staff.allowed(ctx, tg_id, "moderation")


def users_screen(con: sqlite3.Connection, query: str, page: int) -> Screen:
    page = max(page, 1)
    rows, total = _page(con, query, page)
    pages = max(1, (total + PAGE - 1) // PAGE)
    head = f"{e('users')} <b>Пользователи</b>: {total}" + (f" · поиск «{h(query)}»" if query else "")
    lines = []
    for r in rows:
        mark = " ⛔" if r["banned"] else ""
        tg = " · TG" if r["tg_id"] else ""
        lines.append(f"<code>#{r['number']}</code> <b>{h(r['login'])}</b> @{h(r['username'])}{tg}{mark}")
    body = "\n".join(lines) or "Никого."
    nav = []
    q = query.encode()[:CB_QUERY_BYTES].decode(errors="ignore")
    if page > 1:
        nav.append(Btn("‹", None, f"ppl:{page - 1}:{q}"))
    if page < pages:
        nav.append(Btn("›", None, f"ppl:{page + 1}:{q}"))
    hint = "Карточка — <code>/who логин</code>, поиск — <code>/users текст</code>"
    return Screen(html=f"{head}\n" + quote(body) + f"\nСтр. {page} из {pages}. {hint}", kb=[nav] if nav else [])


def _page(con: sqlite3.Connection, query: str, page: int) -> tuple[list[dict], int]:
    """Страница по PAGE строк (столько влезает в сообщение) поверх страниц админки по `admin_users.PAGE`."""
    start = (page - 1) * PAGE
    big = start // admin_users.PAGE + 1
    rows, total = admin_users.listing(con, query, "all", "new", big)
    offset = start - (big - 1) * admin_users.PAGE
    chunk = rows[offset:offset + PAGE]
    if len(chunk) < PAGE and offset + PAGE > admin_users.PAGE:
        more, _ = admin_users.listing(con, query, "all", "new", big + 1)
        chunk += more[:PAGE - len(chunk)]
    return chunk, total


@router.message(Command("users"))
async def cmd_users(msg: Message, command: CommandObject, ctx):
    if not _allowed(ctx, msg.from_user.id):
        return
    query = (command.args or "").strip()[:QUERY_MAX]
    await ctx.shower.send(msg.chat.id, users_screen(ctx.accounts.con, query, 1))


@router.callback_query(F.data.startswith("ppl:"))
async def ppl_button(q: CallbackQuery, ctx):
    if not _allowed(ctx, q.from_user.id):
        return await q.answer("Только для владельца и модераторов", show_alert=True)
    await q.answer()
    parts = (q.data or "").split(":", 2)
    page, query = (parts[1], parts[2]) if len(parts) == 3 else ("1", "")
    try:
        n = int(page)
    except ValueError:
        n = 1
    await ctx.shower.edit(q.message, users_screen(ctx.accounts.con, query, n))


# ---- рассылка ----

def recipients(con: sqlite3.Connection, user_ids: list[str] | None) -> list[int]:
    if user_ids is not None and not user_ids:
        return []
    sql = "SELECT tg_id FROM users WHERE tg_id IS NOT NULL AND banned = 0"
    args: list = []
    if user_ids is not None:
        sql += f" AND id IN ({','.join('?' * len(user_ids))})"
        args = list(user_ids)
    return [r[0] for r in con.execute(sql + " ORDER BY number", args)]


_send_lock: asyncio.Lock | None = None


async def _send_all(ctx, tg_ids: list[int], html: str) -> tuple[int, int]:
    global _send_lock
    if _send_lock is None:
        _send_lock = asyncio.Lock()
    async with _send_lock:   # две рассылки сразу — это 2 × RATE в секунду, выше лимита Telegram
        return await _send_each(ctx, tg_ids, html)


async def _send_each(ctx, tg_ids: list[int], html: str) -> tuple[int, int]:
    sent = failed = 0
    for tg_id in tg_ids:
        for attempt in range(2):
            try:
                await ctx.bot.send_message(tg_id, html, parse_mode="HTML", link_preview_options={"is_disabled": True})
                sent += 1
                break
            except TelegramRetryAfter as err:
                if attempt:
                    failed += 1
                    break
                await asyncio.sleep(err.retry_after + 1)
            except TelegramForbiddenError:   # заблокировал бота
                failed += 1
                break
            except Exception:  # noqa: BLE001 — один получатель не должен ронять рассылку
                failed += 1
                break
        await asyncio.sleep(1 / RATE)
    log.info("рассылка: доставлено %s, не дошло %s", sent, failed)
    return sent, failed


_tasks: set[asyncio.Task] = set()
_recent: dict[str, float] = {}


def broadcast(ctx, html: str, user_ids: list[str] | None) -> int | None:
    """Запустить рассылку в фоне; → сколько получателей, None — такая же только что ушла (не дублируем)."""
    key = hashlib.sha256((html + "|" + ("*" if user_ids is None else ",".join(sorted(user_ids)))).encode()).hexdigest()
    now = time.monotonic()
    for k, at in list(_recent.items()):
        if now - at > DUP_WINDOW_S:
            del _recent[k]
    if key in _recent:
        return None
    _recent[key] = now
    tg_ids = recipients(ctx.accounts.con, user_ids)
    if tg_ids:
        task = asyncio.create_task(_send_all(ctx, tg_ids, html))
        _tasks.add(task)
        task.add_done_callback(_tasks.discard)
    return len(tg_ids)


def broadcast_html(text: str) -> str:
    """Текст из админки — как есть, но с экранированием: разметку в рассылку не пускаем."""
    return f"{e('info')} <b>Sonar</b>\n" + quote(h(text.strip()))


def build_html(b) -> str:
    name = {"windows": "Windows", "ios": "iPhone"}.get(b.platform, b.platform)
    notes = b.notes.get("ru") or b.notes.get("en") or ""
    # сборка части людей на сайте не лежит для всех — туда не отправляем
    tail = " само." if b.audience or b.rollout is not None else " само, файл — на try-sonar.ru."
    return (f"{e('success')} <b>Вышла Sonar {h(b.version)} для {name}</b>\n" + quote(h(notes[:1500]))
            + "\nОбновление придёт в приложении" + tail)


# ---- /broadcast ----

_pending: dict[int, tuple[int, str, float]] = {}   # tg_id → (номер черновика, текст, когда)
_sent: dict[int, int] = {}                          # tg_id → номер последнего разосланного черновика
_draft_no = itertools.count(1)


def _usage() -> Screen:
    return Screen(html=f"{e('info')} <b>Рассылка</b>\n" + quote(
        f"<code>/broadcast текст</code> — всем, у кого привязан Telegram и нет бана. До {TEXT_MAX} символов, "
        "разметка не проходит. Перед отправкой — превью и подтверждение."))


@router.message(Command("broadcast"), F.chat.type == "private")
async def cmd_broadcast(msg: Message, command: CommandObject, ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    text = (command.args or "").strip()
    if not text:
        return await ctx.shower.send(msg.chat.id, _usage())
    if len(text) > TEXT_MAX:
        return await ctx.shower.send(msg.chat.id, Screen(
            html=f"{e('warning')} Длинно: {len(text)} символов, можно до {TEXT_MAX}."))
    n = next(_draft_no)
    _pending[msg.from_user.id] = (n, text, time.monotonic())
    count = len(recipients(ctx.accounts.con, None))
    html = (f"{e('info')} <b>Разослать? Получателей: {count}</b>\nТак увидят:\n\n" + broadcast_html(text))
    cancel = Btn("Отмена", None, f"bc:no:{n}")
    kb = [[Btn("Разослать", "success", f"bc:go:{n}", style="success"), cancel]] if count else [[cancel]]
    await ctx.shower.send(msg.chat.id, Screen(html=html, kb=kb))


def _draft_of(data: str) -> tuple[str, int] | None:
    parts = data.split(":")
    if len(parts) != 3 or parts[1] not in ("go", "no") or not parts[2].isdigit():
        return None
    return parts[1], int(parts[2])


@router.callback_query(F.data.startswith("bc:"))
async def bc_button(q: CallbackQuery, ctx):
    if not ctx.is_owner(q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    uid = q.from_user.id
    parsed = _draft_of(q.data or "")
    # До первого await — только синхронные шаги: двойное нажатие не разошлёт дважды и не затрёт «Рассылка пошла».
    if parsed is not None and _sent.get(uid) == parsed[1]:
        return await q.answer("Уже разослано")
    entry = _pending.get(uid)
    if parsed is None or entry is None or entry[0] != parsed[1]:
        await q.answer()
        return await ctx.shower.edit(q.message, Screen(html="Это превью устарело — пришли <code>/broadcast</code> ещё раз."))
    del _pending[uid]
    action, n = parsed
    if action == "no":
        await q.answer()
        return await ctx.shower.edit(q.message, Screen(html="Рассылка отменена."))
    if time.monotonic() - entry[2] > PENDING_S:
        await q.answer()
        return await ctx.shower.edit(q.message, Screen(html="Текст устарел — пришли <code>/broadcast</code> ещё раз."))
    text = entry[1]
    count = broadcast(ctx, broadcast_html(text), None)
    _sent[uid] = n
    await q.answer()
    if count is None:
        return await ctx.shower.edit(q.message, Screen(html="Такая же рассылка только что ушла — второй раз не шлю."))
    admin_users.audit(ctx.accounts.con, f"telegram:{uid}", "broadcast", None,
                      recipients=count, audience="все", via="bot", text=text[:AUDIT_TEXT])
    await ctx.shower.edit(q.message, Screen(
        html=f"{e('success')} Рассылка пошла. Получателей: {count}." if count else "Получателей нет."))


# ---- CI выложил бету ----

async def build_notice(ctx, b) -> None:
    """`app.state.on_build`: владельцу — что CI выложил в бету, и кнопка «В релиз»."""
    if not ctx.settings.owner_tg_id:
        return
    name = {"windows": "Windows", "ios": "iPhone"}.get(b.platform, b.platform)
    html = (f"{e('info')} <b>Бета: {name} {h(b.version)}</b>" + (f" ({b.build})" if b.build else "") + "\n"
            + quote("CI собрал и выложил в бету — её видят только логины беты (SONAR_BETA_USERS). Проверил — переводи в релиз всем."))
    kb = [[Btn("В релиз", "success", f"bld:prom:{b.id}", style="success")]]
    try:
        await ctx.shower.send(ctx.settings.owner_tg_id, Screen(html=html, kb=kb))
    except Exception:  # noqa: BLE001
        log.exception("не отправил владельцу о бете %s", b.tag)
