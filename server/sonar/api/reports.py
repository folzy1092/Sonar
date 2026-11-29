"""«Отправить лог» из приложения (API.md «Отчёты об ошибках»): `POST /reports` — журнал ошибок пересылает владельцу бот.

Раньше приложение слало лог само, прямо в `api.telegram.org`; у кого Telegram закрыт (провайдер, VPN, антивирус),
лог оставался файлом в «Загрузках». Сервер Sonar доступен там же, где работает само приложение. Вход не нужен:
сбой бывает и до входа. Защита — предел размера и частоты с одного адреса. Сам лог сервер не хранит.
"""
from __future__ import annotations

import logging

from fastapi import APIRouter, Request

from ..accounts import RateLimit
from ..sessions import by_token
from .deps import bearer, client_ip
from .errors import ApiError

router = APIRouter()
log = logging.getLogger("sonar.reports")

LOG_MAX = 512 * 1024          # текст журнала, байт
BODY_MAX = LOG_MAX + 16 * 1024
CAPTION_MAX = 1000
NAME_MAX = 80
# с одного адреса — 5 отчётов в час: плашка после сбоя одна на запуск, чаще шлёт только сломанный клиент
_limit = RateLimit(limit=5, window_s=3600)


def _name(raw) -> str:
    """Имя файла: только безопасные знаки, всегда `.log`."""
    base = "".join(c for c in str(raw or "") if c.isalnum() or c in "-_.")[:NAME_MAX].strip(".")
    return base if base.endswith(".log") and len(base) > 4 else "sonar.log"


@router.post("/reports", status_code=204)
async def post_report(request: Request):
    if int(request.headers.get("content-length") or 0) > BODY_MAX:
        raise ApiError(413, "too_large", "Журнал больше 512 КБ")
    ip = client_ip(request)
    if _limit.blocked(ip):
        raise ApiError(429, "too_many", "Слишком много отчётов, попробуй через час")
    try:
        body = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    text = body.get("log") if isinstance(body, dict) else None
    if not isinstance(text, str) or not text.strip():
        raise ApiError(400, "bad_log", "Нужно поле log — текст журнала")
    data = text.encode("utf-8")
    if len(data) > LOG_MAX:
        raise ApiError(413, "too_large", "Журнал больше 512 КБ")
    send = getattr(request.app.state, "on_report", None)
    if send is None:
        raise ApiError(503, "no_bot", "Бот сейчас не работает — отчёт не переслать")
    caption = str(body.get("caption") or "")[:CAPTION_MAX]
    # кто прислал — из сессии, если она есть (в подписи логин виднее, чем id устройства)
    token = bearer(request)
    who = by_token(request.app.state.con, token) if token else None
    if who is not None:
        row = request.app.state.con.execute("SELECT login FROM users WHERE id = ?", (who.user_id,)).fetchone()
        if row:
            caption = (f"{caption}\nАккаунт: {row['login']}")[:CAPTION_MAX]
    _limit.hit(ip)
    try:
        await send(caption, _name(body.get("name")), data)
    except Exception as e:  # noqa: BLE001 — Telegram не принял: клиент отправит другим путём
        log.warning("отчёт не переслан: %s", e)
        raise ApiError(502, "not_sent", "Не получилось переслать отчёт") from None
