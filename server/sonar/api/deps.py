"""Общие зависимости API: IP клиента за прокси, лимит запросов, сессия `Bearer`."""
from __future__ import annotations

import asyncio
import time
from contextlib import contextmanager

from fastapi import Request

from ..accounts import RateLimit
from ..admin.web import _ip
from .. import bans, sessions
from ..db import tx
from ..events import Device, session_device
from .errors import ApiError

# Все запросы к /api с одного IP за минуту и отдельно, строже, — к /api/auth/* (перебор паролей и регистраций).
WINDOW_S = 60
API_PER_IP = 300
AUTH_PER_IP = 20
# новых заказов оплаты с одного IP в час: заказ — запрос к Platega, перебор @username им не устроить
ORDERS_PER_IP = 10
ORDERS_WINDOW_S = 3600
# Сколько IP держать в памяти, прежде чем вычистить тех, кто давно не заходил (≤150 МБ на процесс, SPEC §3.2).
PRUNE_AT = 5000


class Limiter(RateLimit):
    """`RateLimit` из accounts.py, который сам себя чистит: на открытом порту адресов может быть сколько угодно."""

    def take(self, key: str) -> bool:
        """Учесть запрос; → False, если лимит уже исчерпан (тогда запрос не считается)."""
        if self.blocked(key):
            return False
        if len(self.hits) >= PRUNE_AT:
            self.prune()
        self.hit(key)
        return True

    def prune(self) -> None:
        t = time.monotonic()
        for k in [k for k, q in self.hits.items() if not q or t - q[-1] > self.window]:
            del self.hits[k]


def client_ip(request: Request) -> str:
    """IP клиента: заголовкам прокси верим только от SONAR_TRUSTED_PROXIES (admin/web.py `_ip`)."""
    return _ip(request)


def bearer(request: Request) -> str | None:
    auth = request.headers.get("authorization", "")
    if not auth.lower().startswith("bearer "):
        return None
    return auth[7:].strip() or None


def banned_error(ban: bans.Ban) -> ApiError:
    """403 `account_banned` с причиной и сроком: приложение выходит из аккаунта и показывает «учётная запись заблокирована»."""
    return ApiError(403, "account_banned", bans.message(ban), extra={"until": ban.until, "reason": ban.reason})


def _reject(con, token: str | None) -> ApiError:
    """Сессии нет: если токен настоящий, но аккаунт заблокирован, — говорим об этом, иначе обычный 401."""
    ban = bans.of_token(con, sessions._h(token)) if token else None
    return banned_error(ban) if ban else ApiError(401, "unauthorized", "Нет или неверная сессия")


async def device(request: Request) -> Device:
    """Зависимость FastAPI: сессия клиента → пользователь и устройство, иначе 401 (заблокирован — 403)."""
    token = bearer(request)
    dev = session_device(request.app.state.con, token) if token else None
    if dev is not None and dev.platform == sessions.WEB_PLATFORM:
        dev = None   # токен браузера живёт только в cookie и только на /api/web/*, как Bearer он не годится
    if dev is None:
        raise _reject(request.app.state.con, token)
    return dev



async def session(request: Request) -> sessions.Session:
    """Зависимость FastAPI: сессия клиента целиком (id, создана когда) — для /me и устройств; иначе 401."""
    token = bearer(request)
    con = request.app.state.con
    s = sessions.by_token(con, token) if token else None
    if s is not None and s.platform == sessions.WEB_PLATFORM:
        s = None     # токен браузера как Bearer не годится (см. `device`)
    if s is None:
        raise _reject(con, token)
    sessions.seen(con, s)
    return s


@contextmanager
def session_write(request: Request, expected: sessions.Session):
    """Сессию могли заменить, пока читали тело. Перепроверяем в транзакции записи."""
    con = request.app.state.con
    with tx(con):
        token = bearer(request)
        if not token or sessions.app_session(con, token) != expected:
            raise ApiError(401, "unauthorized", "Сессия завершена")
        yield con


def _keep(request: Request, coro) -> None:
    """Фоновая задача (живое событие, пуш): ссылка на неё держится в `app.state`, чтобы её не собрал сборщик мусора,
    а ошибка не потерялась в «Task exception was never retrieved»."""
    pending = request.app.state.__dict__.setdefault("bg_tasks", set())
    task = asyncio.ensure_future(coro)
    pending.add(task)
    task.add_done_callback(lambda t: (pending.discard(t), None if t.cancelled() else t.exception()))
