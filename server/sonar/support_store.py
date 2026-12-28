"""Обращения в поддержку: база и файлы без Telegram (docs/WEB_ACCOUNT.md Э6).

Одно хранилище, два входа: бот (`bot/support.py`) и кабинет сайта (`api/web_support.py`) пишут в одни и те же `tickets` и
`support_messages`. Здесь — всё, что не требует Telegram: список и карточка обращений, создание, новое сообщение,
вложения с сайта и их чистка. Ошибки — `SupportError(status, code, message)`: роутер превращает её в `ApiError`
(импортировать `api.errors` отсюда нельзя — `accounts.py` зовёт нас при удалении аккаунта, а `api` сам импортирует `accounts`).

Вложения: картинки и видео, до 100 МБ на файл (Cloudflare на бесплатном тарифе режет тело запроса на 100 МБ), до 5 на
обращение. Файл лежит в `data_dir/support_files/<id><расширение>` — имени пользователя на диске нет. Живёт 30 дней,
неприкреплённая загрузка — сутки. Общий размер папки ограничен настройкой `support_files_max_bytes`.
"""
from __future__ import annotations

import json
import re
import secrets
import sqlite3
import time
from collections.abc import AsyncIterator
from pathlib import Path

try:                                    # python-multipart ≥ 0.0.13 зовётся python_multipart, старый — multipart
    from python_multipart.multipart import MultipartParseError, MultipartParser, parse_options_header
except ImportError:                     # pragma: no cover
    from multipart.multipart import MultipartParseError, MultipartParser, parse_options_header

from .db import now_ms, tx

KINDS = ("support", "bug", "idea")
TOPICS = ("error", "payment", "account", "question")
PLATFORMS = ("windows", "ios", "android", "web", "macos")
TEXT_MAX = 4000
PREVIEW_MAX = 120
MAX_FILES = 5
MAX_FILE_BYTES = 100 * 1024 * 1024      # предел Cloudflare на тело запроса; читаем по кускам и обрываем на нём
DAY_MS = 86_400_000
FILE_TTL_MS = 30 * DAY_MS
ORPHAN_TTL_MS = DAY_MS                  # загрузка, которую так и не прикрепили к обращению
PRUNE_EVERY_S = 3600
NAME_MAX = 120
MESSAGES_MAX = 500
FOLDER = "support_files"
# расширение → тип. И то и другое проверяем: имя и заявленный тип легко подделать по отдельности
# Список расширений повторён на сайте: `site/src/lib/account-support.ts` MEDIA_EXTENSIONS — **менять в обоих местах**.
EXT_MIME = {"jpg": "image/jpeg", "jpeg": "image/jpeg", "png": "image/png", "webp": "image/webp", "gif": "image/gif",
            "heic": "image/heic", "mp4": "video/mp4", "mov": "video/quicktime", "webm": "video/webm",
            "m4v": "video/x-m4v"}
_last_prune = 0.0


class SupportError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(code)
        self.status, self.code, self.message = status, code, message


def folder(data_dir: Path) -> Path:
    return data_dir / FOLDER


# ---- вложения: приём ----

def used_bytes(con: sqlite3.Connection) -> int:
    return con.execute("SELECT COALESCE(SUM(size), 0) FROM support_files").fetchone()[0]


def clean_name(raw: str) -> str:
    """Имя для показа (на диск оно не попадает): без пути и управляющих знаков."""
    base = re.split(r"[\\/]", raw)[-1]
    return "".join(c for c in base if c.isprintable()).strip()[:NAME_MAX] or "file"


def _bad_type() -> SupportError:
    return SupportError(415, "bad_file_type", "Можно только картинки и видео: jpg, png, webp, gif, heic, mp4, mov, webm, m4v")


def check_type(name: str, mime: str) -> str:
    """Расширение — из белого списка, заявленный тип — image/* или video/* того же рода. → расширение."""
    ext = name.rsplit(".", 1)[-1].lower() if "." in name else ""
    if ext not in EXT_MIME:
        raise _bad_type()
    if mime in ("", "application/octet-stream"):   # Windows шлёт .heic без типа; храним тип по расширению
        return ext
    kind = mime.split("/", 1)[0] if "/" in mime else ""
    if kind not in ("image", "video") or kind != EXT_MIME[ext].split("/", 1)[0]:
        raise _bad_type()
    return ext


