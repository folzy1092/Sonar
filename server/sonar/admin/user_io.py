"""Private connections for admin user screens; anonymous stage timings, never request URLs or form data."""
from __future__ import annotations

import asyncio
import logging
import secrets
import sqlite3
import time
from collections.abc import Callable, Iterator
from contextlib import closing, contextmanager
from contextvars import ContextVar
from functools import wraps
from pathlib import Path
from typing import TypeVar

Result = TypeVar("Result")

log = logging.getLogger("sonar.admin.timing")
_times = ContextVar("admin_user_timings", default=None)


@contextmanager
def stage(label: str) -> Iterator[None]:
    start = time.perf_counter()
    try:
        yield
    finally:
        timings = _times.get()
        if timings is not None:
            timings[label] = (time.perf_counter() - start) * 1000


def timed(route: str):
    """Fixed labels; never trust an inbound correlation id or include the configured admin prefix."""
    def decorate(fn):
        @wraps(fn)
        async def wrapper(request, *args, **kwargs):
            label = route
            if label == "action":
                action = kwargs.get("action")
                if action not in ("sub", "revoke_sub"):
                    return await fn(request, *args, **kwargs)
                label = "POST users/{id}/" + action
            rid, times = secrets.token_hex(8), {}
            if "sonar.access_verify_ms" in request.scope:
                times["access_verify"] = request.scope["sonar.access_verify_ms"]
            token = _times.set(times)
            response = None
            try:
                with stage("app"):
                    response = await fn(request, *args, **kwargs)
                response.headers["X-Request-ID"] = rid
                response.headers["Server-Timing"] = ", ".join(f"{key};dur={value:.2f}" for key, value in times.items())
                return response
            finally:
                _times.reset(token)
                log.info("rid=%s route=%s status=%s timings_ms=%s", rid, label,
                         response.status_code if response is not None else 500,
                         " ".join(f"{k}:{v:.2f}" for k, v in times.copy().items()))
        return wrapper
    return decorate


async def run_db(con: sqlite3.Connection, work: Callable[..., Result], *args, write: bool = False) -> Result:
    """Never use the shared connection from a worker: nested transactions there would share ownership."""
    path = con.execute("PRAGMA database_list").fetchone()[2]
    if not path:  # Private :memory: has no other connection; used by unit tests/embedded demo.
        return work(con, *args)
    uri = Path(path).as_uri() + ("?mode=rw" if write else "?mode=ro")

    def run():
        with closing(sqlite3.connect(uri, uri=True, isolation_level=None, timeout=1.5)) as local:
            local.row_factory = sqlite3.Row
            local.execute("PRAGMA foreign_keys=ON")
            return work(local, *args)
    return await asyncio.to_thread(run)
