"""Веб-сессии сайта (WEB_ACCOUNT Э1, API.md «Сайт: веб-сессии»): cookie `sonar_web`, CSRF по Origin, вход через Telegram."""
import asyncio
from http.cookies import SimpleCookie
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from sonar import bans, sessions, web_sessions
from sonar.api import auth as api_auth
from sonar.api.deps import AUTH_PER_IP
from sonar.bot import handlers as H
from sonar.config import Settings
from sonar.sessions import DeviceError, DeviceInfo
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
SAFARI_IPHONE = ("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) "
                 "Version/18.1 Mobile/15E148 Safari/604.1")
CHROME_WIN = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
              "Chrome/131.0.0.0 Safari/537.36")
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def register(client, login="mira", password="secret-pass"):
    r = client.post("/api/auth/register", json={"login": login, "password": password, "device": PHONE})
    assert r.status_code == 200, r.text
    return r.json()["session"]


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


def web_login(client, ua=SAFARI_IPHONE, password="secret-pass"):
    return client.post("/api/web/login", json={"login": "mira", "password": password},
                       headers={**ORIGIN, "User-Agent": ua})


def cookie_of(response) -> SimpleCookie:
    jar = SimpleCookie()
    for header in response.headers.get_list("set-cookie"):   # в ответе может быть несколько cookie
        jar.load(header)
    return jar


def web_cookie(response) -> dict:
    """TestClient ходит по http и Secure-cookie обратно не шлёт — отдаём заголовком сами."""
    return {"Cookie": f"{web_sessions.COOKIE}={cookie_of(response)[web_sessions.COOKIE].value}"}


# ---- имя устройства из User-Agent ----

@pytest.mark.parametrize("ua, name, os_name", [
    (SAFARI_IPHONE, "Safari · iPhone", "iOS"),
    (CHROME_WIN, "Chrome · Windows", "Windows"),
    ("Mozilla/5.0 (Android 14; Mobile; rv:132.0) Gecko/132.0 Firefox/132.0", "Firefox · Android", "Android"),
    (CHROME_WIN + " Edg/131.0.0.0", "Edge · Windows", "Windows"),
    ("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 "
     "YaBrowser/24.12.0.0 Safari/537.36", "Яндекс Браузер · macOS", "macOS"),
    ("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Safari/605.1.15",
     "Safari · macOS", "macOS"),
    ("Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0", "Firefox · Linux", "Linux"),
    ("Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0.0.0 "
     "Mobile/15E148 Safari/604.1", "Chrome · iPad", "iPadOS"),
    ("curl/8.0", "Браузер", None),
    ("", "Браузер", None),
    (None, "Браузер", None),
])
def test_describe_agent(ua, name, os_name):
    assert web_sessions.describe_agent(ua) == (name, os_name)


def test_new_device_is_unique_browser_row():
    a, b = web_sessions.new_device(CHROME_WIN), web_sessions.new_device(CHROME_WIN)
    assert a.id.startswith("web_") and len(a.id) == 4 + 12 and a.id != b.id
    assert a.platform == "browser" and a.name == "Chrome · Windows" and a.os == "Windows"


# ---- вход, cookie, выход ----

def test_login_sets_cookie_with_flags(client, con):
    register(client)
    r = web_login(client)
    assert r.status_code == 200 and r.json()["user"]["login"] == "mira" and "session" not in r.json()
    raw = r.headers["set-cookie"].lower()
    assert "httponly" in raw and "secure" in raw and "samesite=lax" in raw and "path=/" in raw
    morsel = cookie_of(r)[web_sessions.COOKIE]
    assert int(morsel["max-age"]) == web_sessions.COOKIE_MAX_AGE_S == 180 * 24 * 3600
    # в базе — только хэш токена, платформа browser, имя из User-Agent
    row = con.execute("SELECT token_hash, device_id, device_name, platform, os FROM sessions WHERE platform = 'browser'").fetchone()
    assert row["token_hash"] != morsel.value and row["device_id"].startswith("web_")
    assert (row["device_name"], row["os"]) == ("Safari · iPhone", "iOS")


