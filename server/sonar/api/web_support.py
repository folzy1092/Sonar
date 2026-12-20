"""Сайт: вкладка «Поддержка» кабинета (WEB_ACCOUNT Э6, API.md «Сайт: поддержка»).

Обращения с сайта и из бота лежат в одних таблицах (`support_store.py`): человек видит и те и другие, владелец отвечает
из темы в лог-группе. Здесь — HTTP: список и карточка, новое обращение и сообщение, загрузка вложений по одному файлу
(Cloudflare режет тело запроса на 100 МБ — пять файлов одним запросом не пролезут) и отдача файлов. Telegram зовём после
записи в базу и только через `app.state.support` (нет бота — остаётся база); ошибка Telegram обращение не роняет.
Отправка в Telegram идёт в фоне, после ответа: пять файлов по 50 МБ грузятся минутами, а Cloudflare обрывает запрос на
100 с — человек видел бы 524 при уже созданном обращении и слал его второй раз.
"""
from __future__ import annotations

import logging
import os
from collections.abc import Awaitable, Callable
from contextlib import contextmanager
from urllib.parse import quote

from fastapi import APIRouter, BackgroundTasks, Depends, Request
from fastapi.responses import FileResponse

from .. import bans, log_codes, support_store
from ..sessions import Session
from ..support_store import SupportError
from .auth import body
from .deps import Limiter
from .errors import ApiError
from .web import same_origin, web_session
from .web_account import _parse_cursor, _parse_limit

router = APIRouter(prefix="/web", dependencies=[Depends(same_origin)])
files_router = APIRouter()           # ссылка для владельца в теме: без сессии, секрет — в самом адресе
log = logging.getLogger("sonar.support")

# на аккаунт в час: обращения, сообщения, загрузки файлов
TICKETS_PER_HOUR = 10
MESSAGES_PER_HOUR = 60
UPLOADS_PER_HOUR = 30
WINDOW_S = 3600
BODY_OVERHEAD = 1024 * 1024          # границы multipart и заголовки части сверх самого файла


def make_limits() -> dict[str, Limiter]:
    """Счётчики по аккаунту; свои на каждое приложение (`api.install` кладёт их в `app.state`)."""
    return {"tickets": Limiter(limit=TICKETS_PER_HOUR, window_s=WINDOW_S),
            "messages": Limiter(limit=MESSAGES_PER_HOUR, window_s=WINDOW_S),
            "uploads": Limiter(limit=UPLOADS_PER_HOUR, window_s=WINDOW_S)}


def _take(request: Request, name: str, s: Session) -> None:
    if not request.app.state.support_limits[name].take(s.user_id):
        raise ApiError(429, "too_many", "Слишком много обращений за час — попробуй позже", headers={"Retry-After": str(WINDOW_S)})


@contextmanager
def _api_errors():
    try:
        yield
    except SupportError as err:
        raise ApiError(err.status, err.code, err.message) from None


def _tg_id(request: Request, s: Session) -> int | None:
    user = request.app.state.accounts.by_id(s.user_id)
    return user.tg_id if user else None


def _own(request: Request, s: Session, tid: str):
    t = support_store.own_ticket(request.app.state.con, s.user_id, _tg_id(request, s), tid)
    if t is None:
        raise ApiError(404, "not_found", "Обращение не найдено")
    return t


def _text(data: dict) -> str:
    v = data.get("text")
    text = v.strip() if isinstance(v, str) else ""
    if not 1 <= len(text) <= support_store.TEXT_MAX:
        raise ApiError(422, "bad_text", f"Текст — от 1 до {support_store.TEXT_MAX} знаков")
    return text


def _file_ids(data: dict) -> list[str]:
    v = data.get("files")
    if v is None:
        return []
    if not isinstance(v, list) or len(v) > support_store.MAX_FILES or not all(isinstance(i, str) and 0 < len(i) <= 64 for i in v):
        raise ApiError(422, "files_invalid", f"files — до {support_store.MAX_FILES} id загруженных файлов")
    return v


