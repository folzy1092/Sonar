"""Возврат лайков из бэкапа базы — командой владельца в личке бота (админка может быть недоступна).

- Владелец присылает zip ежедневного бэкапа (в нём один `sonar.db`; его шлёт `logs.backup` в лог-группу) или голый `.db`
  с подписью `/restore_likes <ник>`. Чужим бот не отвечает.
- Копия открывается только на чтение; `sync.restore_likes(apply=False)` считает, сколько лайков вернётся, бот показывает
  превью с кнопками «Восстановить N» / «Отмена» (`rl:ok:<токен>` / `rl:no:<токен>`).
- Скачанная копия лежит во временной папке и ждёт кнопку в памяти не дольше `PENDING_S`; просроченные папки удаляются при
  каждой новой команде или нажатии. После «Восстановить» (или «Отмена») папка удаляется, в журнал админки — `restore_likes`.
- Лимиты: файл ≤ `TG_FILE_MAX` (так отдаёт getFile Bot API), распакованная база ≤ `DB_MAX`.
"""
from __future__ import annotations

import logging
import secrets
import shutil
import sqlite3
import tempfile
import time
import zipfile
import zlib
from pathlib import Path

from aiogram import F, Router
from aiogram.filters import Command, CommandObject
from aiogram.types import CallbackQuery, Message

from .. import sync
from ..admin import users as admin_users
from .emoji import h
from .ui import Btn, Screen

router = Router()
log = logging.getLogger("sonar.restore")

TG_FILE_MAX = 20 * 1024 * 1024    # лимит getFile у Bot API
DB_MAX = 300 * 1024 * 1024        # распакованная база
PENDING_S = 15 * 60               # сколько копия ждёт кнопку
DB_NAME = "sonar.db"
SQLITE_MAGIC = b"SQLite format 3\x00"
CHUNK = 1024 * 1024

# токен → (tg_id владельца, id пользователя Sonar, путь к копии, папка, когда создано по monotonic)
_pending: dict[str, tuple[int, str, Path, Path, float]] = {}


class RestoreError(Exception):
    """Понятная причина, которую показываем владельцу как есть."""


# ---- чистые функции ----

def extract_db(src: Path | str, dest: Path | str) -> Path:
    """Копия базы из присланного файла → `dest/sonar.db`. Берётся только член zip с именем ровно `sonar.db` (без путей);
    голый sqlite-файл принимается по первым байтам. Размер проверяется до чтения и по факту записи."""
    src, dest = Path(src), Path(dest)
    out = dest / DB_NAME
    if zipfile.is_zipfile(src):
        try:
            with zipfile.ZipFile(src) as zf:
                info = next((i for i in zf.infolist() if i.filename == DB_NAME), None)
                if info is None:
                    raise RestoreError(f"В архиве нет файла {DB_NAME} (нужен ежедневный бэкап базы).")
                if info.file_size > DB_MAX:
                    raise RestoreError(f"{DB_NAME} в архиве слишком большой: {info.file_size // 1024 // 1024} МБ, "
                                       f"можно до {DB_MAX // 1024 // 1024}.")
                written = 0
                with zf.open(info) as r, open(out, "wb") as w:
                    while chunk := r.read(CHUNK):
                        written += len(chunk)
                        if written > DB_MAX:
                            raise RestoreError("Распаковка вышла за лимит размера базы.")
                        w.write(chunk)
        except (zipfile.BadZipFile, zlib.error, EOFError, OSError) as e:
            raise RestoreError(f"Архив не читается: {e}") from e
        return out
    with open(src, "rb") as f:
        head = f.read(len(SQLITE_MAGIC))
    if head != SQLITE_MAGIC:
        raise RestoreError("Это не zip и не база SQLite. Пришли архив бэкапа с sonar.db внутри.")
    if src.stat().st_size > DB_MAX:
        raise RestoreError(f"База слишком большая: можно до {DB_MAX // 1024 // 1024} МБ.")
    if src.resolve() != out.resolve():
        shutil.copyfile(src, out)
    return out