def test_me_with_cookie_then_logout(client, con):
    register(client)
    login = web_login(client)
    cookie = web_cookie(login)
    r = client.get("/api/web/me", headers=cookie)
    device_id = con.execute("SELECT device_id FROM sessions WHERE platform = 'browser'").fetchone()[0]
    got, want = r.json(), login.json()["user"]
    for user in (got["user"], want):   # подпись подписки зависит от времени выдачи (проверка — test_subsign.py)
        user["subscription"].pop("sig"), user["subscription"].pop("iat")
    assert r.status_code == 200 and got == {"user": want, "device_id": device_id}
    out = client.post("/api/web/logout", headers={**ORIGIN, **cookie})
    assert out.status_code == 204 and "max-age=0" in out.headers["set-cookie"].lower()   # cookie стёрта
    assert client.get("/api/web/me", headers=cookie).status_code == 401
    assert con.execute("SELECT COUNT(*) FROM sessions WHERE platform = 'browser'").fetchone()[0] == 0


def test_logout_without_session_is_still_204(client):
    r = client.post("/api/web/logout", headers=ORIGIN)
    assert r.status_code == 204 and web_sessions.COOKIE in r.headers["set-cookie"]


def test_me_rejects_missing_and_foreign_cookie(client):
    register(client)
    assert client.get("/api/web/me").status_code == 401
    r = client.get("/api/web/me", headers={"Cookie": "sonar_web=not-a-real-token"})
    assert r.status_code == 401 and r.json()["error"]["code"] == "unauthorized"


def test_app_token_in_cookie_is_not_a_web_session(client):
    app_token = register(client)
    r = client.get("/api/web/me", headers={"Cookie": f"sonar_web={app_token}"})
    assert r.status_code == 401


def test_cookie_does_not_open_app_api(client):
    register(client)
    cookie = web_cookie(web_login(client))
    assert client.get("/api/me", headers=cookie).status_code == 401
    assert client.get("/api/me/devices", headers=cookie).status_code == 401
    assert client.post("/api/auth/logout", headers={**ORIGIN, **cookie}).status_code == 401


def test_wrong_password(client):
    register(client)
    r = web_login(client, password="wrong-pass")
    assert r.status_code == 401 and r.json()["error"]["code"] == "bad_credentials" and "set-cookie" not in r.headers


def test_login_is_rate_limited_like_app_login(client):
    register(client)
    codes = [web_login(client, password="wrong-pass").status_code for _ in range(AUTH_PER_IP + 5)]
    assert 429 in codes


def test_banned_user_gets_403(client, con):
    register(client)
    cookie = web_cookie(web_login(client))
    uid = con.execute("SELECT id FROM users").fetchone()[0]
    bans.ban(con, "owner", uid, "тест")
    r = client.get("/api/web/me", headers=cookie)
    assert r.status_code == 403 and r.json()["error"]["code"] == "account_banned"


# ---- CSRF по Origin ----

def test_post_needs_site_origin(client):
    register(client)
    body = {"login": "mira", "password": "secret-pass"}
    for headers in ({}, {"Origin": "https://evil.example"}, {"Origin": "null"}, {"Referer": "https://evil.example/x"},
                    {"Origin": "http://try-sonar.ru"}):
        r = client.post("/api/web/login", json=body, headers=headers)
        assert r.status_code == 403 and r.json()["error"]["code"] == "bad_origin", headers
        assert "set-cookie" not in r.headers


def test_origin_variants_accepted(client):
    register(client)
    body = {"login": "mira", "password": "secret-pass"}
    for headers in ({"Origin": "https://try-sonar.ru"}, {"Origin": "https://www.try-sonar.ru"},
                    {"Referer": "https://try-sonar.ru/account/"}):
        assert client.post("/api/web/login", json=body, headers=headers).status_code == 200, headers


def test_origin_wins_over_referer(client):
    r = client.post("/api/web/logout", headers={"Origin": "https://evil.example", "Referer": "https://try-sonar.ru/"})
    assert r.status_code == 403


def test_csrf_covers_logout_and_telegram_start(client):
    assert client.post("/api/web/logout").status_code == 403
    assert client.post("/api/web/telegram/start").status_code == 403
    assert client.get("/api/web/me").status_code == 401   # безопасный метод Origin не требует


# ---- «выйти везде» и список устройств ----

def test_password_change_in_app_drops_web_session(client):
    app_token = register(client)
    cookie = web_cookie(web_login(client))
    assert client.get("/api/web/me", headers=cookie).status_code == 200
    r = client.put("/api/me/password", json={"old_password": "secret-pass", "new_password": "new-secret"},
                   headers=bearer(app_token))
    assert r.status_code == 204
    assert client.get("/api/web/me", headers=cookie).status_code == 401


def test_devices_list_shows_browser(client):
    app_token = register(client)
    web_login(client)
    web_login(client, ua=CHROME_WIN)   # каждый вход — новая строка
    devices = client.get("/api/me/devices", headers=bearer(app_token)).json()
    web = [d for d in devices if d["platform"] == "browser"]
    assert sorted(d["name"] for d in web) == ["Chrome · Windows", "Safari · iPhone"]
    assert all(d["id"].startswith("web_") and not d["current"] for d in web)


