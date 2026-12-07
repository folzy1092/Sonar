"""Вход на сайт с бота (WEB_ACCOUNT Э8): одноразовый код, `POST /web/bot-login`, экран «Профиль», кнопка «Статус подписки»."""
import hashlib
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from sonar import subs, web_login_codes, web_sessions
from sonar.api import auth as api_auth
from sonar.bot import deep as bot_deep
from sonar.bot import handlers as H
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
TG = 4242
INVALID = "Ссылка устарела — открой профиль в боте ещё раз"


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def add_user(con, name="mira", tg_id=TG):
    uid = f"u_{name}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id)"
                " VALUES (?, (SELECT COUNT(*) + 1 FROM users), ?, ?, ?, 1, ?)", (uid, name, name, name, tg_id))
    return uid


def post(client, code, headers=ORIGIN):
    return client.post("/api/web/bot-login", json={"code": code}, headers=headers)


def cookie_value(response) -> str:
    return response.cookies.get(web_sessions.COOKIE) or response.headers["set-cookie"].split(";")[0].split("=", 1)[1]


# ---- код ----

def test_code_is_stored_only_as_hash(con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    row = con.execute("SELECT * FROM web_login_codes").fetchone()
    assert row["code_hash"] == hashlib.sha256(code.encode()).hexdigest() and code not in tuple(row)
    assert row["expires_at"] - row["created_at"] == web_login_codes.TTL_S * 1000 == 300_000


def test_issue_prunes_expired(con):
    uid = add_user(con)
    old = web_login_codes.issue(con, uid, TG, now=1_000)
    fresh = web_login_codes.issue(con, uid, TG)
    hashes = [r[0] for r in con.execute("SELECT code_hash FROM web_login_codes")]
    assert hashes == [hashlib.sha256(fresh.encode()).hexdigest()] and old != fresh


# ---- POST /web/bot-login ----

def test_valid_code_signs_in_once(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    r = post(client, code, {**ORIGIN, "User-Agent": "Mozilla/5.0 (Windows NT 10.0) Chrome/131.0.0.0 Safari/537.36"})
    assert r.status_code == 200
    body = r.json()
    assert body["username"] == "mira" and body["user"]["login"] == "mira" and "session" not in body
    raw = r.headers["set-cookie"].lower()
    assert "httponly" in raw and "secure" in raw and "samesite=lax" in raw
    row = con.execute("SELECT user_id, platform FROM sessions").fetchone()
    assert (row["user_id"], row["platform"]) == (uid, "browser")
    cookie = {"Cookie": f"{web_sessions.COOKIE}={cookie_value(r)}"}
    assert client.get("/api/web/me", headers=cookie).json()["user"]["id"] == uid
    again = post(client, code)                      # тот же код второй раз
    assert again.status_code == 400 and again.json()["error"]["code"] == "code_invalid"
    assert again.json()["error"]["message"] == INVALID


def test_expired_code_is_rejected_and_removed(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG, now=now_ms() - (web_login_codes.TTL_S + 1) * 1000)
    r = post(client, code)
    assert r.status_code == 400 and r.json()["error"]["code"] == "code_invalid"
    assert con.execute("SELECT COUNT(*) FROM web_login_codes").fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0] == 0


@pytest.mark.parametrize("payload", [{}, {"code": ""}, {"code": 5}, {"code": "x" * 500}, {"code": "нет такого"}])
def test_bad_code_values(client, payload):
    r = client.post("/api/web/bot-login", json=payload, headers=ORIGIN)
    assert r.status_code == 400 and r.json()["error"]["code"] == "code_invalid"


def test_foreign_origin_is_forbidden_and_code_survives(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    assert post(client, code, {"Origin": "https://evil.example"}).status_code == 403
    assert post(client, code, {}).status_code == 403
    assert con.execute("SELECT COUNT(*) FROM web_login_codes").fetchone()[0] == 1   # чужой сайт код не сжёг
    assert post(client, code).status_code == 200


def test_unlinked_telegram_invalidates_code(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    con.execute("UPDATE users SET tg_id = NULL WHERE id = ?", (uid,))
    r = post(client, code)
    assert r.status_code == 400 and r.json()["error"]["code"] == "code_invalid"
    assert con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0] == 0


def test_relinked_to_other_telegram_invalidates_code(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    con.execute("UPDATE users SET tg_id = ? WHERE id = ?", (TG + 1, uid))
    assert post(client, code).status_code == 400


def test_banned_user_gets_account_banned(client, con):
    uid = add_user(con)
    code = web_login_codes.issue(con, uid, TG)
    con.execute("UPDATE users SET banned = 1, ban_reason = 'спам', banned_at = ? WHERE id = ?", (now_ms(), uid))
    r = post(client, code)
    assert r.status_code == 403 and r.json()["error"]["code"] == "account_banned"
    assert con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM web_login_codes").fetchone()[0] == 0


def test_other_account_cookie_is_replaced(client, con):
    first, second = add_user(con, "mira", 1), add_user(con, "olga", 2)
    r1 = post(client, web_login_codes.issue(con, first, 1))
    cookie = {"Cookie": f"{web_sessions.COOKIE}={cookie_value(r1)}"}
    r2 = post(client, web_login_codes.issue(con, second, 2), {**ORIGIN, **cookie})
    assert r2.status_code == 200 and r2.json()["username"] == "olga"
    assert client.get("/api/web/me", headers=cookie).status_code == 401            # старая сессия закрыта
    rows = con.execute("SELECT user_id FROM sessions WHERE platform = 'browser'").fetchall()
    assert [r["user_id"] for r in rows] == [second]


# ---- бот: «Профиль» ----

def make_ctx(acc, **settings):
    return SimpleNamespace(accounts=acc, settings=Settings(**settings))


def buttons(screen):
    return [b for row in screen.kb for b in row]


def test_profile_screen_has_cabinet_button_with_fresh_code(con, acc):
    uid = add_user(con)
    user = acc.by_id(uid)
    ctx = make_ctx(acc)
    scr = H.profile_screen(ctx, user, TG)
    first = scr.kb[0][0]
    assert first.text == "Открыть кабинет" and first.url.startswith("https://try-sonar.ru/account?t=")
    assert "5 минут" in scr.html and "один раз" in scr.html
    assert "Sonar Deep" not in scr.html + " ".join(b.text for b in buttons(scr))
    code = first.url.split("t=", 1)[1]
    assert web_login_codes.consume(con, code) == web_login_codes.Grant(uid, TG)
    other = H.profile_screen(ctx, user, TG).kb[0][0].url                       # каждое открытие — свой код
    assert other != first.url


def test_profile_shows_lounge_only_with_deep_and_chat(con, acc):
    uid = add_user(con)
    user = acc.by_id(uid)
    names = lambda ctx: [b.text for b in buttons(H.profile_screen(ctx, user, TG))]  # noqa: E731
    assert "Sonar Deep Lounge" not in names(make_ctx(acc, deep_chat_id=-100))        # Deep нет
    subs.grant(con, uid, "ping", 30)
    assert "Sonar Deep Lounge" not in names(make_ctx(acc))                           # чата нет
    ctx = make_ctx(acc, deep_chat_id=-100)
    assert "Sonar Deep Lounge" in names(ctx)
    lounge = next(b for b in buttons(H.profile_screen(ctx, user, TG)) if b.text == "Sonar Deep Lounge")
    assert lounge.cb == "deep:chat"


def test_status_button_leads_to_account_subscription(con, acc):
    btn = bot_deep.status_btn(Settings(), acc.by_id(add_user(con)))
    assert btn.text == "Статус подписки" and btn.url == "https://try-sonar.ru/account#subscription"
