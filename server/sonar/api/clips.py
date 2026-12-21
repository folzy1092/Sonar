"""Клипы (API.md «Клипы», SONAR_1_2_0 §3): `POST /clips/search` — кандидаты YouTube для одной записи.

Вход обязателен. В теле — только `title`, `artists`, `duration_ms`; любое другое поле (путь файла, история, токены,
текст песни) — `400`. Поход в YouTube — не чаще `PER_MINUTE` в минуту и `PER_DAY` в сутки на пользователя и не больше
`ALL_PER_DAY` в сутки на весь сервер; ответ из кэша и присоединение к уже идущему такому же поиску в лимит не считаются.
После ответа YouTube «квота кончилась» сервер не ходит в YouTube до её сброса. Пока действует флаг клипов, сессия
Windows получает отказ до кэша и лимитов, другие платформы работают как раньше.
"""
from __future__ import annotations

import time
from typing import Annotated

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .. import clips, feature_flags
from ..db import now_ms
from ..events import Device
from .deps import Limiter, device
from .errors import ApiError

router = APIRouter()

PER_MINUTE = 10
PER_DAY = 30
# Общий суточный бюджет поисков на весь сервер: search.list стоит 100 единиц, videos.list — 1, квота проекта — 10 000.
# 80 × 101 = 8 080 — с запасом, чтобы пара активных людей не выключила поиск всем.
ALL_PER_DAY = 80
QUOTA_PAUSE_FALLBACK_S = 3600
DURATION_MAX_MS = 6 * 3600 * 1000


class ClipQuery(BaseModel):
    model_config = ConfigDict(extra="forbid")

    title: Annotated[str, Field(min_length=1, max_length=200)]
    artists: Annotated[list[Annotated[str, Field(max_length=100)]], Field(max_length=8)] = []
    duration_ms: Annotated[int | None, Field(ge=0, le=DURATION_MAX_MS)] = None

    @field_validator("title")
    @classmethod
    def _title(cls, v: str) -> str:
        v = v.strip()
        if not v:
            raise ValueError("пустое название")
        return v


def _state(request: Request):
    """Кэш и лимиты — на приложение: у каждого `create_app` (и у каждого теста) свои."""
    st = request.app.state
    if getattr(st, "clip_searcher", None) is None:
        st.clip_searcher = clips.Searcher()
        st.clip_limits = (Limiter(limit=PER_MINUTE, window_s=60), Limiter(limit=PER_DAY, window_s=86400),
                          Limiter(limit=ALL_PER_DAY, window_s=86400))
        st.clip_quota_until = 0.0
    return st.clip_searcher, st.clip_limits


def _quota_reset_in() -> float:
    """Секунд до сброса квоты YouTube Data API — полночь по тихоокеанскому времени."""
    try:
        from datetime import datetime, timedelta
        from zoneinfo import ZoneInfo
        now = datetime.now(ZoneInfo("America/Los_Angeles"))
        midnight = (now + timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
        return max(60.0, (midnight - now).total_seconds())
    except Exception:  # noqa: BLE001 — нет базы часовых поясов: просто пауза на час
        return QUOTA_PAUSE_FALLBACK_S


def _quota_error() -> ApiError:
    return ApiError(503, "clip_search_quota", "Квота поиска клипов на сегодня кончилась")


@router.post("/clips/search")
async def clips_search(q: ClipQuery, request: Request, dev: Device = Depends(device)):
    if feature_flags.is_disabled(request.app.state.con, "clips", dev.platform, now=now_ms()):
        raise ApiError(403, "clip_search_disabled", "Клипы в плеере временно отключены")
    api_key = clips.key()
    if not api_key:
        raise ApiError(503, "clip_search_unconfigured", "Поиск клипов не настроен")
    searcher, (minute, day, everyone) = _state(request)
    st = request.app.state
    text = clips.query_text(q.title, q.artists)
    cached = searcher.cached(text)
    if cached is None and not searcher.running_for(text):
        # пойдёт новый запрос в YouTube: только его и считаем
        if time.monotonic() < st.clip_quota_until:
            raise _quota_error()
        uid = str(dev.user_id)
        if minute.blocked(uid) or day.blocked(uid):
            raise ApiError(429, "clip_search_limit", "Слишком много поисков клипов, попробуй позже",
                           headers={"Retry-After": "60"})
        if everyone.blocked("all"):
            raise _quota_error()
        minute.hit(uid)
        day.hit(uid)
        everyone.hit("all")
    get = getattr(st, "clip_get", None) or clips.http_get
    try:
        items = cached if cached is not None else await searcher.search(text, api_key=api_key, get=get)
    except clips.ClipSearchOff:
        raise ApiError(503, "clip_search_unconfigured", "Поиск клипов не настроен") from None
    except clips.ClipSearchQuota:
        st.clip_quota_until = time.monotonic() + _quota_reset_in()   # до сброса квоты в YouTube не ходим
        raise _quota_error() from None
    except clips.ClipSearchUnavailable:
        raise ApiError(502, "clip_search_unavailable", "YouTube сейчас не отвечает") from None
    return {"items": items, "cached": cached is not None}
