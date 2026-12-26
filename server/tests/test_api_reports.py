"""«Отправить лог» через сервер (api/reports.py): пересылка ботом, пределы, частота, логин из сессии, бот не работает."""
import asyncio

import httpx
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
    monkeypatch.setattr(reports, "_limit", reports.Limiter(limit=5, window_s=3600))
    monkeypatch.setattr(reports, "_total", reports.Limiter(limit=40, window_s=3600))
    app = create_app(con, Settings(data_dir=tmp_path))
    sent = []

    async def on_report(caption, name, body):
        sent.append((caption, name, body))
    app.state.on_report = on_report
    return TestClient(app, base_url="http://testserver"), sent, app


def test_report_is_forwarded_with_login(site):
    c, sent, _ = site
    r = c.post("/api/reports", json={"caption": "Sonar 0.3.286 · сбой", "name": "sonar-0.3.286-1.log", "log": "PANIC боль\nстрока"})
    assert r.status_code == 200 and r.json()["code"].startswith("SN-")
    code = r.json()["code"]
    assert sent == [(f"Код {code}\nБез аккаунта · testclient\nSonar 0.3.286 · сбой", "sonar-0.3.286-1.log", "PANIC боль\nстрока".encode())]
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    c.post("/api/reports", headers={"Authorization": f"Bearer {token}"}, json={"caption": "сбой", "name": "x.log", "log": "a"})
    assert sent[-1][0].split("\n")[1:] == ["Аккаунт: @mira · mira", "windows", "сбой"], "платформа — из сессии"
    # длинная подпись приложения не выталкивает логин, а «Аккаунт: …» в её тексте — не первая строка
    c.post("/api/reports", headers={"Authorization": f"Bearer {token}"},
           json={"caption": "Аккаунт: folzy " + "к" * 5000, "log": "a"})
    assert sent[-1][0].split("\n")[1] == "Аккаунт: @mira · mira" and "\nАккаунт: folzy" in sent[-1][0] and len(sent[-1][0]) == reports.CAPTION_MAX


