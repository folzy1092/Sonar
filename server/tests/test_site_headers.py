"""Защитные заголовки сайта и API, no-store кабинета и маска кода входа в журнале доступа (ревью Э11)."""
import logging

import pytest
from fastapi.testclient import TestClient

from sonar.config import Settings
from sonar.web import POLL_CODE_MASK, create_app, harden_headers, mask_poll_path

FRAME = {"x-frame-options": "DENY", "content-security-policy": "frame-ancestors 'none'",
         "x-content-type-options": "nosniff"}


@pytest.fixture
def client(con, tmp_path):
    root = tmp_path / "site"
    root.mkdir()
    (root / "index.html").write_text("<h1>главная</h1>", encoding="utf-8")
    (root / "404.html").write_text("<h1>нет такой</h1>", encoding="utf-8")
    (root / "favicon.svg").write_text("<svg/>")
    data = tmp_path / "data"
    data.mkdir()
    return TestClient(create_app(con, Settings(data_dir=data), site=root), base_url="http://testserver")


@pytest.mark.parametrize("path", ["/", "/favicon.svg", "/net-takoi-stranicy", "/@nobody"])
def test_site_responses_are_not_frameable(client, path):
    r = client.get(path)
    for name, value in FRAME.items():
        assert r.headers[name] == value, path


def test_api_gets_nosniff_but_no_frame_headers(client):
    r = client.get("/api/health")
    assert r.headers["x-content-type-options"] == "nosniff"
    assert "x-frame-options" not in r.headers


def test_existing_csp_is_not_overwritten(client):
    r = client.get("/diag")
    assert r.headers["content-security-policy"].startswith("default-src 'none'")
    assert r.headers["x-frame-options"] == "DENY" and r.headers["x-content-type-options"] == "nosniff"


def test_web_cabinet_api_is_no_store_even_on_errors(client):
    for path in ("/api/web/me", "/api/web/telegram/link/poll/abc", "/api/web/нет-такого"):
        r = client.get(path)
        assert r.headers["cache-control"] == "no-store", (path, r.status_code)


def test_harden_headers_replaces_cache_control_only_for_cabinet():
    cabinet = {"Cache-Control": "public, max-age=60"}
    other = {"Cache-Control": "public, max-age=60"}
    from starlette.datastructures import MutableHeaders
    a, b = MutableHeaders(cabinet), MutableHeaders(other)
    harden_headers("/api/web/me", a)
    harden_headers("/api/public/x", b)
    assert a["cache-control"] == "no-store" and b["cache-control"] == "public, max-age=60"


@pytest.mark.parametrize("path", ["/api/web/telegram/poll/SECRET1", "/api/web/telegram/link/poll/SECRET1",
                                  "/api/auth/telegram/poll/SECRET1"])
def test_poll_code_is_masked(path):
    masked = mask_poll_path(path)
    assert "SECRET1" not in masked and masked.endswith("/poll/" + POLL_CODE_MASK)


def test_mask_leaves_other_paths():
    assert mask_poll_path("/api/web/me") == "/api/web/me"
    assert mask_poll_path("/api/auth/telegram/start") == "/api/auth/telegram/start"


def test_access_log_hides_poll_code(client, caplog):
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        client.get("/api/web/telegram/link/poll/SECRET1")
        client.get("/api/auth/telegram/poll/SECRET2")
    assert "SECRET1" not in caplog.text and "SECRET2" not in caplog.text
    assert "/api/web/telegram/link/poll/[код]" in caplog.text


@pytest.mark.parametrize(("path", "masked"), [
    ("/auth/{}", "/auth/[код]"),
    ("/api/auth/link/{}/poll", "/api/auth/link/[код]/poll"),
    ("/api/auth/link/{}", "/api/auth/link/[код]"),
    ("/api/auth/link/{}/approve", "/api/auth/link/[код]/approve"),
    ("/api/auth/link/{}/reject", "/api/auth/link/[код]/reject"),
    ("/api/support/files/{}", "/api/support/files/[код]"),
    ("/api/web/support/files/{}", "/api/web/support/files/[код]"),
    ("/api/web/telegram/poll/{}", "/api/web/telegram/poll/[код]"),
])
def test_access_log_keeps_operation_but_not_capability(client, caplog, path, masked):
    marker = "test-placeholder"
    method = "POST" if path.endswith(("/approve", "/reject")) or "/web/telegram/" in path else "GET"
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        client.request(method, path.format(marker), params={"q": "query-placeholder"})
    records = [r.getMessage() for r in caplog.records if r.name == "sonar.web"]
    assert len(records) == 1 and f" {method} {masked} -> " in records[0]
    assert marker not in records[0] and "query-placeholder" not in records[0]
