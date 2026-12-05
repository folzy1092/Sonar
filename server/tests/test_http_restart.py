"""HTTP не живёт «ботом без порта» (FIXES_PROMPT Э1а): упал сам — поднимается заново, остановка по /update — нет."""
import asyncio
from types import SimpleNamespace

import pytest
import uvicorn
from fastapi.testclient import TestClient

from sonar import __main__ as M
from sonar.api import status as api_status
from sonar.config import Settings
from sonar.web import create_app


class FakeServer:
    """Подмена uvicorn.Server: сценарий — что делает каждый вызов serve()."""
    script: list = []
    calls = 0

    def __init__(self, config):
        self.started = False
        self.should_exit = False

    async def serve(self):
        self.started = True          # как uvicorn после привязки порта
        await asyncio.sleep(0.15)    # метка старта успевает заметить started
        step = FakeServer.script[FakeServer.calls]
        FakeServer.calls += 1
        if isinstance(step, BaseException):
            raise step
        result = step() if callable(step) else None
        if asyncio.iscoroutine(result):
            await result


@pytest.fixture
def fake(monkeypatch):
    FakeServer.script, FakeServer.calls = [], 0
    monkeypatch.setattr(uvicorn, "Server", FakeServer)
    monkeypatch.setattr(uvicorn, "Config", lambda *a, **k: None)
    monkeypatch.setattr(api_status, "HTTP", api_status.HttpState())
    return FakeServer


def run(updater, **kw):
    settings = SimpleNamespace(port=0)
    return asyncio.run(asyncio.wait_for(M._serve(None, "127.0.0.1", settings, updater, **kw), 5))


def updater(**kw):
    return SimpleNamespace(api=None, api_restart=False, restarting=False, **kw)


def test_serve_crash_restarts(fake):
    upd = updater()
    # первый раз падает, второй — живёт, пока не пойдёт остановка процесса по /update
    fake.script = [RuntimeError("бум"), lambda: setattr(upd, "restarting", True)]
    run(upd, pause_s=0, pause_max_s=0)
    assert fake.calls == 2
    assert api_status.HTTP.restarts_total == 1 and api_status.HTTP.restarts_24h() == 1
    assert api_status.HTTP.last_start_ms is not None


def test_port_busy_restarts(fake):
    upd = updater()
    fake.script = [SystemExit(1), SystemExit(1), lambda: setattr(upd, "restarting", True)]
    run(upd, pause_s=0, pause_max_s=0)
    assert fake.calls == 3


def test_normal_return_without_restarting_restarts(fake):
    # serve() вернулся штатно, но процесс не останавливают (например, после restart_api, сбросившего флаг): поднять заново
    upd = updater()
    fake.script = [lambda: None, lambda: setattr(upd, "restarting", True)]
    run(upd, pause_s=0, pause_max_s=0)
    assert fake.calls == 2 and api_status.HTTP.restarts_total == 1


def test_stop_by_update_no_restart(fake):
    upd = updater()
    upd.restarting = True            # /update: остановка процесса, HTTP заново не поднимаем
    fake.script = [lambda: None, RuntimeError("не должен вызываться")]
    run(upd, pause_s=0, pause_max_s=0)
    assert fake.calls == 1 and api_status.HTTP.restarts_total == 0


def test_cancel_no_restart(fake):
    async def hang():
        await asyncio.sleep(10)
    fake.script = [lambda: hang()]   # serve() «висит», пока не отменят

    async def go():
        task = asyncio.create_task(M._serve(None, "h", SimpleNamespace(port=0), updater(), pause_s=0, pause_max_s=0))
        await asyncio.sleep(0.3)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    asyncio.run(go())
    assert fake.calls == 1


def test_status_has_rss(con, tmp_path):
    client = TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")
    body = client.get("/api/status").json()
    assert "rss_mb" in body and (body["rss_mb"] is None or body["rss_mb"] > 0)
