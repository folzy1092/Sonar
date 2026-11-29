"""Тексты (API.md «Тексты», PACK_1 §5): свой текст на трек, промахи клиентов, правила разбора перезаливов.

Клиент спрашивает `GET /lyrics/<ref>` до lrclib → Genius: есть свой текст (для него или общий) — берёт его, `404` —
ищет как обычно. Промахи — `POST /lyrics/misses` (без пользователя в базе). Правила — `GET /lyrics/rules`
(формат `updates/lyrics-rules.json`; файл у клиентов — запасной).
"""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response

from .. import lyrics
from ..events import Device
from .deps import device
from .errors import ApiError

router = APIRouter()


@router.get("/lyrics/rules")
async def lyrics_rules(request: Request, response: Response):
    response.headers["Cache-Control"] = "public, max-age=300"
    return lyrics.rules(request.app.state.con)


@router.post("/lyrics/misses")
async def lyrics_misses(request: Request, dev: Device = Depends(device)):
    try:
        body = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    items = body.get("misses") if isinstance(body, dict) else None
    if not isinstance(items, list):
        raise ApiError(400, "bad_misses", "Нужно поле misses — список")
    if len(items) > lyrics.MISSES_MAX:
        raise ApiError(400, "too_many", f"Не больше {lyrics.MISSES_MAX} за раз")
    return {"accepted": lyrics.add_misses(request.app.state.con, items)}


@router.get("/lyrics/{ref}")
async def lyrics_for(ref: str, request: Request, response: Response, dev: Device = Depends(device)):
    if not lyrics.valid_ref(ref):
        raise ApiError(400, "bad_ref", "Неверная ссылка на трек")
    found = lyrics.for_user(request.app.state.con, ref, dev.user_id)
    if found is None:
        raise ApiError(404, "not_found", "Своего текста у трека нет")
    response.headers["Cache-Control"] = "private, no-store"
    return found
