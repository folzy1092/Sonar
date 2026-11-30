"""Тексты (API.md «Тексты», PACK_1 §5): свой текст на трек, промахи клиентов, правила разбора перезаливов.

Клиент спрашивает `GET /lyrics/<ref>` до lrclib → Genius: есть свой текст (для него или общий) — берёт его, `404` —
ищет как обычно. Промахи — `POST /lyrics/misses` (без пользователя в базе). Перевод строк — `POST /lyrics/translate` (`lyrics_translate.py`). Правила — `GET /lyrics/rules`
(формат `updates/lyrics-rules.json`; файл у клиентов — запасной).
"""
from __future__ import annotations

import json

from fastapi import APIRouter, Depends, Request, Response

from .. import llm, lyrics, lyrics_translate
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


TRANSLATE_BODY_MAX = 128 * 1024


@router.post("/lyrics/translate")
async def lyrics_translate_lines(request: Request, dev: Device = Depends(device)):
    """Перевод и транслитерация строк (PACK_2 §3). Ключа Groq нет — 503 `translate_off` (клиент прячет кнопку)."""
    if not llm.key():
        raise ApiError(503, "translate_off", "Перевод на сервере выключен")
    # тело читаем сами и с пределом: кривой или пропущенный Content-Length не обходит проверку и не роняет 500
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > TRANSLATE_BODY_MAX:
            raise ApiError(413, "too_large", "Слишком большое тело")
    try:
        body = json.loads(raw)
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    if not isinstance(body, dict):
        raise ApiError(400, "bad_json", "Тело — объект")
    try:
        return await lyrics_translate.translate(request.app.state.con, dev.user_id, body.get("lines"), str(body.get("lang") or ""),
                                                chat=getattr(request.app.state, "translate_chat", None))
    except lyrics_translate.TranslateError as err:
        raise ApiError(400, "bad_translate", str(err)) from None
    except lyrics_translate.TranslateLimit:
        raise ApiError(429, "translate_limit", f"Новых переводов на сегодня больше нет — до {lyrics_translate.DAILY_NEW} в сутки") from None
    except llm.LlmOff:
        raise ApiError(503, "translate_off", "Перевод на сервере выключен") from None
    except llm.LlmError as err:
        raise ApiError(502, "translate_failed", f"Перевод не удался: {err}") from None


@router.get("/lyrics/{ref}")
async def lyrics_for(ref: str, request: Request, response: Response, dev: Device = Depends(device)):
    if not lyrics.valid_ref(ref):
        raise ApiError(400, "bad_ref", "Неверная ссылка на трек")
    found = lyrics.for_user(request.app.state.con, ref, dev.user_id)
    if found is None:
        raise ApiError(404, "not_found", "Своего текста у трека нет")
    response.headers["Cache-Control"] = "private, no-store"
    return found
