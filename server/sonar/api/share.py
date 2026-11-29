"""Короткие ссылки «Поделиться» (API.md «Ссылки», PACK_1 §2): `POST /share` выдаёт код, `GET /share/{code}` — данные
для страницы трека сайта. Страницу `/t/<код>` с превью трека отдаёт `web.py` (`install_site`)."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response

from .. import shares
from ..events import Device
from .deps import device
from .errors import ApiError

router = APIRouter()


@router.post("/share")
async def share_create(request: Request, dev: Device = Depends(device)):
    if int(request.headers.get("content-length") or 0) > shares.BODY_MAX:
        raise ApiError(413, "too_large", "Слишком большое тело")
    try:
        body = await request.json()
    except ValueError:
        raise ApiError(400, "bad_json", "Тело — JSON") from None
    try:
        code = shares.create(request.app.state.con, dev.user_id, body)
    except shares.ShareError as err:
        raise ApiError(400, "bad_share", str(err)) from None
    return {"code": code, "url": shares.url(code)}


@router.get("/share/{code}")
async def share_get(code: str, request: Request, response: Response):
    data = shares.get(request.app.state.con, code)
    if data is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    response.headers["Cache-Control"] = "public, max-age=300"
    return {"v": shares.VERSION, **data}