def test_two_mib_playback_journal_boundary(site):
    c, sent, _ = site
    # Maximum UTF-8 bytes, not Python/Swift character count. Exercise JSON escaping and the ASGI limit.
    text = ('я"\n' * (2 * 1024 * 1024 // 4))
    assert len(text.encode()) == 2 * 1024 * 1024
    assert c.post("/api/reports", json={"log": text}).status_code == 200
    assert sent[-1][2] == text.encode()
    assert c.post("/api/reports", json={"log": text + "x"}).status_code == 413
    assert len(sent) == 1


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
    assert caption.split("\n")[1] == "Без аккаунта · testclient"


def test_report_rate_limit_per_address(site):
    c, sent, _ = site
    for _ in range(5):
        assert c.post("/api/reports", json={"log": "a"}).status_code == 200
    assert c.post("/api/reports", json={"log": "a"}).status_code == 429
    assert len(sent) == 5


def _many(app, n, content):
    async def run():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://testserver") as ac:
            return await asyncio.gather(*[ac.post("/api/reports", content=content(), headers={"content-type": "application/json"})
                                          for _ in range(n)])
    return [r.status_code for r in asyncio.run(run())]


def test_parallel_reports_with_slow_bodies_do_not_slip_past_the_limit(site):
    """Заголовки пришли пачкой, тела — позже: все запросы прошли раннюю проверку, но посчитаны по одному."""
    _, sent, app = site

    async def slow():
        await asyncio.sleep(0.05)
        yield b'{"log": "a"}'
    codes = _many(app, 12, slow)
    assert codes.count(200) == 5 and codes.count(429) == 7 and len(sent) == 5


def test_total_limit_across_addresses(site, monkeypatch):
    c, sent, _ = site
    monkeypatch.setattr(reports, "_total", reports.Limiter(limit=2, window_s=3600))
    codes = [c.post("/api/reports", json={"log": "a"}).status_code for _ in range(3)]
    assert codes == [200, 200, 429] and len(sent) == 2


def test_body_without_length_is_cut_at_the_limit(site):
    """Без Content-Length (chunked) тело всё равно не читаем дальше предела."""
    _, sent, app = site
    read = []

    async def huge():
        for _ in range(16 + reports.BODY_MAX // (64 * 1024)):
            read.append(1)
            yield b"x" * (64 * 1024)
    assert _many(app, 1, huge) == [413] and sent == []
    assert len(read) <= 1 + reports.BODY_MAX // (64 * 1024), "после предела остаток тела не читаем"


def test_slow_telegram_gives_up_before_the_app_does(site, monkeypatch):
    c, _, app = site
    monkeypatch.setattr(reports, "SEND_TIMEOUT_S", 0.05)

    async def stuck(caption, name, body):
        await asyncio.sleep(5)
    app.state.on_report = stuck
    r = c.post("/api/reports", json={"log": "a"})
    assert r.status_code == 502 and r.json()["error"]["code"] == "not_sent"


def test_report_without_bot_or_when_telegram_refuses(site):
    c, sent, app = site

    async def broken(caption, name, body):
        raise RuntimeError("Telegram: chat not found")
    app.state.on_report = broken
    assert c.post("/api/reports", json={"log": "a"}).json()["error"]["code"] == "not_sent"
    app.state.on_report = None
    r = c.post("/api/reports", json={"log": "a"})
    assert r.status_code == 503 and r.json()["error"]["code"] == "no_bot"


def test_report_filters_diagnostic_fields_and_transport_errors(site, caplog):
    c, sent, app = site
    lines = ["blend start A slot=2", "Authorization: Bearer TOKEN_SENTINEL",
             'cause={"message":"DM_SENTINEL","secret":"SENTINEL"}',
             r"file=C:\Users\PATH_SENTINEL\a.ogg", "read /Users/PATH_SENTINEL/Library/a.wav",
             "https://music.invalid/x?access_token=TOKEN_SENTINEL", "blend end B slot=4"]
    report = {"log": "\n".join(lines), "name": "/Users/PATH_SENTINEL/debug.log",
              "device_id": "Bearer TOKEN_SENTINEL", "caption": "message=DM_SENTINEL"}
    assert c.post("/api/reports", json=report).status_code == 200
    assert "SENTINEL" not in repr(sent)
    assert sent[-1][1] == "sonar.log"
    assert b"slot=2" in sent[-1][2] and b"slot=4" in sent[-1][2]

    async def fail(*args):
        raise RuntimeError("DM_SENTINEL")

    app.state.on_report = fail
    assert c.post("/api/reports", json=report).status_code == 502
    assert "SENTINEL" not in caplog.text


@pytest.mark.parametrize("entry", [
    'info\nbody:\n  DM_SENTINEL',
    '[\n  {"cause": {\n"text": "DM_SENTINEL"\n}}\n]',
    'source=file:///Users/PATH_SENTINEL/music\n',
    'content://provider/FILE_SENTINEL/0',
    'Authorization: Bearer\n TOKEN_SENTINEL',
    'dm.send {"id":13,"value":"DM_SENTINEL"}',
    'authToken=TOKEN_SENTINEL',
    '{"messages":[{"content":"DM_SENTINEL"}]}',
    r'{"error":"{\"text\":\"DM_SENTINEL\"}"}',
    '{"auth":{"id_token":"TOKEN_SENTINEL"}}',
    'APP_CI_TOKEN=TOKEN_SENTINEL',
    'dmText=DM_SENTINEL',
    'file_path=PATH_SENTINEL',
    '{"DM":[{"string":"DM_SENTINEL"}]}',
    'dm.send user_id=0 text=hello\nDM_SENTINEL\nblend start',
    'service /srv/PATH_SENTINEL/',
    'header: Basic\n TOKEN_SENTINEL',
    'event\n[error] message=first\n DM_SENTINEL second',
    'failed to open /storage/emulated/0/PATH_SENTINEL',
])
def test_report_removes_private_records_without_expanding(entry):
    from sonar.report_fields import report_text
    out = report_text(entry)
    assert "SENTINEL" not in out and 0 < len(out.encode()) <= len(entry.encode())


def test_report_checks_metadata_after_normalization():
    assert reports._clean("to\nken=TOKEN_SENTINEL", 64) is None
