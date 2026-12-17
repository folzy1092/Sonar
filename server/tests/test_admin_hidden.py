"""Скрытая админка: только свой хост и секретный путь, всё остальное — обычная 404 сайта."""
import logging

import pytest
from fastapi.testclient import TestClient

from sonar import config
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app

HOST = "adm.example.test"
SECRET = "x" * 20


@pytest.fixture
def site(tmp_path):
    root = tmp_path / "site"
    root.mkdir()
    (root / "index.html").write_text("<h1>главная</h1>", encoding="utf-8")
    (root / "404.html").write_text("<h1>нет такой</h1>", encoding="utf-8")
    return root


def _app(tmp_path, site, **opts):
    data = tmp_path / "data"
    data.mkdir(exist_ok=True)
    return create_app(connect(":memory:"), Settings(data_dir=data, **opts), site=site)


@pytest.fixture
def app(tmp_path, site):
    return _app(tmp_path, site, admin_host=HOST, admin_path=SECRET)


def _on(app, host):
    return TestClient(app, base_url=f"https://{host}", follow_redirects=False)


def _same_response(a, b):
    assert a.status_code == b.status_code == 404
    assert a.text == b.text and "нет такой" in a.text   # именно 404.html сайта
    assert dict(a.headers) == dict(b.headers)


def _site_404(app):
    return _on(app, "try-sonar.example").get("/нет-такой-страницы")


def test_admin_opens_on_its_host_and_secret_path(app):
    assert _on(app, HOST).get(f"/{SECRET}/login").status_code == 200


def test_host_is_compared_without_port_and_case(app):
    client = TestClient(app, base_url=f"https://{HOST.upper()}:8443", follow_redirects=False)
    assert client.get(f"/{SECRET}/login").status_code == 200


@pytest.mark.parametrize("path", ["/admin/login", "/", "/foo", f"/{SECRET}x/login"])
def test_other_paths_on_admin_host_are_site_404(app, path):
    _same_response(_on(app, HOST).get(path), _site_404(app))


@pytest.mark.parametrize("path", [
    f"/{SECRET}/login", f"/{SECRET}/", f"/{SECRET}", "/admin/", f"/{SECRET}/static/admin.css",
    f"/{SECRET}/telemetry/mix/preview", f"/{SECRET}/telemetry/blend/preview",
])
def test_admin_paths_on_other_host_are_site_404(app, path):
    _same_response(_on(app, "try-sonar.example").get(path), _site_404(app))


def test_post_login_on_other_host_is_not_reachable(app):
    other = _on(app, "try-sonar.example").post(f"/{SECRET}/login", data={"login": "a", "password": "b"})
    assert other.status_code == 404


def test_main_host_site_still_works(app):
    assert _on(app, "try-sonar.example").get("/").status_code == 200


def test_no_admin_word_in_404(app):
    for resp in (_on(app, HOST).get("/foo"), _on(app, "try-sonar.example").get(f"/{SECRET}/login")):
        blob = (resp.text + " ".join(f"{k}: {v}" for k, v in resp.headers.items())).lower()
        assert "admin" not in blob


def test_login_redirects_stay_under_secret_path(app):
    resp = _on(app, HOST).get(f"/{SECRET}/")
    assert resp.status_code == 303
    assert resp.headers["location"] == f"/{SECRET}/login"


def test_empty_path_mounts_nothing(tmp_path, site):
    app = _app(tmp_path, site, admin_host=HOST, admin_path="")
    client = _on(app, HOST)
    for path in ("/login", "/admin/login", "/x/login"):
        _same_response(client.get(path), _site_404(app))
    assert not any(getattr(r, "path", "").endswith("/login") for r in app.routes)


def test_access_log_hides_secret_path(app, caplog):
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        _on(app, HOST).get(f"/{SECRET}/login")
    assert SECRET not in caplog.text


