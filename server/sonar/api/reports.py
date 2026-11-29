"""«Отправить лог» из приложения (API.md «Отчёты об ошибках»): `POST /reports` — журнал ошибок пересылает владельцу бот.

Раньше приложение слало лог само, прямо в `api.telegram.org`; у кого Telegram закрыт (провайдер, VPN, антивирус),
лог оставался файлом в «Загрузках». Сервер Sonar доступен там же, где работает само приложение. Вход не нужен:
сбой бывает и до входа. Защита — предел размера (тело читаем по кускам, длине из заголовка не верим), частоты с одного
адреса и общий потолок на все адреса. Сам лог сервер не хранит.
"""
from __future__ import annotations

import asyncio
import json
import logging

from fastapi import APIRouter, Request

from ..sessions import by_token
from .deps import Limiter, bearer, client_ip
from .errors import ApiError

router = APIRouter()
log = logging.getLogger("sonar.reports")

LOG_MAX = 512 * 1024          # текст журнала, байт
# тело — JSON: «\» и кавычки журнала удваиваются, управляющие знаки идут как \uXXXX — запас в размер журнала
BODY_MAX = LOG_MAX * 2
CAPTION_MAX = 1000
NAME_MAX = 80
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
    base = "".join(c for c in str(raw or "") if c.isalnum() or c in "-_.")[:NAME_MAX].strip(".")
    return base if base.endswith(".log") and len(base) > 4 else "sonar.log"


async def _body(request: Request) -> bytes:
    """Тело не длиннее `BODY_MAX`: заголовка длины может не быть (chunked), поэтому считаем сами и бросаем читать."""
    if int(request.headers.get("content-length") or 0) > BODY_MAX:
        raise ApiError(413, "too_large", "Журнал больше 512 КБ")
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > BODY_MAX:
            raise ApiError(413, "too_large", "Журнал больше 512 КБ")
    return bytes(raw)


def _caption(request: Request, raw, ip: str) -> str:
    """Подпись: первой строкой — кто прислал по данным сервера (логин из сессии или адрес), потом текст приложения.
    Своей строке верим, приложению — нет: «Аккаунт: …» в его тексте ничего не значит."""
    token = bearer(request)
    who = by_token(request.app.state.con, token) if token else None
    row = (request.app.state.con.execute("SELECT login FROM users WHERE id = ?", (who.user_id,)).fetchone()
           if who is not None else None)
    head = f"Аккаунт: {row['login']} · {ip}" if row else f"Без входа · {ip}"
    return f"{head}\n{str(raw or '')}"[:CAPTION_MAX].rstrip()


@router.post("/reports", status_code=204)
async def post_report(request: Request):
    ip = client_ip(request)
    if _limit.blocked(ip):          # дешёвый отсев до чтения тела; считаем — ниже
        raise _too_many()
    try:
        body = json.loads(await _body(request))
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    text = body.get("log") if isinstance(body, dict) else None
    if not isinstance(text, str) or not text.strip():
        raise ApiError(400, "bad_log", "Нужно поле log — текст журнала")
    data = text.encode("utf-8", "replace")
    if len(data) > LOG_MAX:
        raise ApiError(413, "too_large", "Журнал больше 512 КБ")
    send = getattr(request.app.state, "on_report", None)
    if send is None:
        raise ApiError(503, "no_bot", "Бот сейчас не работает — отчёт не переслать")
    caption = _caption(request, body.get("caption"), ip)
    # Проверка и учёт — подряд, без await между ними: иначе пачка одновременных запросов вся проходит проверку
    # раньше, чем первый из них посчитан.
    if _limit.blocked(ip) or not _total.take("all"):
        raise _too_many()
    _limit.take(ip)
    try:
        await asyncio.wait_for(send(caption, _name(body.get("name")), data), SEND_TIMEOUT_S)
    except Exception as e:  # noqa: BLE001 — Telegram не принял или молчит: клиент отправит другим путём
        log.warning("отчёт не переслан: %s", e or type(e).__name__)
        raise ApiError(502, "not_sent", "Не получилось переслать отчёт") from None
