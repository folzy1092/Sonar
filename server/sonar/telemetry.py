"""Обезличенные суточные сводки для подбора весов Sonar Mix и сведения (RELEASE_1.0 §Д, API.md «Данные для обучения»).

Клиент раз в сутки шлёт одну сводку: что показал Mix (режимы, признаки треков: темп, тон, жанр-метка, источник) и как
прошли переходы. В таблице — только день, платформа, версия, время приёма и сама сводка: ни user_id, ни IP, ни
User-Agent. Названий и id треков в сводке нет — схема `Summary` не принимает ничего лишнего (`extra=forbid`).

Повтор того же дня от того же устройства не пишется: для этого в памяти процесса — HMAC(секрет, user_id|device_id|day)
со случайным секретом, созданным при старте. Ни секрет, ни множество в базу не попадают.

Что это даёт, а что нет: в таблице нет идентификатора аккаунта или устройства, поэтому по ней самой человека не найти.
Чтобы нельзя было сопоставить строку с сессией по времени (`sessions.last_seen_at` — миллисекунды), `received_at`
округляется до начала суток UTC. Но день, платформа и версия остаются, а у маленькой группы друзей они могут быть почти
уникальны — полной анонимности это не обещает. Хранение — `RETENTION_DAYS`, чистка — в `__main__.prune_loop`.
"""
from __future__ import annotations

import csv
import hmac
import io
import json
import re
import secrets
import sqlite3
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from hashlib import sha256
from itertools import islice
from typing import Literal, Self

from pydantic import BaseModel, ConfigDict, Field, ValidationError, field_validator, model_validator

from .db import now_ms, tx

RETENTION_DAYS = 30
DAY_MS = 86_400_000
RETENTION_MS = RETENTION_DAYS * DAY_MS
BODY_MAX = 256 * 1024
MAX_AGE_DAYS = 7          # сводка за день не старше недели
SEEN_KEEP_DAYS = 8        # «этот день уже был» помним чуть дольше окна MAX_AGE_DAYS
CSV_MAX_LINES = 200_000
PREVIEW_PAGE_SIZE = 25
PREVIEW_MAX_PAGES = 10
PREVIEW_MAX_SUMMARIES = 100
PREVIEW_MAX_CELL_CHARS = 64

KEY = re.compile(r"(?:[1-9]|1[0-2])[AB]")             # Camelot 1A..12B
NAME = re.compile(r"[a-z0-9_-]{1,32}")
VERSION = re.compile(r"[0-9A-Za-z._+-]{1,32}")
DAY = re.compile(r"\d{4}-\d{2}-\d{2}")


def _name(v: str) -> str:
    if not NAME.fullmatch(v):
        raise ValueError("только a-z, 0-9, _ и -, до 32 знаков")
    return v


def _key(v: str | None) -> str | None:
    if v is not None and not KEY.fullmatch(v):
        raise ValueError("тон — Camelot от 1A до 12B")
    return v


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False)


class ModeCounts(_Strict):
    served: int = Field(ge=0, le=1_000_000)
    skipped: int = Field(ge=0, le=1_000_000)
    finished: int = Field(ge=0, le=1_000_000)


class TrackRow(_Strict):
    mode: str
    outcome: Literal["skip", "finish", "partial"]
    bpm: float | None = Field(default=None, gt=0, le=400)
    key: str | None = None
    genre: str | None = Field(default=None, min_length=1, max_length=32)
    source: Literal["sc", "ym", "yt", "sp", "local", "other"]

    _mode = field_validator("mode")(_name)
    _key = field_validator("key")(_key)

    @field_validator("genre")
    @classmethod
    def _genre(cls, v: str | None) -> str | None:
        if v is not None and not v.isprintable():
            raise ValueError("жанр — печатные знаки")
        return v


def _null_is(empty):
    """`null` вместо пустого значения — как пустое: клиент не обязан различать «нет» и «пусто»."""
    return lambda v: empty() if v is None else v


class Mix(_Strict):
    modes: dict[str, ModeCounts] = Field(default_factory=dict, max_length=16)
    tracks: list[TrackRow] = Field(default_factory=list, max_length=500)

    _modes_null = field_validator("modes", mode="before")(_null_is(dict))
    _tracks_null = field_validator("tracks", mode="before")(_null_is(list))

    @field_validator("modes")
    @classmethod
    def _modes(cls, v: dict) -> dict:
        for k in v:
            _name(k)
        return v