def test_app_cannot_claim_browser_platform(client):
    for path, extra in (("/api/auth/register", {"login": "nova", "password": "secret-pass"}),
                        ("/api/auth/login", {"login": "nova", "password": "secret-pass"}),
                        ("/api/auth/link", {})):
        dev = {**PHONE, "platform": "browser"}
        r = client.post(path, json={**extra, "device": dev})
        assert r.status_code == 400 and r.json()["error"]["code"] == "bad_device", path
    token = register(client, login="nova")
    r = client.put("/api/me/device", json={**PHONE, "platform": "browser"}, headers=bearer(token))
    assert r.status_code == 400
    with pytest.raises(DeviceError):
        DeviceInfo.parse({**PHONE, "platform": "browser"})
    assert DeviceInfo.parse({**PHONE, "platform": "browser"}, internal=True).platform == "browser"


# ---- Telegram ----

def start_telegram(client, ua=CHROME_WIN):
    """→ тело ответа; секрет входа лежит в cookie `sonar_tg_login` ответа (см. `tg_cookie`)."""
    r = client.post("/api/web/telegram/start", headers={**ORIGIN, "User-Agent": ua})
    assert r.status_code == 200, r.text
    return {**r.json(), "tg_cookie": tg_cookie(r)}


def tg_cookie(response, secret=None) -> dict:
    """Secure-cookie TestClient по http не шлёт — отдаём заголовком сами."""
    value = secret if secret is not None else cookie_of(response)[web_sessions.TG_COOKIE].value
    return {"Cookie": f"{web_sessions.TG_COOKIE}={value}"}


def poll(client, start, **kw):
    return client.post(f"/api/web/telegram/poll/{start['request_id']}", headers={**ORIGIN, **start["tg_cookie"]}, **kw)


def test_telegram_login_sets_cookie(client, con):
    register(client)
    start = start_telegram(client)
    rid = start["request_id"]
    assert start["link"] == f"https://t.me/SonarMusicApp?start=link_{rid}" and start["expires_at"] > 0
    assert poll(client, start).json() == {"status": "pending"}
    link = sessions.get_link(con, rid)
    uid = con.execute("SELECT id FROM users").fetchone()[0]
    assert sessions.decide(con, link, "approved", uid)   # так делает бот после «Разрешить»
    got = poll(client, start)
    assert got.status_code == 200 and got.json()["status"] == "approved" and got.json()["user"]["login"] == "mira"
    assert "session" not in got.json()
    raw = got.headers["set-cookie"].lower()
    assert "httponly" in raw and "secure" in raw and "samesite=lax" in raw
    cookie = web_cookie(got)
    assert client.get("/api/web/me", headers=cookie).status_code == 200
    # потерянный ответ: повторный опрос отдаёт ту же сессию
    again = poll(client, start)
    assert web_cookie(again) == cookie
    row = con.execute("SELECT device_name FROM sessions WHERE platform = 'browser'").fetchone()
    assert row["device_name"] == "Chrome · Windows"


def test_telegram_start_secret_cookie_is_strict_and_only_hash_is_stored(client, con):
    register(client)
    r = client.post("/api/web/telegram/start", headers={**ORIGIN, "User-Agent": CHROME_WIN})
    morsel = cookie_of(r)[web_sessions.TG_COOKIE]
    raw = r.headers["set-cookie"].lower()
    assert "httponly" in raw and "secure" in raw and "samesite=strict" in raw
    assert morsel["path"] == "/api/web/telegram" and int(morsel["max-age"]) == sessions.LINK_TTL_MS // 1000
    stored = con.execute("SELECT for_json FROM auth_links").fetchone()[0]
    assert morsel.value not in stored and web_sessions.tg_secret_hash(morsel.value) in stored
    assert "secret" not in r.json() and morsel.value not in r.text


def test_telegram_secret_hash_does_not_leak_into_device(client, con):
    register(client)
    start = start_telegram(client)
    sessions.decide(con, sessions.get_link(con, start["request_id"]), "approved",
                    con.execute("SELECT id FROM users").fetchone()[0])
    assert poll(client, start).status_code == 200
    row = con.execute("SELECT device_name, platform FROM sessions WHERE platform = 'browser'").fetchone()
    assert (row["device_name"], row["platform"]) == ("Chrome · Windows", "browser")


