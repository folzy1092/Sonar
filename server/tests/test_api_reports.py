"""«Отправить лог» через сервер (api/reports.py): пересылка ботом, пределы, частота, логин из сессии, бот не работает."""
import pytest
from fastapi.testclient import TestClient

from sonar.api import auth as api_auth
from sonar.api import reports
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}


@pytest.fixture
def site(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    monkeypatch.setattr(reports, "_limit", reports.RateLimit(limit=5, window_s=3600))
    app = create_app(con, Settings(data_dir=tmp_path))
    sent = []

    async def on_report(caption, name, body):
        sent.append((caption, name, body))
    app.state.on_report = on_report
    return TestClient(app, base_url="http://testserver"), sent, app


def test_report_is_forwarded_with_login(site):
    c, sent, _ = site
    r = c.post("/api/reports", json={"caption": "Sonar 0.3.286 · сбой", "name": "sonar-0.3.286-1.log", "log": "PANIC боль\nстрока"})
    assert r.status_code == 204
    assert sent == [("Sonar 0.3.286 · сбой", "sonar-0.3.286-1.log", "PANIC боль\nстрока".encode())]
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    c.post("/api/reports", headers={"Authorization": f"Bearer {token}"}, json={"caption": "сбой", "name": "x.log", "log": "a"})
    assert sent[-1][0] == "сбой\nАккаунт: mira"


def test_report_limits_and_bad_bodies(site):
    c, sent, _ = site
    assert c.post("/api/reports", json={"log": "  "}).status_code == 400
    assert c.post("/api/reports", json=["x"]).status_code == 400
    assert c.post("/api/reports", content=b"{", headers={"content-type": "application/json"}).status_code == 400
    assert c.post("/api/reports", json={"log": "я" * reports.LOG_MAX}).status_code == 413
    assert sent == []
    c.post("/api/reports", json={"log": "a", "name": "../../etc/passwd", "caption": "к" * 5000})
    caption, name, _ = sent[-1]
    assert name == "sonar.log" and len(caption) == reports.CAPTION_MAX, "чужое имя файла не берём, подпись режем"


def test_report_rate_limit_per_address(site):
    c, sent, _ = site
    for _ in range(5):
        assert c.post("/api/reports", json={"log": "a"}).status_code == 204
    assert c.post("/api/reports", json={"log": "a"}).status_code == 429
    assert len(sent) == 5


def test_report_without_bot_or_when_telegram_refuses(site):
    c, sent, app = site

    async def broken(caption, name, body):
        raise RuntimeError("Telegram: chat not found")
    app.state.on_report = broken
    assert c.post("/api/reports", json={"log": "a"}).json()["error"]["code"] == "not_sent"
    app.state.on_report = None
    r = c.post("/api/reports", json={"log": "a"})
    assert r.status_code == 503 and r.json()["error"]["code"] == "no_bot"
