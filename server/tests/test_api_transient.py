"""X05. Реальные файлы SQLite создаются только во временном каталоге теста."""
import asyncio
import sqlite3

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from starlette.requests import ClientDisconnect

from sonar.api import errors
from sonar.db import tx


def test_locked_writer_returns_retry_after_without_replaying_body(tmp_path):
    path = tmp_path / "locked.sqlite"
    first = sqlite3.connect(path, isolation_level=None)
    second = sqlite3.connect(path, isolation_level=None, timeout=0, check_same_thread=False)
    first.execute("CREATE TABLE drafts (id TEXT PRIMARY KEY)")
    app = FastAPI()
    errors.install(app)
    calls = []

    @app.post("/api/write")
    async def write():
        calls.append(1)
        with tx(second):
            second.execute("INSERT INTO drafts VALUES ('draft')")
        return {"ok": True}

    try:
        with TestClient(app, raise_server_exceptions=False) as client:
            with tx(first):
                r = client.post("/api/write")
                assert r.status_code == 503
                assert r.json()["error"]["code"] == "database_busy"
                assert r.headers["Retry-After"] == "1"
                assert not second.in_transaction and len(calls) == 1
            assert client.post("/api/write").json() == {"ok": True}
            assert first.execute("SELECT count(*) FROM drafts").fetchone() == (1,)
    finally:
        first.close()
        second.close()


@pytest.mark.parametrize(("exc","status","code"), [
    (TimeoutError,504,"timeout"), (ClientDisconnect,499,"cancelled"),
])
def test_interrupted_api_response_is_stable(exc, status, code):
    app = FastAPI()
    errors.install(app)

    @app.get("/api/read")
    @app.get("/other")
    async def fail():
        raise exc("PRIVATE_SENTINEL")

    with TestClient(app, raise_server_exceptions=False) as client:
        r = client.get("/api/read")
        assert r.status_code == status
        assert r.json()["error"]["code"] == code
        assert "SENTINEL" not in r.text
        assert client.get("/other").status_code == 500


def test_programming_error_is_not_a_retryable_lock_and_task_cancellation_propagates():
    app = FastAPI()
    errors.install(app)

    @app.get("/api/failure")
    async def broken():
        raise sqlite3.OperationalError("no such table")

    with TestClient(app, raise_server_exceptions=False) as client:
        assert client.get("/api/failure").status_code == 500
    assert asyncio.CancelledError not in app.exception_handlers
