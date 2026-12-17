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

# Наблюдения запусков — отдельный контракт: ручные отчёты и суточные сводки не меняются.
from typing import Literal
import hashlib
import hmac
import json
from uuid import UUID
import re

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator
from ..db import now_ms, tx

_LAUNCH_BODY_MAX = 32768
_LAUNCH_RETENTION_MS = 14 * 86400 * 1000
_LAUNCH_HOUR_MS = 3600 * 1000
_LAUNCH_EPOCH_MS = 14 * 86400 * 1000
_launch_limit = Limiter(limit=60, window_s=3600)


class LaunchEvent(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    event_id: str
    observation_id: str
    installation_id: str
    kind: Literal["start", "clean", "crash"]
    occurred_at: int
    observation_started_at: int
    platform: Literal["windows", "ios", "android"]
    app_version: str = Field(max_length=32)
    build_id: str = Field(max_length=20)
    channel: Literal["release", "beta", "dev"]
    os_major: int = Field(ge=0, le=999)
    device_family: Literal["windows_pc", "iphone", "ipad", "android_phone", "android_tablet", "other"]
    category: Literal["native", "managed", "fatal", "other"] | None = None
    fingerprint: str | None = None

    @field_validator("event_id", "observation_id", "installation_id")
    @classmethod
    def valid_uuid(cls, value: str) -> str:
        try:
            parsed = UUID(value)
            if parsed.version != 4 or str(parsed) != value:
                raise ValueError()
        except (ValueError, AttributeError):
            raise ValueError("ожидается случайный UUID v4") from None
        return value

    @field_validator("app_version")
    @classmethod
    def valid_version(cls, value: str) -> str:
        if not re.fullmatch(r"[0-9]{1,9}(?:\.[0-9]{1,9}){1,3}", value):
            raise ValueError("неверная версия")
        return value

    @field_validator("build_id")
    @classmethod
    def valid_build(cls, value: str) -> str:
        if not re.fullmatch(r"[0-9]{1,20}", value):
            raise ValueError("неверная сборка")
        return value

    @model_validator(mode="after")
    def valid_error(self):
        if self.kind == "crash":
            if self.category is None or self.fingerprint is None or not re.fullmatch(r"[0-9a-f]{64}", self.fingerprint):
                raise ValueError("сбой требует категорию и отпечаток")
        elif self.category is not None or self.fingerprint is not None:
            raise ValueError("ошибка разрешена только для сбоя")
        families = {"windows": {"windows_pc", "other"}, "ios": {"iphone", "ipad", "other"},
                    "android": {"android_phone", "android_tablet", "other"}}
        if self.device_family not in families[self.platform]:
            raise ValueError("семейство не соответствует платформе")
        return self


class LaunchBatch(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    v: Literal[1]
    events: list[LaunchEvent] = Field(min_length=1, max_length=50)


def _store_launches(con, events: list[LaunchEvent], now: int) -> None:
    # Проверка всей пачки и запись в одной транзакции. Повтор того же события безопасен.
    fields = ("installation_id", "observation_started_at", "platform", "app_version", "build_id", "channel", "os_major", "device_family")
    cols = ("event_id", "observation_id", "installation_id", "kind", "occurred_at", "observation_started_at", "platform", "app_version",
            "build_id", "channel", "os_major", "device_family", "category", "fingerprint")
    with tx(con):
        for e in events:
            if e.occurred_at < now - _LAUNCH_RETENTION_MS or e.occurred_at > now + _LAUNCH_HOUR_MS:
                raise ApiError(422, "invalid_launch", "Событие за пределами допустимого времени")
            if (e.observation_started_at > e.occurred_at or
                e.occurred_at - e.observation_started_at > 7 * 86400 * 1000 or
                (e.kind == "start" and e.observation_started_at != e.occurred_at)):
                raise ApiError(422, "invalid_launch", "Событие за пределами окна наблюдения")
            d = e.model_dump()
            d["occurred_at"] -= d["occurred_at"] % _LAUNCH_HOUR_MS
            d["observation_started_at"] -= d["observation_started_at"] % _LAUNCH_HOUR_MS
            existing = con.execute("SELECT * FROM telemetry_launch_events WHERE event_id = ?", (e.event_id,)).fetchone()
            if existing:
                if any(existing[k] != d[k] for k in cols):
                    raise ApiError(409, "launch_conflict", "Идентификатор события уже используется")
                continue
            other = con.execute("SELECT * FROM telemetry_launch_events WHERE observation_id = ? LIMIT 1",
                                (e.observation_id,)).fetchone()
            if other and any(other[k] != d[k] for k in fields):
                raise ApiError(409, "launch_conflict", "Данные наблюдения не совпадают")
            if other and ((e.kind == "start") != (other["kind"] == "start")):
                start_at = d["occurred_at"] if e.kind == "start" else other["occurred_at"]
                outcome_at = other["occurred_at"] if e.kind == "start" else d["occurred_at"]
                if not 0 <= outcome_at - start_at <= 7 * 86400 * 1000:
                    raise ApiError(422, "invalid_launch", "Исход за пределами окна наблюдения")
            same = con.execute("SELECT * FROM telemetry_launch_events WHERE observation_id = ? AND "
                               + ("kind = 'start'" if e.kind == "start" else "kind != 'start'"),
                               (e.observation_id,)).fetchone()
            if same:
                # Повторный исход с новым ID не может изменить результат.
                raise ApiError(409, "launch_conflict", "Исход наблюдения уже записан")
            con.execute("INSERT INTO telemetry_launch_events (" + ",".join(cols) + ",received_at) VALUES (" +
                        ",".join("?" for _ in range(len(cols) + 1)) + ")",
                        tuple(d[k] for k in cols) + (now - now % _LAUNCH_HOUR_MS,))


@router.post("/telemetry/launches", status_code=204)
async def launches(request: Request, dev: Device = Depends(device)) -> Response:
    settings = request.app.state.settings
    if not settings.launch_telemetry_enabled or len(settings.launch_telemetry_hmac_key.encode("utf-8")) < 32:
        raise ApiError(503, "launch_telemetry_disabled", "Приём наблюдений отключён")
    if not _launch_limit.take(dev.user_id):
        raise ApiError(429, "too_many", "Слишком много событий", headers={"Retry-After": "3600"})
    raw = bytearray()
    async for chunk in request.stream():
        raw.extend(chunk)
        if len(raw) > _LAUNCH_BODY_MAX:
            raise ApiError(413, "too_large", "Слишком много данных")
    try:
        batch = LaunchBatch.model_validate_json(bytes(raw))
    except ValidationError as e:
        if any(err["type"] in ("json_invalid", "json_type") for err in e.errors()):
            raise ApiError(400, "bad_json", "Тело — JSON-объект") from None
        # Не возвращаем введённые данные даже в ошибке.
        raise ApiError(422, "invalid_launch", "Событие не по контракту") from None
    if any(e.platform != dev.platform for e in batch.events):
        raise ApiError(422, "invalid_launch", "Платформа не соответствует устройству")
    # Клиентское поле installation_id не является доказательством отдельной установки.
    # Эпоха вычисляется по старту, поэтому задержанный исход связывается так же.
    key = settings.launch_telemetry_hmac_key.encode("utf-8")
    events = []
    for event in batch.events:
        scope = json.dumps([dev.user_id, dev.device_id, event.platform, event.build_id, event.channel,
                            event.observation_started_at // _LAUNCH_EPOCH_MS],
                           ensure_ascii=True, separators=(",", ":")).encode("utf-8")
        pseudonym = hmac.new(key, scope, hashlib.sha256).hexdigest()
        events.append(event.model_copy(update={"installation_id": pseudonym}))
    at = now_ms()
    _store_launches(request.app.state.con, events, at)
    from .. import launch_stats
    launch_stats.compact(request.app.state.con, at)
    return Response(status_code=204)