class _Receiver:
    """Приёмник одного файла из multipart: пишет на диск по мере прихода кусков и обрывает приём на пределе.
    Берётся первая часть с именем `file` и именем файла, остальные части игнорируются."""

    def __init__(self, target: Path, file_id: str, limit: int, room: int):
        self.target, self.file_id, self.limit, self.room = target, file_id, limit, room
        self.size, self.name, self.mime, self.path, self.done = 0, "", "", None, False
        self._out = None
        self._headers: dict[bytes, bytes] = {}
        self._field = self._value = b""
        self._skip = True

    def callbacks(self) -> dict:
        return {"on_part_begin": self.on_part_begin, "on_header_field": self.on_header_field,
                "on_header_value": self.on_header_value, "on_header_end": self.on_header_end,
                "on_headers_finished": self.on_headers_finished, "on_part_data": self.on_part_data,
                "on_part_end": self.on_part_end}

    def on_part_begin(self) -> None:
        self._headers, self._field, self._value, self._skip = {}, b"", b"", True

    def on_header_field(self, data: bytes, start: int, end: int) -> None:
        self._field += data[start:end]

    def on_header_value(self, data: bytes, start: int, end: int) -> None:
        self._value += data[start:end]

    def on_header_end(self) -> None:
        self._headers[self._field.lower()] = self._value
        self._field = self._value = b""

    def on_headers_finished(self) -> None:
        _, opts = parse_options_header(self._headers.get(b"content-disposition", b""))
        if self.done or opts.get(b"name") != b"file" or b"filename" not in opts:
            return
        self.name = clean_name(opts[b"filename"].decode("utf-8", "replace"))
        self.mime = self._headers.get(b"content-type", b"").decode("latin-1").split(";")[0].strip().lower()
        ext = check_type(self.name, self.mime)
        self.path = self.target / f"{self.file_id}.{ext}"
        self.target.mkdir(parents=True, exist_ok=True)
        self._out = self.path.open("wb")
        self._skip = False

    def on_part_data(self, data: bytes, start: int, end: int) -> None:
        if self._skip:
            return
        self.size += end - start
        if self.size > self.limit:
            raise SupportError(413, "file_too_big", f"Файл больше {self.limit // (1024 * 1024)} МБ")
        if self.size > self.room:
            raise SupportError(507, "storage_full", "На сервере закончилось место для вложений — напиши текстом")
        self._out.write(data[start:end])

    def on_part_end(self) -> None:
        if not self._skip:
            self._out.close()
            self._out, self._skip, self.done = None, True, True

    def discard(self) -> None:
        if self._out is not None:
            self._out.close()
            self._out = None
        if self.path is not None:
            self.path.unlink(missing_ok=True)


async def receive_upload(con: sqlite3.Connection, data_dir: Path, user_id: str, chunks: AsyncIterator[bytes],
                         content_type: str, cap: int, now: int | None = None) -> sqlite3.Row:
    """Принять один файл из тела `multipart/form-data` (куски — `request.stream()`), записать на диск и в `support_files`.
    `cap` — общий предел папки, байт. SupportError: 400 / 413 `file_too_big` / 415 `bad_file_type` / 507 `storage_full`."""
    now = now if now is not None else now_ms()
    maybe_prune(con, now)
    _, opts = parse_options_header(content_type.encode("latin-1", "replace"))
    boundary = opts.get(b"boundary")
    if not boundary:
        raise SupportError(400, "bad_request", "Нужен multipart/form-data с полем file")
    file_id = secrets.token_hex(8)
    rx = _Receiver(folder(data_dir), file_id, MAX_FILE_BYTES, cap - used_bytes(con))
    parser = MultipartParser(boundary, rx.callbacks())
    try:
        async for chunk in chunks:
            parser.write(chunk)
        parser.finalize()
        if not rx.done or rx.size == 0:
            raise SupportError(400, "bad_request", "Нужен непустой файл в поле file")
        return _save_file(con, user_id, rx, now)
    except MultipartParseError:
        rx.discard()
        raise SupportError(400, "bad_request", "Не получилось разобрать загрузку") from None
    except BaseException:
        rx.discard()
        raise


def _save_file(con: sqlite3.Connection, user_id: str, rx: _Receiver, now: int) -> sqlite3.Row:
    con.execute("INSERT INTO support_files (id, user_id, ticket_id, name, mime, size, path, token, created_at, expires_at)"
                " VALUES (?,?,?,?,?,?,?,?,?,?)",
                (rx.file_id, user_id, None, rx.name, EXT_MIME[rx.path.suffix[1:]], rx.size, str(rx.path),
                 secrets.token_urlsafe(24), now, now + FILE_TTL_MS))
    return con.execute("SELECT * FROM support_files WHERE id = ?", (rx.file_id,)).fetchone()


def file_json(r) -> dict:
    return {"id": r["id"], "name": r["name"], "size": r["size"], "mime": r["mime"]}


