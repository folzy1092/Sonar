"""Только TestClient, временная БД и подменённый Telegram."""
import asyncio
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi.testclient import TestClient

from sonar.api import agent_reports
from sonar.config import Settings
from sonar.logs import LogGroup, REPORT_TOPIC
from sonar.web import create_app

PATH = "/api/agent-reports"
TOKEN = "local-test-report-token-" * 2
AUTH = {"Authorization": "Bearer " + TOKEN}
DATA = {"id": "build-123", "agent": "Build", "text": "Готово\n<b>Проверки прошли</b>"}


@pytest.fixture
def client(con, tmp_path, monkeypatch):
    monkeypatch.setenv("SONAR_AGENT_REPORT_TOKEN", TOKEN)
    app = create_app(con, Settings(data_dir=tmp_path))
    return TestClient(app)


def test_private_token_only(client, monkeypatch):
    for headers in ({}, {"Authorization": "Bearer wrong"}):
        assert client.post(PATH, json=DATA, headers=headers).status_code == 401
    for secret in ("", "short"):
        monkeypatch.setenv("SONAR_AGENT_REPORT_TOKEN", secret)
        assert client.post(PATH, json=DATA, headers=AUTH).status_code == 404


@pytest.mark.parametrize("patch", [{"chat_id": 42}, {"id": ""}, {"target": "other"}, {"text": " "},
                                   {"text": TOKEN}, {"text": "x"*3001}, {"agent": "bad\nname"}, {"text": 3}])
def test_invalid_report(client, con, patch):
    assert client.post(PATH, headers=AUTH, json={**DATA, **patch}).status_code == 400
    assert not con.execute("SELECT 1 FROM agent_report_receipts").fetchone()


def test_limit_and_log(client, caplog):
    caplog.set_level("INFO", logger="sonar.agent_reports")
    assert client.post(PATH, headers=AUTH, json={**DATA, "text": "x"*26000}).status_code == 413
    for i in range(10):
        assert client.post(PATH, headers=AUTH, json={**DATA, "id": str(i)}).status_code == 200
    assert client.post(PATH, headers=AUTH, json=DATA).status_code == 429
    assert "Готово" in caplog.text and TOKEN not in caplog.text
    assert all("\n" not in r.message for r in caplog.records if r.name == "sonar.agent_reports")


@pytest.mark.parametrize("target", ["owner", "group"])
def test_receipt_and_destination(client, con, caplog, target):
    bot = AsyncMock()
    logs = LogGroup(bot, con, -123, owner_id=42)
    logs.thread = AsyncMock(return_value=16)
    client.app.state.on_agent_report = logs.agent_report
    data = {**DATA, "target": target}
    for duplicate in (False, True):
        assert client.post(PATH, headers=AUTH, json=data).json() == {
            "ok": True, "target": target, "duplicate": duplicate}
    assert client.post(PATH, headers=AUTH, json={**data, "text": "Другое"}).status_code == 409
    bot.send_message.assert_awaited_once_with(chat_id=42 if target == "owner" else -123,
        message_thread_id=None if target == "owner" else 16, text="Отчёт · Build\n" + DATA["text"],
        parse_mode=None, link_preview_options={"is_disabled": True})
    if target == "group":
        logs.thread.assert_awaited_once_with(REPORT_TOPIC)
    else:
        logs.thread.assert_not_awaited()
    receipt = con.execute("SELECT * FROM agent_report_receipts").fetchone()
    assert receipt["sent"] and "Готово" not in str(tuple(receipt)) + caplog.text


def test_missing_bot_and_unknown_delivery(client, caplog):
    data = {**DATA, "target": "owner"}
    assert client.post(PATH, headers=AUTH, json=data).status_code == 503
    send = AsyncMock(side_effect=RuntimeError("PRIVATE"))
    client.app.state.on_agent_report = send
    response = client.post(PATH, headers=AUTH, json=data)
    assert response.status_code == 502
    assert "PRIVATE" not in response.text + caplog.text
    assert client.post(PATH, headers=AUTH, json=data).status_code == 409
    assert send.await_count == 1


