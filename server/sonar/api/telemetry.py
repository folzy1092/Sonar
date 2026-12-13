"""`POST /api/telemetry/daily` — суточная обезличенная сводка Mix и сведения (RELEASE_1.0 §Д, API.md, `telemetry.py`).

Сессия нужна только против спама: user_id в базу не пишется, повтор дня с того же устройства сервер узнаёт по HMAC в памяти
процесса. Ошибка схемы — 422 с первым же неподошедшим полем."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response
from pydantic import ValidationError

from .. import telemetry
from ..events import Device
from .deps import Limiter, device
from .errors import ApiError

router = APIRouter()

# на аккаунт: сводка раз в сутки, остальное — повторы после сбоя сети
_limit = Limiter(limit=10, window_s=3600)


async def _body(request: Request) -> bytes:
    """Тело не длиннее `BODY_MAX`: заголовку длины не верим, считаем сами."""
    if int(request.headers.get("content-length") or 0) > telemetry.BODY_MAX:
        raise ApiError(413, "too_large", "Сводка больше 256 КБ")
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > telemetry.BODY_MAX:
            raise ApiError(413, "too_large", "Сводка больше 256 КБ")
    return bytes(raw)


def _invalid(e: ValidationError) -> ApiError:
    first = e.errors()[0] if e.errors() else {}
    where = ".".join(str(p) for p in first.get("loc", ()))
    return ApiError(422, "invalid_summary", f"{where}: {first.get('msg', 'не по контракту')}" if where else "Сводка не по контракту")


@router.post("/telemetry/daily", status_code=204)
async def daily(request: Request, dev: Device = Depends(device)) -> Response:
    # проверка и учёт — подряд, без await между ними
    if not _limit.take(dev.user_id):
        raise ApiError(429, "too_many", "Слишком много сводок, попробуй через час", headers={"Retry-After": "3600"})
    raw = await _body(request)
    try:
        summary = telemetry.parse(raw)
    except ValidationError as e:
        if any(err["type"] in ("json_invalid", "json_type") for err in e.errors()):
            raise ApiError(400, "bad_json", "Тело — JSON-объект") from None
        raise _invalid(e) from None
    if not summary.empty() and not telemetry.seen(dev.user_id, dev.device_id, summary.day):
        telemetry.store(request.app.state.con, summary)
        telemetry.remember(dev.user_id, dev.device_id, summary.day)
    return Response(status_code=204)
