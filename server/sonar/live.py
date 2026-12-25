"""Живые события по WebSocket — один общий модуль для ЛС и комнат (DM.md §2, ROOMS.md §3).

Устройство держит одно соединение `WS /api/live` (сессия — заголовком `Authorization: Bearer` или первым сообщением
`{"type": "auth", "token": …}`, чтобы токен не попадал в журнал адресов). Сервер шлёт события `{type, …}`:
`dm.message`, `dm.edit`, `dm.delete`, `dm.read`, `group.message`, `group.edit`, `group.delete`, `friend.request`, `room.state`, `room.error`, `room.suggested`, `room.invite`, `pong`.
Клиент шлёт `ping {t0}` (часы для комнат: ответ `pong {t0, server_ts}`) и сообщения каналов (`room.*` — `rooms.py`).

Хаб в памяти процесса: пользователь → соединения, канал (`room:<id>`) → соединения. На Velt один процесс, поэтому без
брокера. Пределы: соединений на пользователя `PER_USER`, всего `TOTAL`, сообщение клиента до `MSG_MAX` байт, не чаще
`RATE` в секунду (лишнее — закрываем 1008); кадр больше `MSG_MAX` uvicorn не принимает вовсе (`ws_max_size` в
`__main__.py`). Сессию сверяем на каждом `ping` и раз в `RECHECK_S`: вышли со всех устройств / бан — закрываем 4401.
"""
from __future__ import annotations

import asyncio
import json
import logging
import time
from collections import defaultdict, deque
from typing import Awaitable, Callable

from fastapi import APIRouter, WebSocket, WebSocketDisconnect

from . import rooms, sessions
from .db import now_ms

log = logging.getLogger("sonar.live")

PER_USER = 5
TOTAL = 300
MSG_MAX = 8 * 1024
RATE = 20
AUTH_WAIT_S = 10
SEND_TIMEOUT_S = 5
RECHECK_S = 60       # раз в столько сверяем сессию: вышли со всех устройств или забанили — соединение рвём


class Conn:
    def __init__(self, ws: WebSocket, user_id: str, device_id: str, session_id: str = ""):
        self.ws, self.user_id, self.device_id, self.session_id = ws, user_id, device_id, session_id
        self.channels: set[str] = set()
        self.room_transport: dict[str, int] = {}
        self.hits: deque[float] = deque()

    async def send(self, event: dict) -> bool:
        try:
            await asyncio.wait_for(self.ws.send_text(json.dumps(event, ensure_ascii=False)), SEND_TIMEOUT_S)
            return True
        except Exception:  # noqa: BLE001 — оборванное соединение: снимется в `finally` у его цикла
            return False


Handler = Callable[[Conn, dict], Awaitable[None]]


class Hub:
    def __init__(self) -> None:
        self.users: dict[str, set[Conn]] = defaultdict(set)
        self.channels: dict[str, set[Conn]] = defaultdict(set)
        self.handlers: dict[str, Handler] = {}
        self.on_leave: list[Callable[[Conn], Awaitable[None]]] = []
        self.pending = 0     # приняты, но ещё без входа: тоже в пределе TOTAL
        self.room_timers: dict[str, asyncio.Task] = {}               # комната → отсчёт «хоста нет» (rooms.watch)
        self.room_hits: dict[tuple[str, str], deque[float]] = {}     # (комната, пользователь) → время последних операций
        self.handle("room.", rooms.handle)           # комнаты — sonar/rooms.py
        self.on_leave.append(rooms.on_leave)

    def online(self, user_id: str) -> bool:
        return bool(self.users.get(user_id))

    def count(self) -> int:
        return sum(len(s) for s in self.users.values())

    def handle(self, prefix: str, fn: Handler) -> None:
        """Сообщения клиента с `type`, начинающимся на `prefix` (например `room.`), — в `fn`."""
        self.handlers[prefix] = fn

    def add(self, conn: Conn) -> None:
        self.users[conn.user_id].add(conn)

    def remove(self, conn: Conn) -> None:
        self.users[conn.user_id].discard(conn)
        if not self.users[conn.user_id]:
            del self.users[conn.user_id]
        for ch in list(conn.channels):
            self.leave(conn, ch)

    def join(self, conn: Conn, channel: str) -> None:
        conn.channels.add(channel)
        self.channels[channel].add(conn)

    def leave(self, conn: Conn, channel: str) -> None:
        conn.channels.discard(channel)
        conn.room_transport.pop(channel, None)
        self.channels[channel].discard(conn)
        if not self.channels[channel]:
            self.channels.pop(channel, None)

    async def to_users(self, user_ids, event: dict) -> int:
        """Событие всем соединениям этих пользователей; → сколько доставлено."""
        targets = [c for u in set(user_ids) for c in list(self.users.get(u, ()))]
        sent = await asyncio.gather(*(c.send(event) for c in targets)) if targets else []
        return sum(1 for ok in sent if ok)

    async def to_channel(self, channel: str, event: dict) -> int:
        targets = list(self.channels.get(channel, ()))
        sent = await asyncio.gather(*(c.send(event) for c in targets)) if targets else []
        return sum(1 for ok in sent if ok)


