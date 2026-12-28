"""`POST /api/telemetry/daily` — суточная обезличенная сводка Mix и сведения (RELEASE_1.0 §Д, API.md, `telemetry.py`).

Сессия нужна только против спама: user_id в базу не пишется, повтор дня с того же устройства сервер узнаёт по HMAC в памяти
процесса. Ошибка схемы — 422 с первым же неподошедшим полем.

`POST /api/telemetry/launches` — наблюдения запусков и сбоев (контракт v2, API.md §5ж): конверт `{v: 2, events}`,
поштучная проверка (неподошедшие — в `rejected`), псевдоним установки считает сервер."""
from __future__ import annotations

import hashlib
import hmac
import json
import secrets
from typing import Any, Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Request, Response
from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator, model_validator

from .. import builds, launch_stats, telemetry
from ..db import now_ms, tx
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
    return await _daily(request, dev, blend_diagnostics=False)


@router.post("/telemetry/daily/blend-diagnostics", status_code=204)
async def daily_blend_diagnostics(request: Request, dev: Device = Depends(device)) -> Response:
    return await _daily(request, dev, blend_diagnostics=True)


async def _daily(request: Request, dev: Device, *, blend_diagnostics: bool) -> Response:
    # проверка и учёт — подряд, без await между ними
    if not _limit.take(dev.user_id):
        raise ApiError(429, "too_many", "Слишком много сводок, попробуй через час", headers={"Retry-After": "3600"})
    raw = await _body(request)
    try:
        summary = telemetry.parse(raw, blend_diagnostics=blend_diagnostics)
    except ValidationError as e:
        if any(err["type"] in ("json_invalid", "json_type") for err in e.errors()):
            raise ApiError(400, "bad_json", "Тело — JSON-объект") from None
        raise _invalid(e) from None
    if (isinstance(summary, telemetry.BlendDiagnosticSummary) and dev.platform != "ios" and
            any(row.b_clock_stall is not None for row in summary.blend)):
        raise ApiError(422, "invalid_summary", "b_clock_stall доступно только для сессии iOS")
    if not summary.empty() and not telemetry.seen(dev.user_id, dev.device_id, summary.day):
        telemetry.store(request.app.state.con, summary)
        telemetry.remember(dev.user_id, dev.device_id, summary.day)
    return Response(status_code=204)

# --- Наблюдения запусков (контракт v2, docs/API.md §5ж): отдельно от ручных отчётов и суточных сводок ---

LAUNCH_BODY_MAX = 32 * 1024
LAUNCH_EVENTS_MAX = 50
LAUNCH_VERSION = 2
LAUNCH_FUTURE_MS = 5 * 60 * 1000          # событие не позже «сейчас + 5 минут»
LAUNCH_DAILY_LIMIT = 200                  # стартов и исходов в UTC-сутки на псевдоним
_LAUNCH_HOUR_MS = launch_stats.HOUR_MS
_launch_limit = Limiter(limit=60, window_s=3600)


class LaunchEvent(BaseModel):
    """Одно событие. Идентификатора установки у клиента нет: псевдоним считает сервер."""
    model_config = ConfigDict(extra="forbid", strict=True)
    event_id: str
    observation_id: str
    kind: Literal["start", "clean", "crash"]
    occurred_at: int
    observation_started_at: int
    platform: Literal["windows", "ios", "android", "macos"]
    app_version: str = Field(max_length=32, pattern=r"^[0-9]{1,9}(\.[0-9]{1,9}){1,3}$")
    build_id: str = Field(max_length=20, pattern=r"^[0-9]{1,20}$")
    channel: Literal["release", "beta", "dev"]
    os_major: int = Field(ge=0, le=999)
    device_family: Literal["windows_pc", "mac", "iphone", "ipad", "android_phone", "android_tablet", "other"]
    category: Literal["native", "managed", "fatal", "other"] | None = None
    fingerprint: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")

    @field_validator("event_id", "observation_id")
    @classmethod
    def valid_uuid(cls, value: str) -> str:
        if not _is_uuid4(value):
            raise ValueError("ожидается случайный UUID v4")
        return value

    @model_validator(mode="after")
    def valid_error(self):
        if self.kind == "crash":
            if self.category is None or self.fingerprint is None:
                raise ValueError("сбой требует категорию и отпечаток")
        elif self.category is not None or self.fingerprint is not None:
            raise ValueError("ошибка разрешена только для сбоя")
        families = {"windows": {"windows_pc", "other"}, "macos": {"mac", "other"}, "ios": {"iphone", "ipad", "other"},
                    "android": {"android_phone", "android_tablet", "other"}}
        if self.device_family not in families[self.platform]:
            raise ValueError("семейство не соответствует платформе")
        return self


