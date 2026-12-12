"""Соединение SQLite одно на весь сервер: синхронную ручку или зависимость FastAPI гоняет в пуле потоков, и два таких
запроса разом валят `sqlite3.InterfaceError: bad parameter or other API misuse` (500 на /api/inbox, 2026-12-12).
Поэтому всё, что FastAPI вызывает сам, — `async def`. Исключения — функции, которые к базе не ходят."""
import inspect

from fastapi.routing import APIRoute, APIWebSocketRoute

from sonar.config import Settings
from sonar.web import create_app

# не трогают базу: только заголовки и настройки
SYNC_OK = {"same_origin"}


def _calls(dependant):
    yield dependant.call
    for sub in dependant.dependencies:
        yield from _calls(sub)


def _routes(routes):
    """Все ручки, включая вложенные роутеры (новый FastAPI заворачивает их в `_IncludedRouter`) и `Mount`."""
    for r in routes:
        if isinstance(r, (APIRoute, APIWebSocketRoute)):
            yield r
            continue
        inner = getattr(r, "original_router", None) or getattr(r, "router", None) or getattr(r, "app", None)
        sub = getattr(inner, "routes", None) or getattr(r, "routes", None)
        if sub:
            yield from _routes(sub)


def test_handlers_and_dependencies_are_async(con, tmp_path):
    app = create_app(con, Settings(data_dir=tmp_path))
    bad = set()
    seen = 0
    for route in _routes(app.router.routes):
        seen += 1
        for call in _calls(route.dependant):
            if call is None:
                continue
            fn = getattr(call, "__call__", call) if not inspect.isfunction(call) else call
            if inspect.iscoroutinefunction(fn) or getattr(call, "__name__", "") in SYNC_OK:
                continue
            bad.add(f"{route.path}: {getattr(call, '__module__', '?')}.{getattr(call, '__qualname__', call)}")
    assert seen > 100, f"обход нашёл только {seen} ручек — тест слепой"
    assert not bad, "синхронные ручки/зависимости уходят в пул потоков:\n" + "\n".join(sorted(bad))
