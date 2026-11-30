"""Короткие ссылки «Поделиться» (API.md «Ссылки», PACK_1 §2): `POST /share` выдаёт код, `GET /share/{code}` — данные
для страницы трека сайта, `GET /share/p/{code}` — снимок плейлиста или альбома (PACK_2 §7). Страницу `/t/<код>` с превью трека отдаёт `web.py` (`install_site`)."""
from __future__ import annotations

import json

from fastapi import APIRouter, Depends, Request, Response

from .. import list_shares, shares
from ..events import Device
from .deps import device
from .errors import ApiError

router = APIRouter()


@router.post("/share")
async def share_create(request: Request, dev: Device = Depends(device)):
    """Трек — объект длинной ссылки (до 8 КБ); `kind: playlist | album` — снимок для `/p/<код>` (до 256 КБ)."""
    # тело читаем сами и с пределом: кривой или пропущенный Content-Length не обходит проверку
    try:
        declared = int(request.headers.get("content-length") or 0)
    except ValueError:
        raise ApiError(400, "bad_length", "Кривой Content-Length") from None
    if declared > list_shares.BODY_MAX:
        raise ApiError(413, "too_large", "Слишком большое тело")
    raw = bytearray()
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > list_shares.BODY_MAX:
            raise ApiError(413, "too_large", "Слишком большое тело")
    try:
        body = json.loads(raw)
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    con = request.app.state.con
    if isinstance(body, dict) and "kind" in body:
        try:
            code = list_shares.create(con, dev.user_id, body)
        except shares.ShareError as err:
            raise ApiError(400, "bad_share", str(err)) from None
        except list_shares.ListShareLimit:
            raise ApiError(429, "share_limit", f"Новых ссылок на плейлисты на сегодня больше нет — до {list_shares.DAILY_NEW} в сутки") from None
        return {"code": code, "url": list_shares.url(code)}
    if len(raw) > shares.BODY_MAX:
        raise ApiError(413, "too_large", "Слишком большое тело")
    try:
        code = shares.create(con, dev.user_id, body)
    except shares.ShareError as err:
        raise ApiError(400, "bad_share", str(err)) from None
    return {"code": code, "url": shares.url(code)}


@router.get("/share/p/{code}")
async def share_list_get(code: str, request: Request, response: Response):
    data = list_shares.get(request.app.state.con, code)
    if data is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    response.headers["Cache-Control"] = "public, max-age=300"
    return {"v": shares.VERSION, **data}


@router.get("/share/{code}")
async def share_get(code: str, request: Request, response: Response):
    data = shares.get(request.app.state.con, code)
    if data is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    response.headers["Cache-Control"] = "public, max-age=300"
    return {"v": shares.VERSION, **data}
