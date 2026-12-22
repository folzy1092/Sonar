"""Потолок на тело запроса под `/api`: и по заголовку, и по кускам без Content-Length."""
import pytest
from fastapi.testclient import TestClient

from sonar.api import body_limit
from sonar.config import Settings
from sonar.web import create_app


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def test_limit_table():
    assert body_limit.limit_for("/api/auth/login") == body_limit.DEFAULT_MAX
    assert body_limit.limit_for("/api/reports") == body_limit.REPORT_BODY_MAX
    assert body_limit.limit_for("/api/reports-neighbor") == body_limit.DEFAULT_MAX
    assert body_limit.limit_for("/api/sync/push") > body_limit.DEFAULT_MAX
    assert body_limit.limit_for("/api/web/support/uploads") is None


def test_big_body_with_length_is_refused(client):
    r = client.post("/api/auth/login", content=b"x" * (body_limit.DEFAULT_MAX + 10), headers={"content-type": "application/json"})
    assert r.status_code == 413
    assert r.json()["error"]["code"] == "too_large"


def test_big_chunked_body_is_refused(client):
    def chunks():
        for _ in range(body_limit.DEFAULT_MAX // 65536 + 2):
            yield b"x" * 65536

    r = client.post("/api/auth/login", content=chunks(), headers={"content-type": "application/json"})
    assert r.status_code == 413


def test_small_body_still_reaches_the_route(client):
    r = client.post("/api/auth/login", json={})
    assert r.status_code != 413
