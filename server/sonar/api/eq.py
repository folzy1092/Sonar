"""Коррекция наушников AutoEq (API.md «Наушники», PACK_2 §2): поиск модели и её коррекция. Без входа: модель наушников —
не личные данные, а настройка устройства. Лимит на IP — общий для /api и строже на коррекцию (она может идти на GitHub)."""
from __future__ import annotations

from fastapi import APIRouter, Request, Response

from .. import autoeq
from .deps import Limiter, client_ip
from .errors import ApiError

router = APIRouter()

# Коррекций с одного IP в минуту: выбрать модель — пара запросов, а промах кэша — запрос на GitHub.
PROFILE_PER_IP = 20
_profile_limit = Limiter(limit=PROFILE_PER_IP, window_s=60)


def _eq(request: Request) -> autoeq.AutoEq:
    eq = getattr(request.app.state, "autoeq", None)
    if eq is None:
        eq = request.app.state.autoeq = autoeq.AutoEq(request.app.state.settings.data_dir)
    return eq


@router.get("/eq/headphones")
async def headphones_search(request: Request, response: Response, q: str = ""):
    if len(q) > autoeq.QUERY_MAX:
        raise ApiError(400, "bad_query", "Слишком длинный запрос")
    try:
        items = await _eq(request).search(q)
    except autoeq.EqError as err:
        raise ApiError(503, "eq_unavailable", f"База наушников недоступна: {err}") from None
    response.headers["Cache-Control"] = "public, max-age=300"
    return {"items": items}


@router.get("/eq/headphones/{hid}")
async def headphones_profile(hid: str, request: Request, response: Response):
    if not _profile_limit.take(client_ip(request)):
        raise ApiError(429, "too_many", "Слишком много запросов, попробуй через минуту", headers={"Retry-After": "60"})
    try:
        found = await _eq(request).profile(hid)
    except autoeq.EqError as err:
        raise ApiError(502, "eq_upstream", f"Коррекция не загрузилась: {err}") from None
    if found is None:
        raise ApiError(404, "not_found", "Такой модели нет")
    response.headers["Cache-Control"] = "public, max-age=86400"
    return found
