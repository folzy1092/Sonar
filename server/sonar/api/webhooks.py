"""Вебхуки (API.md «Вебхуки», PACK_2 §8). Логика и защита — `sonar/webhooks.py`."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request, Response

from .. import webhooks
from ..sessions import Session
from .auth import body
from .deps import session
from .errors import ApiError

router = APIRouter()


def _hooks(request: Request) -> webhooks.Webhooks:
    return request.app.state.webhooks


@router.get("/webhooks")
async def list_hooks(request: Request, s: Session = Depends(session)):
    return {"items": _hooks(request).list(s.user_id), "max": webhooks.MAX_PER_USER, "events": list(webhooks.EVENTS)}


@router.post("/webhooks")
async def create(request: Request, s: Session = Depends(session)):
    data = await body(request)
    hooks = _hooks(request)
    try:
        url = webhooks.check_url(data.get("url"))
        await webhooks.resolve_check(url, hooks.lookup)
        hook, secret = hooks.create(s.user_id, url, data.get("events"))
    except webhooks.WebhookError as err:
        raise ApiError(400, "bad_webhook", str(err)) from None
    except webhooks.LimitReached:
        raise ApiError(409, "webhooks_limit", f"Вебхуков — не больше {webhooks.MAX_PER_USER}") from None
    # секрет — только в этом ответе, дальше его не видно нигде
    return {**hook, "secret": secret}


@router.delete("/webhooks/{hook_id}", status_code=204)
async def delete(hook_id: str, request: Request, s: Session = Depends(session)):
    if not _hooks(request).delete(s.user_id, hook_id):
        raise ApiError(404, "not_found", "Нет такого вебхука")
    return Response(status_code=204)


@router.post("/webhooks/{hook_id}/test")
async def test(hook_id: str, request: Request, s: Session = Depends(session)):
    hooks = _hooks(request)
    try:
        res = await hooks.test(s.user_id, hook_id)
    except webhooks.TooSoon:
        raise ApiError(429, "too_many", f"Проверять — не чаще раза в {webhooks.TEST_GAP_S} с") from None
    if res is None:
        raise ApiError(404, "not_found", "Нет такого вебхука")
    return {"ok": res.ok, "status": res.status, "error": res.error, "webhook": hooks.get(s.user_id, hook_id)}