@pytest.fixture
def load(monkeypatch, tmp_path):
    for name in ("SONAR_ADMIN_PATH", "SONAR_ADMIN_HOST", "SONAR_ADMIN_ACCESS_TEAM", "SONAR_ADMIN_ACCESS_AUD",
                 "SONAR_PUBLIC_URL"):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    env = tmp_path / "empty.env"
    env.write_text("")

    def run(path=None, host=None, team="sonar", aud="aud-tag", public=None):
        for name, value in (("PATH", path), ("HOST", host), ("ACCESS_TEAM", team), ("ACCESS_AUD", aud)):
            if value is not None:
                monkeypatch.setenv(f"SONAR_ADMIN_{name}", value)
        if public is not None:
            monkeypatch.setenv("SONAR_PUBLIC_URL", public)
        return config.load(env)
    return run


def test_load_accepts_long_path_and_normalizes_host(load):
    s = load(path="a1_-" * 5, host="Adm.Example.Test:8443")
    assert (s.admin_path, s.admin_host) == ("a1_-" * 5, "adm.example.test")


@pytest.mark.parametrize("path", ["short", "x" * 15, "x" * 15 + "/", "x" * 15 + "!", "/" + "x" * 20, "x" * 8 + " " + "x" * 8])
def test_load_rejects_bad_path(load, path, caplog):
    with caplog.at_level(logging.WARNING, logger="sonar.config"):
        s = load(path=path, host=HOST)
    assert s.admin_path == ""
    assert "админка выключена" in caplog.text
    assert path.strip() not in caplog.text or path.strip() == ""


def test_load_without_host_disables_admin(load, caplog):
    with caplog.at_level(logging.WARNING, logger="sonar.config"):
        s = load(path=SECRET, host="")
    assert s.admin_path == "" and "SONAR_ADMIN_HOST" in caplog.text


def test_load_without_anything_disables_admin(load):
    assert load().admin_path == ""


def test_load_strips_scheme_and_path_from_host(load):
    s = load(path=SECRET, host="https://K7.Try-Sonar.ru:8443/whatever?x=1")
    assert s.admin_host == "k7.try-sonar.ru" and s.admin_path == SECRET


def test_load_rejects_host_without_dot(load):
    assert load(path=SECRET, host="https").admin_path == ""


def test_load_normalizes_team(load):
    assert load(path=SECRET, host=HOST, team="sonar").admin_access_team == "sonar.cloudflareaccess.com"
    s = load(team="https://Sonar.cloudflareaccess.com/")
    assert s.admin_access_team == "sonar.cloudflareaccess.com" and s.admin_access_aud == "aud-tag"


@pytest.mark.parametrize("team,aud", [("", "aud"), ("sonar", ""), ("", "")])
def test_load_without_access_settings_disables_admin(load, caplog, team, aud):
    with caplog.at_level(logging.WARNING, logger="sonar.config"):
        s = load(path=SECRET, host=HOST, team=team, aud=aud)
    assert s.admin_path == ""
    assert "SONAR_ADMIN_ACCESS_TEAM / SONAR_ADMIN_ACCESS_AUD" in caplog.text


@pytest.mark.parametrize("host", ["try-sonar.ru", "www.try-sonar.ru", "TRY-SONAR.RU:443", "https://try-sonar.ru/x"])
def test_load_rejects_admin_host_equal_to_public(load, caplog, host):
    with caplog.at_level(logging.WARNING, logger="sonar.config"):
        s = load(path=SECRET, host=host, public="https://try-sonar.ru")
    assert s.admin_path == "" and "основным доменом" in caplog.text


def test_www_redirect_does_not_reveal_secret_path(app):
    www = _on(app, f"www.{HOST}")
    guessed, random = www.get(f"/{SECRET}/"), www.get("/random/")
    assert guessed.status_code == random.status_code == 301
    assert guessed.headers["location"] == f"https://{HOST}/{SECRET}/"
    assert random.headers["location"] == f"https://{HOST}/random/"
    assert ".missing" not in guessed.headers["location"] + random.headers["location"]