def _choice(data: dict, key: str, allowed: tuple[str, ...]) -> str:
    v = data.get(key)
    if v not in allowed:
        raise ApiError(422, f"bad_{key}", f"{key} — одно из: {', '.join(allowed)}")
    return v


async def _run_notify(support: object, action: Callable[[object], Awaitable[None]]) -> None:
    """Сообщить владельцу в Telegram. Обращение уже в базе: любая ошибка бота — в журнал, не молча."""
    try:
        await action(support)
    except Exception:  # noqa: BLE001 — Telegram может упасть как угодно, API из-за него не падает
        log.exception("обращение с сайта не дошло до Telegram")


def _notify_later(request: Request, action: Callable[[object], Awaitable[None]]) -> None:
    """Поставить отправку в Telegram в фон: ответ клиенту уходит раньше, чем начнётся загрузка файлов."""
    support = getattr(request.app.state, "support", None)
    if support is not None:
        # Внутренний ответ FastAPI ещё проходит через несколько потоковых middleware.
        # Отправку запускает внешний ответ в install_access_log.
        request.state.support_notification = BackgroundTasks()
        request.state.support_notification.add_task(_run_notify, support, action)


def _content_length(request: Request) -> int:
    try:
        return int(request.headers.get("content-length") or 0)
    except ValueError:
        raise ApiError(400, "bad_request", "Некорректный Content-Length") from None


@router.post("/support/uploads", status_code=201)
async def upload(request: Request, s: Session = Depends(web_session)):
    """Один файл (поле `file`, multipart) → `{id, name, size, mime}`. Прикрепляется при создании обращения или сообщения."""
    st = request.app.state
    if _content_length(request) > support_store.MAX_FILE_BYTES + BODY_OVERHEAD:
        raise ApiError(413, "file_too_big", f"Файл больше {support_store.MAX_FILE_BYTES // (1024 * 1024)} МБ")
    _take(request, "uploads", s)
    with _api_errors():
        row = await support_store.receive_upload(st.con, st.settings.data_dir, s.user_id, request.stream(),
                                                 request.headers.get("content-type", ""), st.settings.support_files_max_bytes)
    return support_store.file_json(row)


@router.get("/support/tickets")
async def tickets(request: Request, before: str | None = None, limit: str | None = None, s: Session = Depends(web_session)):
    """Свои обращения (с сайта и из бота) страницами, новые первыми; курсор — `next_before` из прошлого ответа."""
    n, cursor = _parse_limit(limit), _parse_cursor(before)
    items, next_before = support_store.list_tickets(request.app.state.con, s.user_id, _tg_id(request, s), cursor, n)
    return {"items": items, "next_before": next_before}


@router.get("/support/tickets/{tid}")
async def ticket(tid: str, request: Request, before: str | None = None, s: Session = Depends(web_session)):
    cursor = None
    if before is not None:
        at, _, message_id = before.partition(":")
        if not (at.isascii() and at.isdecimal() and message_id.isascii() and message_id.isdecimal()
                and len(at) <= 18 and len(message_id) <= 18):
            raise ApiError(422, "bad_cursor", "Неверный курсор сообщения")
        cursor = (int(at), int(message_id))
    return support_store.ticket_card(request.app.state.con, _own(request, s, tid), cursor)


def _check_log_code(request: Request, data: dict, user_id: str) -> str | None:
    """Код принимаем, только если журнал прислал этот же аккаунт; чужой отвечает так же, как неизвестный, —
    по ответу не угадать, какие коды существуют."""
    raw = data.get("log_code")
    if raw is None or raw == "":
        return None
    row = log_codes.lookup(request.app.state.con, raw)
    if row is None or row["user_id"] != user_id:
        raise ApiError(422, "log_code_unknown", "Такого кода журнала нет или он устарел — пришли журнал заново")
    return row["code"]


