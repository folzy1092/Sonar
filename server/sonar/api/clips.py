"""Клипы (API.md «Клипы», SONAR_1_2_0 §3): `POST /clips/search` — кандидаты YouTube для одной записи.

Вход обязателен. В теле — только `title`, `artists`, `duration_ms`; любое другое поле (путь файла, история, токены,
текст песни) — `400`. Поход в YouTube — не чаще `PER_MINUTE` в минуту и `PER_DAY` в сутки на пользователя; ответ из
кэша (`clips.Searcher`) в лимит не считается.
"""
from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict, Field, field_validator

from .. import clips
from ..events import Device
from .deps import Limiter, device
from .errors import ApiError

router = APIRouter()

PER_MINUTE = 10
PER_DAY = 60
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
        st.clip_limits = (Limiter(limit=PER_MINUTE, window_s=60), Limiter(limit=PER_DAY, window_s=86400))
    return st.clip_searcher, st.clip_limits


@router.post("/clips/search")
async def clips_search(q: ClipQuery, request: Request, dev: Device = Depends(device)):
    api_key = clips.key()
    if not api_key:
        raise ApiError(503, "clip_search_unconfigured", "Поиск клипов не настроен")
    searcher, (minute, day) = _state(request)
    text = clips.query_text(q.title, q.artists)
    cached = searcher.cached(text)
    if cached is None:
        uid = str(dev.user_id)
        if minute.blocked(uid) or day.blocked(uid):
            raise ApiError(429, "clip_search_limit", "Слишком много поисков клипов, попробуй позже",
                           headers={"Retry-After": "60"})
        minute.hit(uid)
        day.hit(uid)
    get = getattr(request.app.state, "clip_get", None) or clips.http_get
    try:
        items = cached if cached is not None else await searcher.search(text, api_key=api_key, get=get)
    except clips.ClipSearchOff:
        raise ApiError(503, "clip_search_unconfigured", "Поиск клипов не настроен") from None
    except clips.ClipSearchQuota:
        raise ApiError(503, "clip_search_quota", "Квота поиска клипов на сегодня кончилась") from None
    except clips.ClipSearchUnavailable:
        raise ApiError(502, "clip_search_unavailable", "YouTube сейчас не отвечает") from None
    return {"items": items, "cached": cached is not None}
