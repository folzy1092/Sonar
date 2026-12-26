"""«Отправить лог» из приложения (API.md «Отчёты об ошибках»): `POST /reports` — журнал ошибок пересылает владельцу бот.

Раньше приложение слало лог само, прямо в `api.telegram.org`; у кого Telegram закрыт (провайдер, VPN, антивирус),
лог оставался файлом в «Загрузках». Сервер Sonar доступен там же, где работает само приложение. Вход не нужен:
сбой бывает и до входа. Защита — предел размера (тело читаем по кускам, длине из заголовка не верим), частоты с одного
адреса и общий потолок на все адреса. Сам лог сервер не хранит — только код `SN-XXXXX` (`log_codes.py`) и ссылку
на сообщение в лог-группе.
"""
from __future__ import annotations

import asyncio
import json
import logging

from fastapi import APIRouter, Request

from .. import log_codes
from ..db import now_ms
from ..report_fields import error_kind, private_field, report_text
from ..sessions import by_token
from .body_limit import REPORT_BODY_MAX as BODY_MAX, REPORT_LOG_MAX as LOG_MAX
from .deps import Limiter, bearer, client_ip
from .errors import ApiError

router = APIRouter()
log = logging.getLogger("sonar.reports")

CAPTION_MAX = 1000
NAME_MAX = 80
PLATFORM_MAX = 32
VERSION_MAX = 32
DEVICE_MAX = 64
# Приложение ждёт ответа 15 с и уходит на запасной путь; сервер сдаётся раньше, иначе отчёт придёт дважды.
SEND_TIMEOUT_S = 10
# с одного адреса — 5 отчётов в час: плашка после сбоя одна на запуск, чаще шлёт только сломанный клиент
_limit = Limiter(limit=5, window_s=3600)
# и на всех вместе: адресов у спамера может быть сколько угодно, а бот у владельца один
_total = Limiter(limit=40, window_s=3600)


def _too_many() -> ApiError:
    return ApiError(429, "too_many", "Слишком много отчётов, попробуй через час")


def _name(raw) -> str:
    """Имя файла: только безопасные знаки, всегда `.log`."""
    if not isinstance(raw, str) or "/" in raw or "\\" in raw or private_field(raw):
        return "sonar.log"
    base = "".join(c for c in raw if c.isalnum() or c in "-_.")[:NAME_MAX].strip(".")
    return base if base.endswith(".log") and len(base) > 4 else "sonar.log"


async def _body(request: Request) -> bytes:
    """Тело не длиннее `BODY_MAX`: заголовка длины может не быть (chunked), поэтому считаем сами и бросаем читать."""
    if int(request.headers.get("content-length") or 0) > BODY_MAX:
        raise ApiError(413, "too_large", "Превышен размер отчёта (до 2 МиБ текста)")
    raw = bytearray()
    async for chunk in request.stream():
        if len(raw) + len(chunk) > BODY_MAX:
            raise ApiError(413, "too_large", "Превышен размер отчёта (до 2 МиБ текста)")
        raw += chunk
    return bytes(raw)


def _clean(raw, limit: int) -> str | None:
    """Необязательное поле от приложения: только печатные знаки (переводов строк в подпись не пропускаем),
    не длиннее `limit`; не строка или пусто — None."""
    if not isinstance(raw, str) or private_field(raw):
        return None
    clean = "".join(c for c in raw if c.isprintable())[:limit].strip()
    return clean if clean and not private_field(clean) else None


def _who(request: Request):
    """Строка пользователя и сессия по токену; без входа (или забанен) — (None, None)."""
    token = bearer(request)
    session = by_token(request.app.state.con, token) if token else None
    row = (request.app.state.con.execute("SELECT id, username, display_name FROM users WHERE id = ?",
                                         (session.user_id,)).fetchone() if session is not None else None)
    return row, session


def _caption(code: str, user, device: str | None, platform: str | None, version: str | None, ip: str, raw) -> str:
    """Подпись: код первой строкой, потом кто прислал по данным сервера (ник и имя из сессии, без входа — устройство или
    адрес), платформа и версия, потом текст приложения. Своим строкам верим, приложению — нет: «Аккаунт: …» в его тексте
    ничего не значит, поэтому он идёт последним и режется первым."""
    head = [f"Код {code}",
            f"Аккаунт: @{user['username']} · {user['display_name']}" if user else f"Без аккаунта · {device or ip}"]
    app = " · ".join(x for x in (platform, version) if x)
    if app:
        head.append(app)
    head_text = "\n".join(head)
    details = report_text(raw) if isinstance(raw, str) else ""
    return f"{head_text}\n{details}"[:CAPTION_MAX].rstrip()


@router.post("/reports")
async def post_report(request: Request):
    ip = client_ip(request)
    if _limit.blocked(ip) or _total.blocked("all"):  # дешёвый отсев до чтения тела; считаем — ниже
        raise _too_many()
    try:
        body = json.loads(await _body(request))
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    text = body.get("log") if isinstance(body, dict) else None
    if not isinstance(text, str) or not text.strip():
        raise ApiError(400, "bad_log", "Нужно поле log — текст журнала")
    if len(text.encode("utf-8", "replace")) > LOG_MAX:
        raise ApiError(413, "too_large", "Превышен размер отчёта (до 2 МиБ текста)")
    send = getattr(request.app.state, "on_report", None)
    if send is None:
        raise ApiError(503, "no_bot", "Бот сейчас не работает — отчёт не переслать")
    user, session = _who(request)
    device = _clean(body.get("device_id"), DEVICE_MAX) or (_clean(session.device_id, DEVICE_MAX) if session else None)
    platform = _clean(body.get("platform"), PLATFORM_MAX) or (_clean(session.platform, PLATFORM_MAX) if session else None)
    version = _clean(body.get("version"), VERSION_MAX)
    # Проверка и учёт — подряд, без await между ними: иначе пачка одновременных запросов вся проходит проверку
    # раньше, чем первый из них посчитан.
    if _limit.blocked(ip) or not _total.take("all"):
        raise _too_many()
    _limit.take(ip)
    data = report_text(text).encode("utf-8", "replace")
    con = request.app.state.con
    now = now_ms()
    code = log_codes.issue(con, user["id"] if user else None, device, platform, version, now)
    caption = _caption(code, user, device, platform, version, ip, body.get("caption"))
    try:
        sent = await asyncio.wait_for(send(caption, _name(body.get("name")), data), SEND_TIMEOUT_S)
    except BaseException as e:  # noqa: BLE001 — не отправлено: код никому не отдан, строку убираем
        log_codes.discard(con, code)
        if not isinstance(e, Exception):
            raise                           # отмена запроса (клиент ушёл) — не глотаем
        # Telegram не принял или молчит: клиент отправит другим путём
        log.warning("отчёт не переслан: %s", error_kind(e))
        raise ApiError(502, "not_sent", "Не получилось переслать отчёт") from None
    if isinstance(sent, tuple) and len(sent) == 2 and all(isinstance(x, int) for x in sent):
        log_codes.attach_message(con, code, sent[0], sent[1])
    return {"code": code, "expires_at": now + log_codes.RETENTION_MS}