def _is_blocked(request: Request, user_id: str, tg_id: int | None) -> bool:
    """Блок по привязанному Telegram и по всем Telegram из прошлых обращений аккаунта: отвязка блок не снимает."""
    con = request.app.state.con
    past = con.execute("SELECT DISTINCT tg_id FROM tickets WHERE user_id = ? AND tg_id IS NOT NULL", (user_id,)).fetchall()
    ids = {r["tg_id"] for r in past} | ({tg_id} if tg_id is not None else set())
    return any(bans.report_block_of(con, i) is not None for i in ids)


def _check_new(request: Request, data: dict, user_id: str, tg_id: int | None) -> dict:
    """Поля нового обращения по правилам Э6; всё, что не так, — 422, блок обращений — 403."""
    kind = _choice(data, "kind", support_store.KINDS)
    topic = _choice(data, "topic", support_store.TOPICS) if kind == "support" else None
    platform, text, ids = _choice(data, "platform", support_store.PLATFORMS), _text(data), _file_ids(data)
    if kind == "idea" and (ids or data.get("log_code")):
        raise ApiError(422, "idea_text_only", "У идеи — только текст")
    if _is_blocked(request, user_id, tg_id):
        raise ApiError(403, "support_blocked", "Обращения с этого аккаунта отключены")
    return {"kind": kind, "topic": topic, "platform": platform, "text": text, "file_ids": ids,
            "log_code": _check_log_code(request, data, user_id)}


@router.post("/support/tickets", status_code=201)
async def create_ticket(request: Request, s: Session = Depends(web_session)):
    st = request.app.state
    data, tg_id = await body(request), _tg_id(request, s)
    fields = _check_new(request, data, s.user_id, tg_id)
    _take(request, "tickets", s)
    with _api_errors():
        t, files = support_store.create_ticket(st.con, user_id=s.user_id, tg_id=tg_id, **fields)
    user, code_row = st.accounts.by_id(s.user_id), log_codes.lookup(st.con, t["log_code"])
    _notify_later(request, lambda sup: sup.create_web(user, t, fields["text"], files, code_row))
    return {"id": t["id"]}


@router.post("/support/tickets/{tid}/messages", status_code=201)
async def add_message(tid: str, request: Request, s: Session = Depends(web_session)):
    st = request.app.state
    t, data = _own(request, s, tid), await body(request)
    text, ids = _text(data), _file_ids(data)
    _take(request, "messages", s)
    with _api_errors():
        files = support_store.add_message(st.con, t, s.user_id, text, ids)
    user = st.accounts.by_id(s.user_id)
    _notify_later(request, lambda sup: sup.post_web(user, t, text, files))
    return {"ok": True}


def _download(row) -> FileResponse:
    """Файл вложением и с `nosniff`: браузер не должен ни открыть его как страницу, ни угадать другой тип."""
    if row is None or not os.path.isfile(row["path"]):
        raise ApiError(404, "not_found", "Файл не найден или срок хранения вышел")
    disposition = f"attachment; filename*=UTF-8''{quote(row['name'], safe='')}"
    return FileResponse(row["path"], media_type=row["mime"],
                        headers={"Content-Disposition": disposition, "X-Content-Type-Options": "nosniff",
                                 "Cache-Control": "private, no-store"})


@router.get("/support/files/{file_id}")
async def own_file(file_id: str, request: Request, s: Session = Depends(web_session)):
    """Своё вложение — автору, по веб-сессии."""
    return _download(support_store.file_of_user(request.app.state.con, s.user_id, file_id))


@files_router.get("/support/files/{token}")
async def file_by_link(token: str, request: Request):
    """Ссылка для владельца в теме поддержки (файлы крупнее 50 МБ в Telegram не уходят): без сессии, живёт 30 дней."""
    return _download(support_store.file_by_token(request.app.state.con, token))
