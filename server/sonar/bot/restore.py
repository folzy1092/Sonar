"""Чтение локальных резервных копий и восстановление лайков с предварительным просмотром."""
from __future__ import annotations

import shutil
import sqlite3
import zipfile
import zlib
from pathlib import Path

from aiogram import F, Router
from aiogram.filters import Command
from aiogram.types import Message

from .. import sync
from ..admin import users as admin_users
from .ui import Screen

router = Router()

DB_MAX = 300 * 1024 * 1024        # распакованная база
DB_NAME = "sonar.db"
SQLITE_MAGIC = b"SQLite format 3\x00"
CHUNK = 1024 * 1024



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
    con = sqlite3.connect(f"{Path(db_path).resolve().as_uri()}?mode=ro", uri=True)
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
    admin_users.audit(con, "local-cli", "restore_likes", user_id, restored=out["restore"], keep=out["keep"])
    return out


@router.message(Command("restore_likes"), F.chat.type == "private")
async def cmd_restore_likes(msg: Message, ctx):
    if ctx.is_owner(msg.from_user.id):
        await ctx.shower.send(msg.chat.id, Screen(
            html="Лайки восстанавливаются локально на сервере. Инструкция — <code>docs/BACKUP_RESTORE.md</code>.", kb=[],
        ))
