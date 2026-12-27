"""Короткие ссылки «Поделиться» (API.md «Ссылки», PACK_1 §2): `POST /share` выдаёт код, `GET /share/{code}` — данные
для страницы трека сайта, `GET /share/p/{code}` — снимок плейлиста или альбома (PACK_2 §7). Страницу `/t/<код>` с превью трека отдаёт `web.py` (`install_site`)."""
from __future__ import annotations

import json

from fastapi import APIRouter, Depends, Request, Response

from .. import list_shares, shares
from ..events import Device
from ..sessions import Session
from .deps import client_ip, device, session
from .public import viewer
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


@router.get("/share/p/{code}/track/{ref}")
async def list_track_get(code: str, ref: str, request: Request, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    data = list_shares.track_share(request.app.state.con, code, ref)
    if data is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    return data


@router.post("/share/p/lookup")
async def share_list_lookup(body: dict, request: Request, response: Response, s: Session = Depends(session)):
    response.headers["Cache-Control"] = "private, no-store"
    source = list_shares.source_of(body)
    if source is None:
        return {"code": None}
    con = request.app.state.con
    row = con.execute("SELECT code FROM list_shares WHERE user_id = ? AND source = ?", (s.user_id, source)).fetchone()
    return {"code": row["code"] if row and not list_shares.unavailable(con, row["code"]) else None}


@router.head("/share/p/{code}")
async def share_list_head(code: str, request: Request):
    reason = list_shares.unavailable(request.app.state.con, code)
    return Response(status_code=reason[0] if reason else 200, headers={"Cache-Control": "no-store"})


@router.delete("/share/p/{code}")
async def share_list_retire(code: str, request: Request, reason: str = "closed", s: Session = Depends(session)):
    if not list_shares.retire(request.app.state.con, s.user_id, code, reason):
        raise ApiError(404, "not_found", "Такой ссылки нет")
    return {"ok": True}


@router.get("/share/p/{code}")
async def share_list_get(code: str, request: Request, response: Response):
    data = list_shares.get(request.app.state.con, code)
    if data is None:
        status, reason = list_shares.unavailable(request.app.state.con, code) or (404, "not_found")
        raise ApiError(status, reason, "Ссылка недоступна", headers={"Cache-Control": "no-store"})
    # открытие для «Вместе»: вошедший — по пользователю, гость — по IP; раз в сутки на пару, владелец не считается
    con = request.app.state.con
    who = viewer(request)
    list_shares.record_open(con, code, f"u:{who}" if who else f"ip:{client_ip(request)}")
    response.headers["Cache-Control"] = "private, no-store"
    return {"v": shares.VERSION, **data}


@router.post("/share/p/{code}/saved")
async def share_list_saved(code: str, request: Request, s: Session = Depends(session)):
    """Клиент говорит, что пользователь сохранил снимок к себе: раз на пользователя, свой снимок не считается."""
    counted = list_shares.record_save(request.app.state.con, code, s.user_id)
    if counted is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    return {"ok": True, "counted": counted}


@router.get("/share/{code}")
async def share_get(code: str, request: Request, response: Response):
    data = shares.get(request.app.state.con, code)
    if data is None:
        raise ApiError(404, "not_found", "Такой ссылки нет")
    response.headers["Cache-Control"] = "public, max-age=300"
    return {"v": shares.VERSION, **data}