def files_of(con: sqlite3.Connection, ids: list[str]) -> list[sqlite3.Row]:
    """Строки вложений в порядке `ids`; уже стёртые чисткой пропускаются."""
    if not ids:
        return []
    rows = {r["id"]: r for r in con.execute(
        f"SELECT * FROM support_files WHERE id IN ({','.join('?' * len(ids))})", ids)}
    return [rows[i] for i in ids if i in rows]


def _claim_files(con: sqlite3.Connection, user_id: str, ids: list[str], ticket_id: str, now: int) -> list[sqlite3.Row]:
    """Прикрепить к обращению свои неприкреплённые живые загрузки (внутри транзакции). Иначе 422 `files_invalid`."""
    if len(ids) > MAX_FILES or len(set(ids)) != len(ids):
        raise SupportError(422, "files_invalid", f"Вложений не больше {MAX_FILES}")
    for fid in ids:
        n = con.execute("UPDATE support_files SET ticket_id = ? WHERE id = ? AND user_id = ? AND ticket_id IS NULL"
                        " AND expires_at > ?", (ticket_id, fid, user_id, now)).rowcount
        if n != 1:
            raise SupportError(422, "files_invalid", "Вложение не найдено — загрузи файл заново")
    return files_of(con, ids)


# ---- обращения ----

def _after(cursor: tuple[int, str | None] | None) -> tuple[str, list]:
    """Условие «строго после курсора» при порядке (created_at, id) по убыванию."""
    if cursor is None:
        return "", []
    at, tid = cursor
    if tid is None:
        return " AND t.created_at < ?", [at]
    return " AND (t.created_at < ? OR (t.created_at = ? AND t.id < ?))", [at, at, tid]


def _status(row) -> str:
    if row["status"] == "closed":
        return "closed"
    return "answered" if row["last_author"] == "admin" else "waiting"


def _preview(text: str | None) -> str:
    return " ".join((text or "").split())[:PREVIEW_MAX]


def _ticket_json(r) -> dict:
    return {"id": r["id"], "kind": r["kind"], "topic": r["topic"], "platform": r["platform"], "status": _status(r),
            "source": r["source"], "created_at": r["created_at"], "updated_at": r["last_at"] or r["created_at"],
            "preview": _preview(r["first_text"]), "last_message_id": r["last_message_id"]}


_SUMMARY = ("SELECT t.*,"
            " (SELECT id FROM support_messages WHERE ticket_id = t.id ORDER BY created_at DESC, id DESC LIMIT 1) AS last_message_id,"
            " (SELECT MAX(created_at) FROM support_messages WHERE ticket_id = t.id) AS last_at,"
            " (SELECT author FROM support_messages WHERE ticket_id = t.id ORDER BY created_at DESC, id DESC LIMIT 1) AS last_author,"
            " (SELECT text FROM support_messages WHERE ticket_id = t.id AND author = 'user' AND text IS NOT NULL"
            "  ORDER BY created_at, id LIMIT 1) AS first_text FROM tickets t")


def list_tickets(con: sqlite3.Connection, user_id: str, tg_id: int | None, cursor: tuple[int, str | None] | None,
                 limit: int) -> tuple[list[dict], str | None]:
    """Обращения аккаунта, новые первыми: свои (`user_id`) и из бота по Telegram ID привязанного аккаунта."""
    cond, args = _after(cursor)
    rows = con.execute(f"{_SUMMARY} WHERE (t.user_id = ? OR t.tg_id = ?){cond} ORDER BY t.created_at DESC, t.id DESC LIMIT ?",
                       [user_id, tg_id, *args, limit + 1]).fetchall()
    page = rows[:limit]
    more = f"{page[-1]['created_at']}:{page[-1]['id']}" if len(rows) > limit else None
    return [_ticket_json(r) for r in page], more


def own_ticket(con: sqlite3.Connection, user_id: str, tg_id: int | None, tid: str) -> sqlite3.Row | None:
    return con.execute(f"{_SUMMARY} WHERE t.id = ? AND (t.user_id = ? OR t.tg_id = ?)", (tid, user_id, tg_id)).fetchone()


def _message_json(con: sqlite3.Connection, m) -> dict:
    ids = json.loads(m["files"]) if m["files"] else []
    return {"id": m["id"], "author": m["author"], "text": m["text"], "created_at": m["created_at"],
            "files": [file_json(f) for f in files_of(con, ids)], "file_kind": m["file_kind"]}


