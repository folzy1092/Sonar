"""Коды журнала SN-XXXXX (log_codes.py): формат, поиск, чистка, выдача через POST /reports."""
import re

import pytest
from fastapi.testclient import TestClient

from sonar import log_codes
from sonar.api import auth as api_auth
from sonar.api import reports
from sonar.config import Settings
from sonar.web import create_app

DAY = 86_400_000
PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}


@pytest.fixture
def site(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    monkeypatch.setattr(reports, "_limit", reports.Limiter(limit=50, window_s=3600))
    monkeypatch.setattr(reports, "_total", reports.Limiter(limit=400, window_s=3600))
    app = create_app(con, Settings(data_dir=tmp_path))
    sent = []

    async def on_report(caption, name, body):
        sent.append(caption)
        return (-1002276939424, 77)
    app.state.on_report = on_report
    return TestClient(app, base_url="http://testserver"), sent, app, con


def test_code_format_and_alphabet(con):
    for _ in range(300):
        code = log_codes.issue(con, None, None, None, None, 1000)
        assert re.fullmatch(r"SN-[A-Z2-9]{5}", code)
        assert not set(code[3:]) & set("0O1IL")


def test_issue_retries_on_collision(con, monkeypatch):
    first = log_codes.issue(con, None, None, None, None, 1000)
    queue = iter([first, first, "SN-AAAAA"])
    monkeypatch.setattr(log_codes, "_generate", lambda: next(queue))
    assert log_codes.issue(con, None, None, None, None, 1000) == "SN-AAAAA"


def test_lookup_ignores_case_spaces_and_prefix(con):
    code = log_codes.issue(con, None, "dev-1", "windows", "0.3.290", 1000)
    body = code[3:]
    for raw in (code, code.lower(), f"  {code} ", f"sn {body.lower()}", body, f"SN{body}", f"sn-{body[:2]} {body[2:]}"):
        row = log_codes.lookup(con, raw, 1000)
        assert row is not None and row["code"] == code, raw
    assert row["device_id"] == "dev-1" and row["platform"] == "windows" and row["version"] == "0.3.290"
    for raw in ("", "SN-", "SN-0O1IL", "SN-ABCDEFG", None, 5):
        assert log_codes.lookup(con, raw, 1000) is None


def test_link_to_the_group_message(con):
    code = log_codes.issue(con, None, None, None, None, 1000)
    assert log_codes.link(log_codes.lookup(con, code, 1000)) is None
    log_codes.attach_message(con, code, -1002276939424, 77)
    assert log_codes.link(log_codes.lookup(con, code, 1000)) == "https://t.me/c/2276939424/77"
    log_codes.attach_message(con, code, 8123, 5)           # личка владельца — ссылки нет
    assert log_codes.link(log_codes.lookup(con, code, 1000)) is None
    assert log_codes.link(None) is None


def test_prune_after_thirty_days(con):
    old = log_codes.issue(con, None, None, None, None, 1000)
    fresh = log_codes.issue(con, None, None, None, None, 1000 + 10 * DAY)
    assert log_codes.prune(con, 1000 + log_codes.RETENTION_MS - 1) == 0
    assert log_codes.prune(con, 1000 + log_codes.RETENTION_MS + 1) == 1
    now = 1000 + log_codes.RETENTION_MS + 1
    assert log_codes.lookup(con, old, now) is None and log_codes.lookup(con, fresh, now) is not None


def test_lookup_ignores_expired_code_before_prune(con):
    code = log_codes.issue(con, None, None, None, None, 1000)
    assert log_codes.lookup(con, code, 1000 + log_codes.RETENTION_MS) is not None
    assert log_codes.lookup(con, code, 1000 + log_codes.RETENTION_MS + 1) is None


def test_report_returns_code_and_stores_message(site):
    c, sent, _, con = site
    r = c.post("/api/reports", json={"log": "a", "platform": "windows", "version": "0.3.290", "device_id": "pc-9"})
    assert r.status_code == 200
    code, expires = r.json()["code"], r.json()["expires_at"]
    assert re.fullmatch(r"SN-[A-Z2-9]{5}", code) and expires > 0
    assert sent[0].split("\n")[:3] == [f"Код {code}", "Без аккаунта · pc-9", "windows · 0.3.290"]
    row = log_codes.lookup(con, code)
    assert (row["chat_id"], row["message_id"], row["user_id"], row["device_id"]) == (-1002276939424, 77, None, "pc-9")
    assert log_codes.link(row) == "https://t.me/c/2276939424/77"


def test_report_with_login_and_dirty_fields(site):
    c, sent, _, con = site
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    r = c.post("/api/reports", headers={"Authorization": f"Bearer {token}"},
               json={"log": "a", "platform": "ios\nАккаунт: folzy" + "x" * 100, "version": 5, "device_id": "d" * 200})
    row = log_codes.lookup(con, r.json()["code"])
    assert row["user_id"] is not None and row["version"] is None
    assert len(row["platform"]) == 32 and "\n" not in row["platform"] and len(row["device_id"]) == 64
    lines = sent[-1].split("\n")
    assert lines[1] == "Аккаунт: @mira · mira" and lines[2].startswith("iosАккаунт: folzy")


def test_failed_send_leaves_no_code(site):
    c, _, app, con = site

    async def broken(caption, name, body):
        raise RuntimeError("Telegram: chat not found")
    app.state.on_report = broken
    r = c.post("/api/reports", json={"log": "a"})
    assert r.status_code == 502 and r.json()["error"]["code"] == "not_sent"
    assert con.execute("SELECT COUNT(*) FROM log_codes").fetchone()[0] == 0


def test_report_without_message_link_still_gets_code(site):
    c, _, app, con = site

    async def no_link(caption, name, body):
        return None
    app.state.on_report = no_link
    row = log_codes.lookup(con, c.post("/api/reports", json={"log": "a"}).json()["code"])
    assert row is not None and row["chat_id"] is None and log_codes.link(row) is None


def test_account_delete_keeps_code_without_owner(site):
    from cryptography.fernet import Fernet
    from sonar.accounts import Accounts
    c, _, _, con = site
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    code = c.post("/api/reports", headers={"Authorization": f"Bearer {token}"}, json={"log": "a"}).json()["code"]
    acc = Accounts(con, Fernet.generate_key().decode())
    acc.delete(acc.by_login("mira"))
    row = log_codes.lookup(con, code)
    assert row is not None and row["user_id"] is None