def _is_uuid4(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    try:
        parsed = UUID(value)
    except ValueError:
        return False
    return parsed.version == 4 and str(parsed) == value


def _event_ref(raw: Any, index: int) -> str:
    """Что вернуть в `rejected`: читаемый `event_id`, иначе позиция события."""
    if isinstance(raw, dict) and _is_uuid4(raw.get("event_id")):
        return raw["event_id"]
    return f"#{index}"


def _in_window(e: LaunchEvent, now: int) -> bool:
    started = e.observation_started_at
    if started > e.occurred_at or e.occurred_at - started > launch_stats.MAX_DURATION_MS:
        return False
    if e.kind == "start" and started != e.occurred_at:
        return False
    return e.occurred_at <= now + LAUNCH_FUTURE_MS and now - started <= launch_stats.DELIVERY_MS


def _build_released(con, platform: str, build_id: str, channel: str) -> bool:
    """Сборка выпущена и не отозвана в канале события или в младшем (как `builds.current`: beta видит и релизы).

    iPhone и Android — колонка `build`; у ПК номер CI-сборки N — в `build` (из названия релиза) или в версии `X.Y.Z+N`."""
    if len(build_id) > 9:
        return False
    number = int(build_id)
    channels = [c for c in builds.CHANNELS if builds.RANK[c] <= builds.RANK[channel]]
    marks = ",".join("?" * len(channels))
    if platform not in ("windows", "macos"):
        return con.execute(f"SELECT 1 FROM builds WHERE platform = ? AND build = ? AND revoked = 0 AND channel IN ({marks}) LIMIT 1",
                           (platform, number, *channels)).fetchone() is not None
    rows = con.execute(f"SELECT version, build FROM builds WHERE platform = ? AND revoked = 0 AND channel IN ({marks})",
                       (platform, *channels)).fetchall()
    return number > 0 and any(number in (r["build"], builds.windows_key(r["version"])[3]) for r in rows)


def _salt(con, epoch: int) -> bytes:
    """Соль эпохи: создаётся при первом событии эпохи; INSERT OR IGNORE + SELECT — атомарно при параллельных запросах."""
    con.execute("INSERT OR IGNORE INTO telemetry_launch_salts (epoch, salt) VALUES (?, ?)", (epoch, secrets.token_bytes(32)))
    return bytes(con.execute("SELECT salt FROM telemetry_launch_salts WHERE epoch = ?", (epoch,)).fetchone()[0])


def _pseudonym(con, key: bytes, dev: Device, e: LaunchEvent) -> str:
    salt = _salt(con, e.observation_started_at // launch_stats.EPOCH_MS)
    scope = json.dumps([salt.hex(), dev.user_id, dev.device_id, e.platform, e.build_id, e.channel],
                       ensure_ascii=True, separators=(",", ":")).encode("utf-8")
    return hmac.new(key, scope, hashlib.sha256).hexdigest()


_COLUMNS = ("event_id", "observation_id", "installation_id", "kind", "occurred_at", "observation_started_at", "platform",
            "app_version", "build_id", "channel", "os_major", "device_family", "category", "fingerprint")
_OBSERVATION_FIELDS = ("installation_id", "observation_started_at", "platform", "app_version", "build_id", "channel",
                       "os_major", "device_family")


def _compatible(con, d: dict) -> str:
    """Как событие соотносится с уже записанным: `new` — записать, `same` — повтор того же события, `conflict`."""
    existing = con.execute("SELECT * FROM telemetry_launch_events WHERE event_id = ?", (d["event_id"],)).fetchone()
    if existing:
        return "same" if all(existing[k] == d[k] for k in _COLUMNS) else "conflict"
    for other in con.execute("SELECT * FROM telemetry_launch_events WHERE observation_id = ?", (d["observation_id"],)):
        if any(other[k] != d[k] for k in _OBSERVATION_FIELDS):
            return "conflict"
        if (other["kind"] == "start") == (d["kind"] == "start"):
            return "conflict"            # второй старт или второй исход наблюдения с новым event_id
        start_at, outcome_at = ((d["occurred_at"], other["occurred_at"]) if d["kind"] == "start"
                                else (other["occurred_at"], d["occurred_at"]))
        if not 0 <= outcome_at - start_at <= launch_stats.MAX_DURATION_MS:
            return "conflict"
    return "new"


def _over_daily_limit(con, pseudonym: str, kind: str, now: int) -> bool:
    day_start = now // launch_stats.DAY_MS * launch_stats.DAY_MS
    used = con.execute("SELECT count(*) FROM telemetry_launch_events WHERE installation_id = ? AND received_at >= ? "
                       "AND (kind = 'start') = ?", (pseudonym, day_start, kind == "start")).fetchone()[0]
    return used >= LAUNCH_DAILY_LIMIT


def _store_launches(con, raw_events: list, dev: Device, key: bytes, now: int) -> tuple[int, list[str]]:
    """Каждое событие проверяется и пишется отдельно; вся пачка — в одной транзакции. → (принято, отклонённые)."""
    accepted, rejected = 0, []
    known_builds: dict[tuple[str, str, str], bool] = {}
    with tx(con):
        for index, raw in enumerate(raw_events):
            try:
                e = LaunchEvent.model_validate(raw)
            except ValidationError:
                rejected.append(_event_ref(raw, index))
                continue
            build_key = (e.platform, e.build_id, e.channel)
            if build_key not in known_builds:
                known_builds[build_key] = _build_released(con, *build_key)
            if e.platform != dev.platform or not _in_window(e, now) or not known_builds[build_key]:
                rejected.append(e.event_id)
                continue
            d = e.model_dump()
            d["installation_id"] = _pseudonym(con, key, dev, e)
            d["occurred_at"] -= d["occurred_at"] % _LAUNCH_HOUR_MS
            d["observation_started_at"] -= d["observation_started_at"] % _LAUNCH_HOUR_MS
            state = _compatible(con, d)
            if state == "conflict":
                rejected.append(e.event_id)
                continue
            accepted += 1
            # Сверх суточного лимита событие считается принятым, но не пишется: зациклившийся клиент не будет повторять.
            if state == "same" or _over_daily_limit(con, d["installation_id"], e.kind, now):
                continue
            con.execute(f"INSERT INTO telemetry_launch_events ({','.join(_COLUMNS)},received_at) "
                        f"VALUES ({','.join('?' * (len(_COLUMNS) + 1))})",
                        tuple(d[k] for k in _COLUMNS) + (now - now % _LAUNCH_HOUR_MS,))
    return accepted, rejected


def _envelope(raw: bytes) -> list:
    """Тело → список событий; неверный конверт — 422."""
    try:
        body = json.loads(raw)
    except (ValueError, RecursionError):
        body = None
    events = body.get("events") if isinstance(body, dict) else None
    if (not isinstance(body, dict) or set(body) != {"v", "events"} or type(body["v"]) is not int
            or body["v"] != LAUNCH_VERSION or not isinstance(events, list) or not 1 <= len(events) <= LAUNCH_EVENTS_MAX):
        raise ApiError(422, "invalid_launch", "Конверт не по контракту v2")
    return events


async def _launch_body(request: Request) -> bytes:
    """Тело не длиннее `LAUNCH_BODY_MAX`: сначала заголовок (тело не читаем), потом фактический размер."""
    try:
        declared = int(request.headers.get("content-length") or 0)
    except ValueError:
        declared = 0
    if declared > LAUNCH_BODY_MAX:
        raise ApiError(413, "too_large", "Слишком много данных")
    raw = bytearray()
    async for chunk in request.stream():
        raw.extend(chunk)
        if len(raw) > LAUNCH_BODY_MAX:
            raise ApiError(413, "too_large", "Слишком много данных")
    return bytes(raw)


@router.post("/telemetry/launches")
async def launches(request: Request, dev: Device = Depends(device)) -> dict:
    settings = request.app.state.settings
    key = settings.launch_telemetry_hmac_key.encode("utf-8")
    if not settings.launch_telemetry_enabled or len(key) < 32:
        raise ApiError(503, "launch_telemetry_disabled", "Приём наблюдений отключён")
    if not _launch_limit.take(dev.user_id):
        raise ApiError(429, "too_many", "Слишком много событий", headers={"Retry-After": "3600"})
    events = _envelope(await _launch_body(request))
    at = now_ms()
    con = request.app.state.con
    accepted, rejected = _store_launches(con, events, dev, key, at)
    launch_stats.maybe_compact(con, at)
    return {"accepted": accepted, "rejected": rejected}
