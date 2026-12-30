"""Потолок на тело запроса под `/api`: тело читают по кускам и обрывают на пределе, а не копят в памяти целиком.

Маршруты со своим, более точным пределом (пачка синхронизации, загрузка в поддержку) здесь только не мешаются:
у них потолок выше общего. Остальные получают `DEFAULT_MAX`, этого хватает на любой JSON запроса.
"""
from __future__ import annotations

import json

from .errors import PREFIX, is_api

DEFAULT_MAX = 1024 * 1024
# путь (префикс) → потолок; загрузка файла в поддержку считает свой предел сама (до 100 МБ) — её не трогаем
LARGER = (
    (PREFIX + "/sync/", 6 * 1024 * 1024),
    (PREFIX + "/plays/import", 6 * 1024 * 1024),
)
# Reports have independent UTF-8 and wire limits; normal log text escapes up to twofold
# in JSON (quotes, slashes, newlines), plus bounded envelope metadata.
REPORT_LOG_MAX = 2 * 1024 * 1024
REPORT_BODY_MAX = 2 * REPORT_LOG_MAX + 16 * 1024
EXACT = {PREFIX + "/community/eq-presets": 1024, PREFIX + "/reports": REPORT_BODY_MAX,
         PREFIX + "/catalog/import": 16 * 1024, PREFIX + "/catalog/search": 4 * 1024}
SKIP_SUFFIX = "/support/uploads"


def limit_for(path: str) -> int | None:
    """Потолок для пути; `None` — не ограничивать (у маршрута свой счёт по кускам)."""
    if path.endswith(SKIP_SUFFIX):
        return None
    for prefix, cap in LARGER:
        if path.startswith(prefix):
            return cap
    return EXACT.get(path, DEFAULT_MAX)


BODY = json.dumps({"error": {"code": "too_large", "message": "Тело запроса слишком большое"}}, ensure_ascii=False).encode()


class BodyLimit:
    """ASGI-обёртка над `receive`: превысили потолок — сразу отвечаем 413 `too_large` (обычный ответ API), а приложению
    отдаём «клиент ушёл», чтобы оно перестало читать. Исключение из `receive` не годится: промежуточные
    слои Starlette читают тело вне обработчика ошибок маршрута."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not is_api(scope.get("path", "")):
            return await self.app(scope, receive, send)
        cap = limit_for(scope["path"])
        if cap is None:
            return await self.app(scope, receive, send)
        received = 0
        started = refused = False
        try:
            declared = int(dict(scope["headers"]).get(b"content-length") or 0)
        except ValueError:
            declared = 0

        async def refuse():
            nonlocal refused
            refused = True
            if not started:
                await send({"type": "http.response.start", "status": 413,
                            "headers": [(b"content-type", b"application/json"), (b"content-length", str(len(BODY)).encode()),
                                        (b"connection", b"close")]})
                await send({"type": "http.response.body", "body": BODY})

        async def limited():
            nonlocal received
            if refused:
                return {"type": "http.disconnect"}
            if declared > cap:
                await refuse()
                return {"type": "http.disconnect"}
            message = await receive()
            if message["type"] == "http.request":
                received += len(message.get("body", b""))
                if received > cap:
                    await refuse()
                    return {"type": "http.disconnect"}
            return message

        async def guarded(message):
            nonlocal started
            if refused:
                return
            if message["type"] == "http.response.start":
                started = True
            await send(message)

        try:
            await self.app(scope, limited, guarded)
        except Exception:
            # приложение споткнулось о «клиент ушёл», которого мы же ему и показали; ответ 413 уже отправлен
            if not refused:
                raise