class BlendRow(_Strict):
    kind: str
    len_s: float = Field(ge=0, le=120)
    beatmatch: bool
    bpm_a: float | None = Field(default=None, gt=0, le=400)
    bpm_b: float | None = Field(default=None, gt=0, le=400)
    key_a: str | None = None
    key_b: str | None = None
    pitch_shift: float = Field(ge=-12, le=12)
    rating: Literal[1, -1] | None = None
    fallback: bool

    _kind = field_validator("kind")(_name)
    _keys = field_validator("key_a", "key_b")(_key)


class BlendDiagnosticRow(BlendRow):
    # None — не наблюдали; не аудиодетектор и не причина сбоя.
    b_clock_stall: bool | None = None


class Summary(_Strict):
    v: Literal[1]
    platform: Literal["windows", "ios", "android", "macos"]
    app_version: str
    day: str
    mix: Mix = Field(default_factory=Mix)
    blend: list[BlendRow] = Field(default_factory=list, max_length=300)

    @field_validator("app_version")
    @classmethod
    def _version(cls, v: str) -> str:
        if not VERSION.fullmatch(v):
            raise ValueError("версия — до 32 знаков: буквы, цифры, . _ + -")
        return v

    @field_validator("day")
    @classmethod
    def _day(cls, v: str) -> str:
        if not DAY.fullmatch(v):
            raise ValueError("день — YYYY-MM-DD")
        d = date.fromisoformat(v)
        today = datetime.now(timezone.utc).date()
        # локальная дата клиента может на сутки опережать UTC (Азия, Океания)
        if d > today + timedelta(days=1):
            raise ValueError("день в будущем")
        if d < today - timedelta(days=MAX_AGE_DAYS):
            raise ValueError("сводка старше 7 дней")
        return v

    _mix_null = field_validator("mix", mode="before")(_null_is(dict))
    _blend_null = field_validator("blend", mode="before")(_null_is(list))

    def empty(self) -> bool:
        return not (self.mix.modes or self.mix.tracks or self.blend)


class BlendDiagnosticSummary(Summary):
    blend: list[BlendDiagnosticRow] = Field(default_factory=list, max_length=300)

    @model_validator(mode="after")
    def _completed_ios_only(self) -> Self:
        if any(row.b_clock_stall is not None and (self.platform != "ios" or row.fallback) for row in self.blend):
            raise ValueError("b_clock_stall доступно только для перехода iOS, который передал дек B")
        return self


def parse(raw: bytes, *, blend_diagnostics: bool = False) -> Summary:
    """Тело запроса → проверенная сводка. Не JSON и не по контракту — `ValidationError` (у не-JSON тип ошибки `json_invalid`)."""
    model = BlendDiagnosticSummary if blend_diagnostics else Summary
    return model.model_validate_json(raw)


# ---- «этот день от этого аккаунта уже был» — только в памяти процесса ----

_secret = secrets.token_bytes(32)
_seen: dict[bytes, str] = {}


def _digest(user_id: str, device_id: str, day: str) -> bytes:
    return hmac.new(_secret, f"{user_id}|{device_id}|{day}".encode(), sha256).digest()


def seen(user_id: str, device_id: str, day: str) -> bool:
    return _digest(user_id, device_id, day) in _seen


def remember(user_id: str, device_id: str, day: str, today: date | None = None) -> None:
    _seen[_digest(user_id, device_id, day)] = day
    forget_old(today)


def forget_old(today: date | None = None) -> None:
    """Дни старше `SEEN_KEEP_DAYS` из памяти уходят: такие сводки всё равно не принимаются."""
    border = ((today or datetime.now(timezone.utc).date()) - timedelta(days=SEEN_KEEP_DAYS)).isoformat()
    for k in [k for k, d in _seen.items() if d < border]:
        del _seen[k]


def reset_seen() -> None:
    _seen.clear()


# ---- хранение ----

def compact(s: Summary) -> str:
    data = s.model_dump(exclude={"platform", "app_version", "day"})
    if isinstance(s, BlendDiagnosticSummary):
        for row in data["blend"]:
            if row.get("b_clock_stall") is None:
                row.pop("b_clock_stall", None)
    return json.dumps(data, ensure_ascii=False, separators=(",", ":"))


def store(con: sqlite3.Connection, s: Summary, now: int | None = None) -> int:
    """`received_at` — начало суток UTC, а не точное время: по миллисекундам строку можно было бы сопоставить
    с `sessions.last_seen_at`."""
    at = now if now is not None else now_ms()
    with tx(con):
        return con.execute("INSERT INTO telemetry_daily (day, platform, app_version, received_at, payload)"
                           " VALUES (?, ?, ?, ?, ?)", (s.day, s.platform, s.app_version, at - at % DAY_MS, compact(s))).lastrowid


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    """Стереть сводки старше `RETENTION_DAYS`."""
    cutoff = (now if now is not None else now_ms()) - RETENTION_MS
    with tx(con):
        return con.execute("DELETE FROM telemetry_daily WHERE received_at < ?", (cutoff,)).rowcount


