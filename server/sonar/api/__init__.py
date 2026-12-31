"""API сервера под `/api` (SERVER_PROMPT §1): по модулю на раздел API.md, общие ошибки, лимиты и сессия — здесь.

`install(app)` вешает на приложение обработку ошибок, CORS для сайта, лимит запросов на IP и роутеры.
Первые методы (`/health`, `/config`, `/events`) жили в корне — там они остаются алиасами, пока клиенты не переедут.
"""
from __future__ import annotations

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from starlette.middleware.gzip import GZipMiddleware

from . import auth, catalog, clips, community, diag, dm, eq, errors, friends, groups, home, inbox, integrations, lyrics, me, misc, onboarding, pay, playlists, promos, public, reports, rooms, services, share, status, sync, telemetry, updates, web, web_account, web_security, web_support, webhooks
from .. import live
from .deps import API_PER_IP, AUTH_PER_IP, ORDERS_PER_IP, ORDERS_WINDOW_S, WINDOW_S, Limiter, client_ip
from .body_limit import BodyLimit
from .errors import PREFIX, error, is_api

# Из браузера API зовёт только сайт; приложениям CORS не нужен.
SITE_ORIGINS = ["https://try-sonar.ru", "https://www.try-sonar.ru"]


class ApiGZip:
    """gzip только для ответов API: JSON сжимается в 4–8 раз (меньше байт — меньше шансов упереться в обрыв ~16 КБ на
    российских сетях). Сайт сжимает nginx хостинга, файлы сборок, `/api/diag` (мерит размер тел) и `/api/sync/blob/` (части по Range считаются по сырым байтам) — без сжатия."""

    def __init__(self, app, minimum_size: int = 1024):
        self.app = app
        # уровень 6: почти тот же размер, что у 9, в 2–3 раза дешевле — у сервера 25 % vCPU
        self.gzip = GZipMiddleware(app, minimum_size=minimum_size, compresslevel=6)

    async def __call__(self, scope, receive, send):
        path = scope.get("path", "")
        if scope["type"] == "http" and is_api(path) and not path.startswith((PREFIX + "/diag", PREFIX + "/sync/blob/")):
            return await self.gzip(scope, receive, send)
        return await self.app(scope, receive, send)


def install(app: FastAPI) -> None:
    errors.install(app)
    api_limit = Limiter(limit=API_PER_IP, window_s=WINDOW_S)
    auth_limit = Limiter(limit=AUTH_PER_IP, window_s=WINDOW_S)
    order_limit = Limiter(limit=ORDERS_PER_IP, window_s=ORDERS_WINDOW_S)
    app.state.api_limits = (api_limit, auth_limit)
    app.state.catalog_budget = catalog.CatalogBudget()
    app.state.itunes_budget = catalog.CatalogBudget(global_limit=catalog.itunes.PER_MINUTE)
    app.state.order_limit = order_limit
    app.state.eq_preset_publish_limit = Limiter(limit=community.EQ_PUBLISH_PER_MIN, window_s=WINDOW_S)
    app.state.support_limits = web_support.make_limits()     # на аккаунт: обращения, сообщения, загрузки

    @app.middleware("http")
    async def rate_limit(request: Request, call_next):
        path = request.url.path
        if is_api(path) and request.method != "OPTIONS":
            ip = client_ip(request)
            # Строже — только попытки (POST): опрос быстрой ссылки раз в 2 с за 5 минут сюда не упирается.
            post = request.method == "POST"
            # Туда же — смена пароля и удаление аккаунта с сайта: они проверяют пароль, значит, это тоже подбор.
            strict = ((post and (path.startswith((PREFIX + "/auth/", PREFIX + "/web/telegram/")) or
                                 path in (PREFIX + "/pay/orders", PREFIX + "/web/pay/promo/orders",
                                          PREFIX + "/web/pay/promo/quote", PREFIX + "/web/login", PREFIX + "/web/bot-login"))) or
                      (request.method == "PUT" and path == PREFIX + "/web/password") or
                      (request.method == "DELETE" and path == PREFIX + "/web/account"))
            if not api_limit.take(ip) or (strict and not auth_limit.take(ip)):
                return error(429, "too_many", "Слишком много запросов, попробуй через минуту",
                             headers={"Retry-After": str(WINDOW_S)})
            if post and path in (PREFIX + "/pay/orders", PREFIX + "/web/pay/promo/orders") and not order_limit.take(ip):
                return error(429, "too_many_orders", "Слишком много заказов с одного адреса — попробуй через час",
                             headers={"Retry-After": str(ORDERS_WINDOW_S)})
        return await call_next(request)

    # После лимита — значит, снаружи: ответ 429 тоже получает заголовки CORS, и сайт видит ошибку, а не «сбой сети».
    app.add_middleware(CORSMiddleware, allow_origins=SITE_ORIGINS, allow_methods=["GET", "POST", "PUT", "PATCH", "DELETE"],
                       allow_headers=["Authorization", "Content-Type"], max_age=600)
    app.add_middleware(ApiGZip)
    app.add_middleware(BodyLimit)

    for router in (misc.router, status.router, auth.router, me.router, sync.router, services.router, onboarding.router,
                   integrations.router, catalog.router, public.router, updates.router, updates.builds_router, diag.router, lyrics.router, share.router, reports.router,
                   eq.router, clips.router, friends.router, groups.router, playlists.router, rooms.router, dm.router, live.router, home.router, webhooks.router, inbox.router, community.router, pay.router, promos.router, web.router, web_security.router, web_account.router, web_support.router, web_support.files_router, telemetry.router):
        app.include_router(router, prefix=PREFIX)
    app.include_router(misc.router, include_in_schema=False)  # старые пути в корне — алиасы
    app.include_router(updates.downloads)  # файлы сборок — /downloads, вне /api и его лимита