def ticket_card(con: sqlite3.Connection, t, before: tuple[int, int] | None = None) -> dict:
    """Последние сообщения страницы в хронологическом порядке."""
    cond = " AND (created_at, id) < (?, ?)" if before else ""
    rows = con.execute(
        f"SELECT * FROM support_messages WHERE ticket_id = ?{cond} ORDER BY created_at DESC, id DESC LIMIT ?",
        (t["id"], *(before or ()), MESSAGES_MAX + 1),
    ).fetchall()
    msgs = rows[:MESSAGES_MAX]
    cursor = f"{msgs[-1]['created_at']}:{msgs[-1]['id']}" if len(rows) > MESSAGES_MAX else None
    return {**_ticket_json(t), "log_code": t["log_code"], "closed_at": t["closed_at"],
            "next_before": cursor, "messages": [_message_json(con, m) for m in reversed(msgs)]}


def create_ticket(con: sqlite3.Connection, *, user_id: str, tg_id: int | None, kind: str, topic: str | None,
                  platform: str, text: str, log_code: str | None, file_ids: list[str],
                  now: int | None = None) -> tuple[sqlite3.Row, list[sqlite3.Row]]:
    """Новое обращение с сайта и его первое сообщение — одной транзакцией. → (строка обращения, прикреплённые файлы)."""
    now = now if now is not None else now_ms()
    tid = secrets.token_hex(4)
    with tx(con):
        con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, topic_id, status, created_at, topic,"
                    " source, log_code) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    (tid, user_id, tg_id, kind, platform, None, "open", now, topic, "web", log_code))
        files = _claim_files(con, user_id, file_ids, tid, now)
        _add_message(con, tid, "user", text, files, now)
    return con.execute("SELECT * FROM tickets WHERE id = ?", (tid,)).fetchone(), files


def add_message(con: sqlite3.Connection, t, user_id: str, text: str, file_ids: list[str],
                now: int | None = None) -> list[sqlite3.Row]:
    """Сообщение автора в своё обращение. 409 `ticket_closed`, если оно закрыто. → прикреплённые файлы."""
    now = now if now is not None else now_ms()
    with tx(con):
        if con.execute("SELECT status FROM tickets WHERE id = ?", (t["id"],)).fetchone()["status"] == "closed":
            raise SupportError(409, "ticket_closed", "Обращение закрыто — открой новое")
        files = _claim_files(con, user_id, file_ids, t["id"], now)
        _add_message(con, t["id"], "user", text, files, now)
    return files


def _add_message(con: sqlite3.Connection, tid: str, author: str, text: str, files: list, now: int) -> None:
    con.execute("INSERT INTO support_messages (ticket_id, author, text, files, created_at) VALUES (?,?,?,?,?)",
                (tid, author, text, json.dumps([f["id"] for f in files]) if files else None, now))


# ---- вложения: отдача и чистка ----

def file_by_token(con: sqlite3.Connection, token: str, now: int | None = None) -> sqlite3.Row | None:
    """Файл по секрету из ссылки; истёкший — как будто его нет (чистка ленивая)."""
    return con.execute("SELECT * FROM support_files WHERE token = ? AND expires_at > ?",
                       (token, now if now is not None else now_ms())).fetchone()


def file_of_user(con: sqlite3.Connection, user_id: str, file_id: str, now: int | None = None) -> sqlite3.Row | None:
    return con.execute("SELECT * FROM support_files WHERE id = ? AND user_id = ? AND expires_at > ?",
                       (file_id, user_id, now if now is not None else now_ms())).fetchone()


def unlink_files(paths: list[str]) -> None:
    for p in paths:
        Path(p).unlink(missing_ok=True)


def take_user_files(con: sqlite3.Connection, user_id: str) -> list[str]:
    """Удалить строки вложений пользователя (внутри транзакции удаления аккаунта) → пути, которые надо стереть с диска
    после её завершения (`unlink_files`)."""
    paths = [r["path"] for r in con.execute("SELECT path FROM support_files WHERE user_id = ?", (user_id,))]
    con.execute("DELETE FROM support_files WHERE user_id = ?", (user_id,))
    return paths


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть вложения старше 30 дней и загрузки без обращения старше суток — и строки, и файлы."""
    now = now if now is not None else now_ms()
    where = "expires_at <= ? OR (ticket_id IS NULL AND created_at <= ?)"
    args = (now, now - ORPHAN_TTL_MS)
    with tx(con):
        paths = [r["path"] for r in con.execute(f"SELECT path FROM support_files WHERE {where}", args)]
        con.execute(f"DELETE FROM support_files WHERE {where}", args)
    unlink_files(paths)
    return len(paths)


def maybe_prune(con: sqlite3.Connection, now: int) -> None:
    """Раз в час, при загрузке (как `log_codes._maybe_prune`)."""
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con, now)