# ---- выгрузка и просмотр в админке ----

MIX_HEADER = ("day", "platform", "app_version", "row", "mode", "outcome", "bpm", "key", "genre", "source",
              "served", "skipped", "finished")
BLEND_HEADER = ("day", "platform", "app_version", "kind", "len_s", "beatmatch", "bpm_a", "bpm_b", "key_a", "key_b",
                "pitch_shift", "rating", "fallback")
BLEND_DIAGNOSTIC_HEADER = (*BLEND_HEADER, "b_clock_stall")


def _rows(con: sqlite3.Connection, now: int | None, *, max_summaries: int | None = None):
    since = (now if now is not None else now_ms()) - RETENTION_MS
    query = "SELECT day, platform, app_version, payload FROM telemetry_daily WHERE received_at >= ? ORDER BY day DESC, id DESC"
    args = (since,)
    if max_summaries is not None:
        query += " LIMIT ?"
        args += (max_summaries,)
    for r in con.execute(query, args):
        try:
            yield r, json.loads(r["payload"])
        except ValueError:
            continue


def _cell(v) -> str:
    from .admin.users import csv_cell
    if isinstance(v, (bool, int, float)):
        return str(int(v) if isinstance(v, bool) else v)      # числа как есть: «-0.5» — не формула
    return csv_cell(v)


def _csv(header, lines) -> str:
    out = io.StringIO()
    w = csv.writer(out)
    w.writerow(header)
    for n, line in enumerate(lines):
        if n >= CSV_MAX_LINES:
            w.writerow([f"обрезано на {CSV_MAX_LINES}"])       # свежие дни идут первыми — режутся самые старые
            break
        w.writerow([_cell(v) for v in line])
    return out.getvalue()


def _mix_lines(rows):
    for r, p in rows:
        head = (r["day"], r["platform"], r["app_version"])
        mix = p.get("mix") or {}
        for t in mix.get("tracks", ()):
            yield (*head, "track", t.get("mode"), t.get("outcome"), t.get("bpm"), t.get("key"), t.get("genre"),
                   t.get("source"), "", "", "")
        for mode, c in (mix.get("modes") or {}).items():
            yield (*head, "mode", mode, "", "", "", "", "", c.get("served"), c.get("skipped"), c.get("finished"))


def _blend_lines(rows, header=BLEND_HEADER):
    for r, p in rows:
        for b in p.get("blend", ()):
            yield (r["day"], r["platform"], r["app_version"], *(b.get(k) for k in header[3:]))


def mix_csv(con: sqlite3.Connection, now: int | None = None) -> str:
    """Строка на трек (track: режим, исход и признаки) или на режим дня (mode: выдано / пропущено / дослушано)."""
    return _csv(MIX_HEADER, _mix_lines(_rows(con, now)))


def blend_csv(con: sqlite3.Connection, now: int | None = None, *, diagnostic: bool = False) -> str:
    """Строка на переход. Обычный CSV сохраняет прежние столбцы и значения."""
    header = BLEND_DIAGNOSTIC_HEADER if diagnostic else BLEND_HEADER
    return _csv(header, _blend_lines(_rows(con, now), header))


@dataclass(frozen=True)
class Preview:
    header: tuple[str, ...]
    rows: list[tuple[str, ...]]
    has_next: bool


def _preview_cell(value) -> str:
    # Не сериализуем вложенные данные и ограничиваем длину на случай поврежденной записи в БД.
    if not isinstance(value, (str, bool, int, float)):
        return ""
    cell = _cell(value)
    return cell if len(cell) <= PREVIEW_MAX_CELL_CHARS else ""


def preview(con: sqlite3.Connection, kind: Literal["mix", "blend"], page: int, now: int | None = None) -> Preview:
    if kind not in ("mix", "blend") or not 1 <= page <= PREVIEW_MAX_PAGES:
        raise ValueError("unknown preview or page")
    header, lines = (MIX_HEADER, _mix_lines) if kind == "mix" else (BLEND_HEADER, _blend_lines)
    rows = _rows(con, now, max_summaries=PREVIEW_MAX_SUMMARIES)
    first = (page - 1) * PREVIEW_PAGE_SIZE
    chunk = list(islice(lines(rows), first, first + PREVIEW_PAGE_SIZE + 1))
    return Preview(
        header, [tuple(_preview_cell(v) for v in line) for line in chunk[:PREVIEW_PAGE_SIZE]],
        page < PREVIEW_MAX_PAGES and len(chunk) > PREVIEW_PAGE_SIZE,
    )