def session_alive(con, conn: Conn) -> bool:
    """Сессия соединения жива и пользователь не забанен (то же условие, что у `sessions.by_token`)."""
    return con.execute("SELECT 1 FROM sessions s JOIN users u ON u.id = s.user_id WHERE s.id = ? AND u.banned = 0",
                       (conn.session_id,)).fetchone() is not None


def _rate_ok(conn: Conn) -> bool:
    t = time.monotonic()
    while conn.hits and t - conn.hits[0] > 1:
        conn.hits.popleft()
    if len(conn.hits) >= RATE:
        return False
    conn.hits.append(t)
    return True


router = APIRouter()


async def _auth(ws: WebSocket) -> sessions.Session | None:
    con = ws.app.state.con
    auth = ws.headers.get("authorization", "")
    token = auth[7:].strip() if auth.lower().startswith("bearer ") else None
    if not token:
        try:
            first = json.loads(await asyncio.wait_for(ws.receive_text(), AUTH_WAIT_S))
        except Exception:  # noqa: BLE001 — молчит, мусор, оборвался — не пускаем
            return None
        token = first.get("token") if isinstance(first, dict) and first.get("type") == "auth" else None
    return sessions.app_session(con, token) if isinstance(token, str) and token else None


@router.websocket("/live")
async def live(ws: WebSocket):
    hub: Hub = ws.app.state.hub
    if hub.count() + hub.pending >= TOTAL:
        await ws.close(code=4429)
        return
    hub.pending += 1
    try:
        await ws.accept()
        s = await _auth(ws)
    finally:
        hub.pending -= 1
    if s is None:
        await ws.close(code=4401)
        return
    if len(hub.users.get(s.user_id, ())) >= PER_USER or hub.count() >= TOTAL:
        await ws.close(code=4429)
        return
    con = ws.app.state.con
    conn = Conn(ws, s.user_id, s.device_id, s.id)
    hub.add(conn)
    await conn.send({"type": "hello", "server_ts": now_ms()})
    try:
        while True:
            try:
                raw = await asyncio.wait_for(ws.receive_text(), RECHECK_S)
            except TimeoutError:
                if not session_alive(con, conn):
                    await ws.close(code=4401)
                    return
                continue
            except KeyError:                     # бинарный кадр: протокол только текстовый
                await ws.close(code=1003)
                return
            if len(raw.encode()) > MSG_MAX or not _rate_ok(conn):
                await ws.close(code=1008)
                return
            try:
                msg = json.loads(raw)
            except ValueError:
                continue
            if not isinstance(msg, dict) or not isinstance(msg.get("type"), str):
                continue
            kind = msg["type"]
            if kind == "ping":
                # клиенты пингуют раз в 20–25 с — заодно сверяем сессию
                if not session_alive(con, conn):
                    await ws.close(code=4401)
                    return
                await conn.send({"type": "pong", "t0": msg.get("t0"), "server_ts": now_ms()})
                continue
            for prefix, fn in hub.handlers.items():
                if kind.startswith(prefix):
                    try:
                        await fn(conn, msg)
                    except Exception:  # noqa: BLE001 — ошибка обработчика не рвёт соединение
                        log.exception("live: обработчик %s упал", kind)
                    break
    except WebSocketDisconnect:
        pass
    finally:
        hub.remove(conn)
        for fn in hub.on_leave:
            try:
                await fn(conn)
            except Exception:  # noqa: BLE001
                log.exception("live: on_leave упал")