def _open_ro(db_path: Path | str) -> sqlite3.Connection:
    con = sqlite3.connect(f"file:{Path(db_path).as_posix()}?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    return con


def find_user(con: sqlite3.Connection, username: str):
    return con.execute("SELECT id, username FROM users WHERE username = ? COLLATE NOCASE",
                       (username.strip().lstrip("@"),)).fetchone()


def preview(con: sqlite3.Connection, username: str, db_path: Path | str) -> dict | str:
    """Что вернётся из копии. → `{user_id, username, backup, live_now, restore, keep}` или текст ошибки."""
    user = find_user(con, username)
    if user is None:
        return f"Нет пользователя @{username.strip().lstrip('@')}"
    try:
        src = _open_ro(db_path)
        try:
            out = sync.restore_likes(con, user["id"], src, apply=False)
        finally:
            src.close()
    except ValueError as e:
        return f"@{user['username']}: {e}"
    except sqlite3.DatabaseError as e:
        return f"Копия базы не читается: {e}"
    return {"user_id": user["id"], "username": user["username"], **out}


def apply(con: sqlite3.Connection, user_id: str, db_path: Path | str) -> dict:
    """Записать пропавшие лайки обратно и оставить строку в журнале админки. → то же, что `sync.restore_likes`."""
    src = _open_ro(db_path)
    try:
        out = sync.restore_likes(con, user_id, src, apply=True)
    finally:
        src.close()
    admin_users.audit(con, "bot", "restore_likes", user_id, restored=out["restore"], keep=out["keep"])
    return out


def sweep(now: float | None = None) -> None:
    """Убрать просроченные ожидающие восстановления вместе с папками."""
    now = time.monotonic() if now is None else now
    for token in [t for t, e in _pending.items() if now - e[4] > PENDING_S]:
        _drop(token)


def _drop(token: str) -> None:
    entry = _pending.pop(token, None)
    if entry:
        shutil.rmtree(entry[3], ignore_errors=True)


async def download(msg: Message, dest: Path) -> None:
    """Скачать присланный документ в `dest` (в тестах подменяется)."""
    await msg.bot.download(msg.document, destination=dest)


# ---- хендлеры ----

def _text(html: str, kb: list[list[Btn]] | None = None) -> Screen:
    return Screen(html=html, kb=kb or [])


@router.message(Command("restore_likes"), F.document, F.chat.type == "private")
async def cmd_restore_likes(msg: Message, command: CommandObject, ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    sweep()
    chat = msg.chat.id
    username = (command.args or "").strip().lstrip("@")
    if not username or " " in username:
        return await ctx.shower.send(chat, _text(
            "Пришли zip бэкапа с подписью <code>/restore_likes ник</code>."))
    con = ctx.accounts.con
    if find_user(con, username) is None:
        return await ctx.shower.send(chat, _text(f"Нет пользователя @{h(username)}"))
    doc = msg.document
    if (doc.file_size or 0) > TG_FILE_MAX:
        return await ctx.shower.send(chat, _text(
            f"Файл больше {TG_FILE_MAX // 1024 // 1024} МБ — бот такой не скачает."))
    tmp = Path(tempfile.mkdtemp(prefix="sonar-restore-"))
    keep = False
    try:
        upload = tmp / "upload.bin"
        try:
            await download(msg, upload)
            db = extract_db(upload, tmp)
        except RestoreError as e:
            return await ctx.shower.send(chat, _text(h(str(e))))
        except Exception as e:
            log.warning("restore_likes: не скачали файл: %s", e)
            return await ctx.shower.send(chat, _text(f"Не вышло скачать файл: {h(str(e))}"))
        finally:
            upload.unlink(missing_ok=True)
        res = preview(con, username, db)
        if isinstance(res, str):
            return await ctx.shower.send(chat, _text(h(res)))
        who = f"@{h(res['username'])}"
        text = f"{who}: в бэкапе {res['backup']} лайков, сейчас {res['live_now']}. " \
               f"Вернётся {res['restore']}, уже на месте {res['keep']}."
        if res["restore"] == 0:
            return await ctx.shower.send(chat, _text(text + " Возвращать нечего."))
        token = secrets.token_urlsafe(8)
        _pending[token] = (msg.from_user.id, res["user_id"], db, tmp, time.monotonic())
        keep = True
        kb = [[Btn(f"Восстановить {res['restore']}", "success", f"rl:ok:{token}", style="success"),
               Btn("Отмена", None, f"rl:no:{token}")]]
        await ctx.shower.send(chat, _text(text, kb))
    finally:
        if not keep:
            shutil.rmtree(tmp, ignore_errors=True)


@router.callback_query(F.data.startswith("rl:"))
async def restore_button(q: CallbackQuery, ctx):
    if not ctx.is_owner(q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    sweep()
    parts = (q.data or "").split(":")
    token = parts[2] if len(parts) == 3 else ""
    entry = _pending.get(token)
    if parts[1:2] not in (["ok"], ["no"]) or entry is None or entry[0] != q.from_user.id:
        await q.answer()
        return await ctx.shower.edit(q.message, _text("Устарело, пришли файл заново."))
    # До первого await — только синхронные шаги: двойное нажатие не применит дважды.
    del _pending[token]
    _, user_id, db, tmp, _t = entry
    await q.answer()
    try:
        if parts[1] == "no":
            return await ctx.shower.edit(q.message, _text("Отменено."))
        con = ctx.accounts.con
        row = con.execute("SELECT username FROM users WHERE id = ?", (user_id,)).fetchone()
        who = f"@{h(row['username'])}" if row else h(user_id)
        try:
            out = apply(con, user_id, db)
        except (ValueError, sqlite3.DatabaseError) as e:
            return await ctx.shower.edit(q.message, _text(f"Не вышло: {h(str(e))}"))
        await ctx.shower.edit(q.message, _text(
            f"Вернул {out['restore']} лайков {who}. ПК и iPhone получат их при следующем обмене."))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
