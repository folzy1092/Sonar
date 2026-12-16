"""Проверка подписи Cloudflare Access на хосте админки: без верного JWT — 404 сайта, с верным — админка."""
import time

import jwt
import pytest
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient

from sonar.admin.access import AccessVerifier, normalize_team
from sonar.config import Settings
from sonar.db import connect
from sonar.web import CLIENT_IP_KEY, AdminGuard, create_app

HOST = "adm.example.test"
SECRET = "x" * 20
TEAM = "sonar.cloudflareaccess.com"
AUD = "aud-tag-123"
KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)
OTHER_KEY = rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _token(key=KEY, aud=AUD, iss=f"https://{TEAM}", exp_in=600):
    return jwt.encode({"aud": [aud], "iss": iss, "exp": int(time.time()) + exp_in, "sub": "u"}, key, algorithm="RS256")


def _verifier():
    return AccessVerifier(TEAM, AUD, key_getter=lambda token: KEY.public_key())


@pytest.fixture
def site(tmp_path):
    root = tmp_path / "site"
    root.mkdir()
    (root / "index.html").write_text("<h1>главная</h1>", encoding="utf-8")
    (root / "404.html").write_text("<h1>нет такой</h1>", encoding="utf-8")
    return root


@pytest.fixture
def app(tmp_path, site):
    data = tmp_path / "data"
    data.mkdir()
    settings = Settings(data_dir=data, admin_host=HOST, admin_path=SECRET,
                        admin_access_team=TEAM, admin_access_aud=AUD)
    return create_app(connect(":memory:"), settings, site=site, admin_access=_verifier())


def _get(app, token=None, host=HOST, path=f"/{SECRET}/login"):
    headers = {"Cf-Access-Jwt-Assertion": token} if token else {}
    return TestClient(app, base_url=f"https://{host}", follow_redirects=False).get(path, headers=headers)


def test_without_header_is_site_404(app):
    resp = _get(app)
    assert resp.status_code == 404 and "нет такой" in resp.text


@pytest.mark.parametrize("token", [
    _token(aud="other-app"), _token(exp_in=-60), _token(key=OTHER_KEY),
    _token(iss="https://evil.cloudflareaccess.com"), "not-a-jwt",
])
def test_bad_token_is_site_404(app, token):
    resp = _get(app, token)
    assert resp.status_code == 404 and "нет такой" in resp.text


def test_valid_token_opens_admin(app):
    assert _get(app, _token()).status_code == 200


def test_valid_token_does_not_open_other_paths_or_hosts(app):
    assert _get(app, _token(), path="/foo").status_code == 404
    assert _get(app, _token(), host="try-sonar.example").status_code == 404


def test_main_host_site_needs_no_token(app):
    assert _get(app, host="try-sonar.example", path="/").status_code == 200


async def _run_guard(verifier, headers):
    seen = {}

    async def inner(scope, receive, send):
        seen.update(scope)

    state = {"keep": 1}
    scope = {"type": "http", "path": f"/{SECRET}/x", "headers": headers, "state": state}
    await AdminGuard(inner, base=f"/{SECRET}", host=HOST, access=verifier)(scope, None, None)
    return seen, state


@pytest.mark.asyncio
async def test_guard_puts_cloudflare_ip_into_new_state():
    headers = [(b"host", HOST.encode()), (b"cf-access-jwt-assertion", _token().encode()),
               (b"cf-connecting-ip", b"203.0.113.7")]
    seen, state = await _run_guard(_verifier(), headers)
    assert seen["state"][CLIENT_IP_KEY] == "203.0.113.7" and seen["state"]["keep"] == 1
    assert state == {"keep": 1}    # чужой словарь не тронут


@pytest.mark.asyncio
async def test_guard_creates_state_when_missing():
    seen = {}

    async def inner(scope, receive, send):
        seen.update(scope)

    headers = [(b"host", HOST.encode()), (b"cf-access-jwt-assertion", _token().encode()),
               (b"cf-connecting-ip", b"203.0.113.7")]
    scope = {"type": "http", "path": f"/{SECRET}/x", "headers": headers}
    await AdminGuard(inner, base=f"/{SECRET}", host=HOST, access=_verifier())(scope, None, None)
    assert seen["state"] == {CLIENT_IP_KEY: "203.0.113.7"} and "state" not in scope


@pytest.mark.asyncio
async def test_guard_rejects_bad_token_without_ip():
    headers = [(b"host", HOST.encode()), (b"cf-access-jwt-assertion", _token(aud="x").encode()),
               (b"cf-connecting-ip", b"203.0.113.7")]
    seen, _ = await _run_guard(_verifier(), headers)
    assert seen["path"] == "/.missing" and CLIENT_IP_KEY not in seen["state"]
    assert seen["state"]["sonar_orig_path"] == f"/{SECRET}/x"


@pytest.mark.asyncio
async def test_verifier_does_not_log_token(caplog):
    token = _token(aud="other")
    assert await _verifier().verify(token) is False
    assert token not in caplog.text and "Cloudflare Access" in caplog.text


@pytest.mark.asyncio
async def test_verifier_network_error_is_false():
    def boom(token):
        raise OSError("нет сети")
    assert await AccessVerifier(TEAM, AUD, key_getter=boom).verify(_token()) is False


@pytest.mark.parametrize("raw", ["sonar", "Sonar.cloudflareaccess.com", "https://sonar.cloudflareaccess.com/", " sonar "])
def test_normalize_team(raw):
    assert normalize_team(raw) == TEAM