def test_telegram_poll_without_secret_cookie_is_404(client, con):
    register(client)
    start = start_telegram(client)
    sessions.decide(con, sessions.get_link(con, start["request_id"]), "approved",
                    con.execute("SELECT id FROM users").fetchone()[0])
    r = client.post(f"/api/web/telegram/poll/{start['request_id']}", headers=ORIGIN)   # id из ссылки, без секрета
    assert r.status_code == 404 and "set-cookie" not in r.headers
    assert con.execute("SELECT status FROM auth_links").fetchone()[0] == "approved"    # не забрана
    assert con.execute("SELECT COUNT(*) FROM sessions WHERE platform = 'browser'").fetchone()[0] == 0


def test_telegram_poll_with_foreign_secret_is_404(client, con):
    register(client)
    victim = start_telegram(client)
    attacker = start_telegram(client)
    sessions.decide(con, sessions.get_link(con, victim["request_id"]), "approved",
                    con.execute("SELECT id FROM users").fetchone()[0])
    r = client.post(f"/api/web/telegram/poll/{victim['request_id']}", headers={**ORIGIN, **attacker["tg_cookie"]})
    assert r.status_code == 404 and "set-cookie" not in r.headers
    assert poll(client, {**victim, "tg_cookie": tg_cookie(None, "garbage")}).status_code == 404


def test_telegram_poll_clears_secret_cookie_after_sign_in(client, con):
    register(client)
    start = start_telegram(client)
    sessions.decide(con, sessions.get_link(con, start["request_id"]), "approved",
                    con.execute("SELECT id FROM users").fetchone()[0])
    got = poll(client, start)
    cleared = [h for h in got.headers.get_list("set-cookie") if h.startswith(web_sessions.TG_COOKIE)]
    assert cleared and "max-age=0" in cleared[0].lower()


def test_telegram_poll_by_get_is_405(client):
    register(client)
    start = start_telegram(client)
    r = client.get(f"/api/web/telegram/poll/{start['request_id']}", headers=start["tg_cookie"])
    assert r.status_code == 405


def test_telegram_poll_unknown_or_app_request_is_404(client):
    register(client)
    cookie = {"Cookie": f"{web_sessions.TG_COOKIE}=x"}
    assert client.post("/api/web/telegram/poll/nope", headers={**ORIGIN, **cookie}).status_code == 404
    code = client.post("/api/auth/telegram/start", json={"purpose": "login", "device": PHONE}).json()["request_id"]
    r = client.post(f"/api/web/telegram/poll/{code}", headers={**ORIGIN, **cookie})
    assert r.status_code == 404   # вход из приложения cookie не выдаёт


def test_telegram_rejected(client, con):
    register(client)
    start = start_telegram(client)
    sessions.decide(con, sessions.get_link(con, start["request_id"]), "rejected")
    got = poll(client, start)
    assert got.json() == {"status": "rejected"} and "set-cookie" not in got.headers


def test_web_login_twice_drops_previous_session_of_this_browser(client, con):
    register(client)
    first = web_cookie(web_login(client))
    second = client.post("/api/web/login", json={"login": "mira", "password": "secret-pass"},
                         headers={**ORIGIN, **first, "User-Agent": SAFARI_IPHONE})
    assert second.status_code == 200
    assert client.get("/api/web/me", headers=first).status_code == 401
    assert client.get("/api/web/me", headers=web_cookie(second)).status_code == 200
    assert con.execute("SELECT COUNT(*) FROM sessions WHERE platform = 'browser'").fetchone()[0] == 1


def test_bot_shows_browser_name(acc, con):
    loop = asyncio.new_event_loop()
    sent = []

    async def send(chat_id, screen, reply_to=None):
        sent.append(screen)
        return SimpleNamespace(chat=SimpleNamespace(id=chat_id))

    ctx = SimpleNamespace(accounts=acc, shower=SimpleNamespace(send=send))
    user = loop.run_until_complete(acc.register("mira", "secret-pass"))
    acc.link_tg(user, 777, "mira_tg")
    code, _ = sessions.new_link(con, "device", web_sessions.new_device(CHROME_WIN).__dict__)
    msg = SimpleNamespace(chat=SimpleNamespace(id=777), from_user=SimpleNamespace(id=777, username="mira_tg"))
    orig = H.asyncio.create_task
    H.asyncio.create_task = lambda coro: (coro.close(), loop.create_future())[1]  # отсчёт «Разрешить» не запускаем
    try:
        loop.run_until_complete(H.start_link(ctx, msg, f"link_{code}"))
    finally:
        H.asyncio.create_task = orig
        loop.close()
    assert "Chrome · Windows" in sent[-1].html