def test_no_fallback_between_chats(client, con):
    bot = AsyncMock()
    client.app.state.on_agent_report = LogGroup(bot, con, -123).agent_report
    assert client.post(PATH, headers=AUTH, json={**DATA, "target": "owner"}).status_code == 502
    client.app.state.on_agent_report = LogGroup(bot, con, None, owner_id=42).agent_report
    assert client.post(PATH, headers=AUTH, json={**DATA, "target": "group"}).status_code == 502
    bot.send_message.assert_not_called()


def test_timeout_does_not_resend(client, monkeypatch):
    monkeypatch.setattr(agent_reports, "TIMEOUT_S", 0.02)
    async def slow(target, text):
        await asyncio.sleep(60)
    client.app.state.on_agent_report = slow
    data = {**DATA, "target": "owner"}
    assert client.post(PATH, headers=AUTH, json=data).status_code == 502
    assert client.post(PATH, headers=AUTH, json=data).status_code == 409


@pytest.mark.asyncio
async def test_concurrent_retry_does_not_send_twice(client):
    started, finish = asyncio.Event(), asyncio.Event()

    async def send(target, text):
        started.set()
        await finish.wait()

    deliver = AsyncMock(side_effect=send)
    client.app.state.on_agent_report = deliver
    data = {**DATA, "target": "owner"}
    transport = httpx.ASGITransport(app=client.app)
    async with httpx.AsyncClient(transport=transport, base_url="http://testserver") as ac:
        first = asyncio.create_task(ac.post(PATH, headers=AUTH, json=data))
        try:
            await asyncio.wait_for(started.wait(), timeout=2)
            second = await ac.post(PATH, headers=AUTH, json=data)
            assert second.status_code == 409
            assert second.json()["error"]["code"] == "delivery_unknown"
        finally:
            finish.set()
            result = await first
        assert result.status_code == 200
        assert (await ac.post(PATH, headers=AUTH, json=data)).json()["duplicate"] is True
        deliver.assert_awaited_once()


def test_receipts_expire_after_one_day(client, monkeypatch):
    now = 1_000_000_000
    monkeypatch.setattr(agent_reports, "now_ms", lambda: now)
    assert client.post(PATH, headers=AUTH, json=DATA).json()["duplicate"] is False
    now += 24 * 3600_000 - 1
    assert client.post(PATH, headers=AUTH, json=DATA).json()["duplicate"] is True
    now += 2
    assert client.post(PATH, headers=AUTH, json=DATA).json()["duplicate"] is False


def test_command_posts_only_to_sonar_without_exposing_token(client, monkeypatch, capsys):
    import http.client
    import io
    import runpy
    import sys
    from pathlib import Path
    from unittest.mock import Mock

    # Вместо интернета запрос получает тот же TestClient, что и в проверках маршрута.
    command = Path(__file__).resolve().parents[2] / "tools" / "agent_report.py"
    conn = Mock()
    def call(method, path, body, headers):
        assert method == "POST" and path == PATH
        response = client.post(path, content=body, headers=headers)
        conn.getresponse.return_value = Mock(status=response.status_code, read=lambda n: response.content[:n])
    conn.request.side_effect = call
    https = Mock(return_value=conn)
    monkeypatch.setattr(http.client, "HTTPSConnection", https)
    monkeypatch.setattr(sys, "argv", [str(command), "--target", "log", "--agent", "Tests", "--id", "work-42"])
    for expected in ("Отправлено", "Уже отправлено"):
        monkeypatch.setattr(sys, "stdin", io.StringIO(DATA["text"]))
        runpy.run_path(str(command), run_name="__main__")
        assert capsys.readouterr().out.strip() == expected
    assert https.call_count == 2
    https.assert_called_with("try-sonar.ru", timeout=18)
