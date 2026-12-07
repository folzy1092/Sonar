"""Кабинет сайта, вкладка «Безопасность» (WEB_ACCOUNT Э4, API.md «Сайт: веб-сессии»): пароль, Telegram, приватность,
устройства и удаление аккаунта по cookie `sonar_web`."""
import pytest
from fastapi.testclient import TestClient

from sonar import payments, sessions
from sonar.api import auth as api_auth
from sonar.api.deps import AUTH_PER_IP
from sonar.config import Settings
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}
PASSWORD = "secret-pass"


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def _cookie_value(response) -> str:
    return response.headers["set-cookie"].split("sonar_web=", 1)[1].split(";", 1)[0]


def web_login(client, login="mira") -> dict:
    r = client.post("/api/web/login", json={"login": login, "password": PASSWORD}, headers=ORIGIN)
    assert r.status_code == 200, r.text
    return {"Cookie": f"sonar_web={_cookie_value(r)}"}


@pytest.fixture
def app_token(client):
    """Аккаунт `mira` с сессией приложения (iPhone) — Bearer."""
    r = client.post("/api/auth/register", json={"login": "mira", "password": PASSWORD, "device": PHONE})
    assert r.status_code == 200, r.text
    return r.json()["session"]


@pytest.fixture
def cookie(client, app_token):
    return web_login(client)


def bearer(token) -> dict:
    return {"Authorization": f"Bearer {token}"}


def age_sessions(con, ms=48 * 3600_000):
    """Сделать все сессии «старыми»: правило 24 часов смотрит на `created_at` текущей."""
    con.execute("UPDATE sessions SET created_at = created_at - ?", (ms,))


def user_id(con) -> str:
    return con.execute("SELECT id FROM users WHERE login = 'mira'").fetchone()[0]


# ---- пароль ----

def test_password_change_closes_other_sessions_and_keeps_current(client, cookie, app_token):
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200

    r = client.put("/api/web/password", json={"old_password": PASSWORD, "new_password": "brand-new-pass"},
                   headers={**ORIGIN, **cookie})

    assert r.status_code == 204
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 401
    assert client.get("/api/web/me", headers=cookie).status_code == 200


def test_password_change_drops_other_browser_session(client, con, app_token):
    first = web_login(client)
    second = web_login(client)
    # каждый вход — своя сессия браузера
    assert client.get("/api/web/me", headers=first).status_code == 200

    client.put("/api/web/password", json={"old_password": PASSWORD, "new_password": "brand-new-pass"},
               headers={**ORIGIN, **second})

    assert client.get("/api/web/me", headers=first).status_code == 401
    assert client.get("/api/web/me", headers=second).status_code == 200


def test_first_password_does_not_close_other_sessions_web(client, con, app_token):
    cookie = web_login(client)
    con.execute("UPDATE users SET password_hash = NULL WHERE id = ?", (user_id(con),))   # аккаунт без пароля (вход через Telegram)

    r = client.put("/api/web/password", json={"new_password": "brand-new-pass"}, headers={**ORIGIN, **cookie})

    assert r.status_code == 204
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200   # владелец с телефона не выброшен
    assert client.get("/api/web/me", headers=cookie).status_code == 200


def test_first_password_does_not_close_other_sessions_app(client, con, app_token):
    cookie = web_login(client)
    con.execute("UPDATE users SET password_hash = NULL WHERE id = ?", (user_id(con),))

    r = client.put("/api/me/password", json={"new_password": "brand-new-pass"}, headers=bearer(app_token))

    assert r.status_code == 204
    assert client.get("/api/web/me", headers=cookie).status_code == 200
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200


def test_password_change_in_app_closes_other_sessions(client, app_token):
    cookie = web_login(client)

    r = client.put("/api/me/password", json={"old_password": PASSWORD, "new_password": "brand-new-pass"},
                   headers=bearer(app_token))

    assert r.status_code == 204
    assert client.get("/api/web/me", headers=cookie).status_code == 401
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200


def test_password_wrong_old_is_403_and_short_new_is_400(client, cookie, app_token):
    h = {**ORIGIN, **cookie}
    bad = client.put("/api/web/password", json={"old_password": "nope-nope", "new_password": "brand-new-pass"}, headers=h)
    short = client.put("/api/web/password", json={"old_password": PASSWORD, "new_password": "short"}, headers=h)
    assert (bad.status_code, bad.json()["error"]["code"]) == (403, "bad_password")
    assert (short.status_code, short.json()["error"]["code"]) == (400, "password_short")
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200   # ничего не закрыто


# ---- Telegram ----

def test_telegram_unlink_without_password_is_403(client, con, cookie):
    uid = user_id(con)
    con.execute("UPDATE users SET tg_id = 777, password_hash = NULL WHERE id = ?", (uid,))
    age_sessions(con, ms=sessions.REVOKE_DELAY_MS + 1000)
    r = client.delete("/api/web/telegram", headers={**ORIGIN, **cookie})
    assert (r.status_code, r.json()["error"]["code"]) == (403, "no_password")
    assert con.execute("SELECT tg_id FROM users WHERE id = ?", (uid,)).fetchone()[0] == 777


def test_telegram_unlink_by_fresh_session_is_403_session_too_new(client, con, cookie):
    uid = user_id(con)
    con.execute("UPDATE users SET tg_id = 777 WHERE id = ?", (uid,))
    r = client.delete("/api/web/telegram", headers={**ORIGIN, **cookie})
    assert (r.status_code, r.json()["error"]["code"]) == (403, "session_too_new")
    assert con.execute("SELECT tg_id FROM users WHERE id = ?", (uid,)).fetchone()[0] == 777


def test_telegram_unlink_with_password_is_204(client, con, cookie):
    uid = user_id(con)
    con.execute("UPDATE users SET tg_id = 777 WHERE id = ?", (uid,))
    age_sessions(con, ms=sessions.REVOKE_DELAY_MS + 1000)
    r = client.delete("/api/web/telegram", headers={**ORIGIN, **cookie})
    assert r.status_code == 204
    assert con.execute("SELECT tg_id FROM users WHERE id = ?", (uid,)).fetchone()[0] is None


def test_telegram_link_start_and_poll(client, con, cookie):
    started = client.post("/api/web/telegram/link/start", headers={**ORIGIN, **cookie})
    assert started.status_code == 200
    data = started.json()
    assert set(data) == {"request_id", "link", "expires_at"}
    assert data["link"].endswith(f"?start=tg_{data['request_id']}")
    poll = f"/api/web/telegram/link/poll/{data['request_id']}"
    assert client.get(poll, headers=cookie).json() == {"status": "pending"}

    link = sessions.get_link(con, data["request_id"])
    assert sessions.decide(con, link, "approved", link.user_id)
    done = client.get(poll, headers=cookie).json()
    assert done["status"] == "approved" and done["user"]["login"] == "mira"


def test_telegram_link_poll_of_foreign_request_is_404(client, con, cookie):
    r = client.post("/api/auth/register", json={"login": "bob", "password": PASSWORD, "device": {**PHONE, "id": "bob-phone"}})
    bob_cookie = web_login(client, "bob")
    request_id = client.post("/api/web/telegram/link/start", headers={**ORIGIN, **bob_cookie}).json()["request_id"]
    assert r.status_code == 200
    assert client.get(f"/api/web/telegram/link/poll/{request_id}", headers=cookie).status_code == 404
    assert client.get("/api/web/telegram/link/poll/nope", headers=cookie).status_code == 404


def test_telegram_poll_of_app_login_request_is_404(client, cookie):
    r = client.post("/api/auth/telegram/start", json={"purpose": "login", "device": {**PHONE, "id": "other"}})
    assert client.get(f"/api/web/telegram/link/poll/{r.json()['request_id']}", headers=cookie).status_code == 404


# ---- приватность ----

DEFAULTS = {
    "privacy.friend_requests": "everyone", "privacy.playlists": "everyone", "privacy.likes": "everyone",
    "privacy.now_playing": "everyone", "privacy.stats": "everyone", "privacy.messages": "friends",
    "privacy.room_invites": "friends", "privacy.room_visible": "friends", "privacy.friends": "everyone",
    "privacy.online": "friends", "privacy.device": "friends", "privacy.queue_add": "friends",
}


def test_privacy_defaults(client, cookie):
    r = client.get("/api/web/privacy", headers=cookie)
    assert r.status_code == 200 and r.json() == DEFAULTS


def test_privacy_write_returns_object_and_app_sees_it_on_sync(client, cookie, app_token):
    since = client.get("/api/sync/pull?since=0", headers=bearer(app_token)).json()["rev"]

    r = client.put("/api/web/privacy", json={"privacy.likes": "nobody", "privacy.friend_requests": "fof"},
                   headers={**ORIGIN, **cookie})

    assert r.status_code == 200
    assert r.json() == {**DEFAULTS, "privacy.likes": "nobody", "privacy.friend_requests": "fof"}
    assert client.get("/api/web/privacy", headers=cookie).json() == r.json()
    pulled = client.get(f"/api/sync/pull?since={since}", headers=bearer(app_token)).json()["changes"]
    assert {(c["type"], c["key"], c["value"]) for c in pulled} == {
        ("setting", "privacy.likes", "nobody"), ("setting", "privacy.friend_requests", "fof")}


@pytest.mark.parametrize("body", [
    {"privacy.likes": "nobody", "privacy.nope": "everyone"},        # неизвестный ключ
    {"privacy.likes": "nobody", "privacy.messages": "everyone"},    # «все» в ЛС не бывает
    {"privacy.likes": "nobody", "privacy.queue_add": "everyone"},
    {"privacy.likes": "nobody", "privacy.stats": True},             # не строка
    {"privacy.likes": "nobody", "privacy.friend_requests": "fo"},
    {"privacy.hidden_playlists": []},                               # это не переключатель
    {"privacy.likes": "fof"},                                       # «друзья друзей» — только у заявок
])
def test_privacy_bad_body_is_400_and_writes_nothing(client, con, cookie, body):
    r = client.put("/api/web/privacy", json=body, headers={**ORIGIN, **cookie})
    assert (r.status_code, r.json()["error"]["code"]) == (400, "bad_request")
    assert con.execute("SELECT COUNT(*) FROM sync_rows WHERE key LIKE 'privacy.%'").fetchone()[0] == 0


def test_privacy_reads_value_written_by_app(client, app_token, cookie):
    op = {"op_id": "o1", "type": "setting", "key": "privacy.room_visible", "value": "nobody", "client_ts": 5}
    client.post("/api/sync/push", headers=bearer(app_token), json={"ops": [op]})
    assert client.get("/api/web/privacy", headers=cookie).json()["privacy.room_visible"] == "nobody"


def test_privacy_old_bool_values_are_read_like_the_apps_do(client, con, cookie):
    uid = user_id(con)
    for key, raw in (("privacy.stats", "false"), ("privacy.likes", "true")):
        con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                    (uid, "setting", key, raw))
    got = client.get("/api/web/privacy", headers=cookie).json()
    assert got["privacy.stats"] == "nobody" and got["privacy.likes"] == "everyone"


# ---- устройства ----

def test_devices_list_marks_current(client, cookie, app_token):
    r = client.get("/api/web/devices", headers=cookie)
    assert r.status_code == 200
    by_platform = {d["platform"]: d for d in r.json()}
    assert set(by_platform) == {"ios", "browser"}
    assert by_platform["browser"]["current"] is True and by_platform["ios"]["current"] is False
    assert r.json()[0]["current"] is True      # текущая — первой, как в /me/devices


def test_revoke_others_for_fresh_session_is_403(client, con, cookie, app_token):
    r = client.post("/api/web/devices/revoke-others", headers={**ORIGIN, **cookie})
    assert (r.status_code, r.json()["error"]["code"]) == (403, "session_too_new")
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200


def test_revoke_others_for_old_session_keeps_only_current(client, con, cookie, app_token):
    age_sessions(con)
    r = client.post("/api/web/devices/revoke-others", headers={**ORIGIN, **cookie})
    assert r.status_code == 204
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 401
    assert client.get("/api/web/me", headers=cookie).status_code == 200


def test_revoke_other_device_follows_24h_rule(client, con, cookie, app_token):
    h = {**ORIGIN, **cookie}
    assert client.delete(f"/api/web/devices/{PHONE['id']}", headers=h).json()["error"]["code"] == "session_too_new"
    age_sessions(con)
    assert client.delete(f"/api/web/devices/{PHONE['id']}", headers=h).status_code == 204
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 401
    assert client.delete(f"/api/web/devices/{PHONE['id']}", headers=h).status_code == 404


def test_revoke_own_device_is_logout_even_when_fresh(client, cookie):
    own = client.get("/api/web/me", headers=cookie).json()["device_id"]
    r = client.delete(f"/api/web/devices/{own}", headers={**ORIGIN, **cookie})
    assert r.status_code == 204
    assert "sonar_web=" in r.headers["set-cookie"] and "Max-Age=0" in r.headers["set-cookie"]
    assert client.get("/api/web/me", headers=cookie).status_code == 401


# ---- удаление аккаунта ----

def delete_account(client, cookie, **body):
    return client.request("DELETE", "/api/web/account", json=body, headers={**ORIGIN, **cookie})


def test_delete_account_wrong_nick_is_400(client, con, cookie):
    r = delete_account(client, cookie, username="somebody", password=PASSWORD)
    assert (r.status_code, r.json()["error"]["code"]) == (400, "confirm_mismatch")
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1


def test_delete_account_wrong_password_is_403(client, con, cookie):
    r = delete_account(client, cookie, username="mira", password="nope-nope")
    assert (r.status_code, r.json()["error"]["code"]) == (403, "bad_password")
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1


def test_delete_account_without_password_field_is_400(client, con, cookie):
    r = delete_account(client, cookie, username="mira")
    assert r.status_code == 400
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1


def test_delete_account_wipes_everything_but_keeps_orders(client, con, cookie, app_token):
    uid = user_id(con)
    bob = client.post("/api/auth/register", json={"login": "bob", "password": PASSWORD, "device": {**PHONE, "id": "bob-phone"}})
    assert bob.status_code == 200
    bob_id = con.execute("SELECT id FROM users WHERE login = 'bob'").fetchone()[0]
    con.execute("UPDATE users SET referred_by = ? WHERE id = ?", (uid, bob_id))   # bob пришёл по ссылке mira
    client.post("/api/sync/push", headers=bearer(app_token), json={"ops": [
        {"op_id": "o1", "type": "setting", "key": "privacy.likes", "value": "nobody", "client_ts": 5}]})
    sessions.new_link(con, "tg_link", {}, uid)
    order = payments.create(con, uid, "ping", "1m", None, (2,))

    r = delete_account(client, cookie, username="@Mira", password=PASSWORD)

    assert r.status_code == 204
    assert "sonar_web=" in r.headers["set-cookie"] and "Max-Age=0" in r.headers["set-cookie"]
    assert con.execute("SELECT COUNT(*) FROM users WHERE id = ?", (uid,)).fetchone()[0] == 0
    for table in ("sessions", "sync_rows", "auth_links"):
        assert con.execute(f"SELECT COUNT(*) FROM {table} WHERE user_id = ?", (uid,)).fetchone()[0] == 0, table
    assert client.get("/api/web/me", headers=cookie).status_code == 401
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 401
    assert con.execute("SELECT user_id FROM payments WHERE id = ?", (order.id,)).fetchone()[0] is None
    assert con.execute("SELECT referred_by FROM users WHERE id = ?", (bob_id,)).fetchone()[0] is None
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1       # чужой аккаунт цел


def test_delete_account_without_password_needs_only_nick(client, con, cookie):
    con.execute("UPDATE users SET password_hash = NULL, tg_id = 5")
    age_sessions(con)
    r = delete_account(client, cookie, username="mira")
    assert r.status_code == 204
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 0


def test_delete_account_without_password_fresh_session_is_403(client, con, cookie):
    con.execute("UPDATE users SET password_hash = NULL, tg_id = 5")
    r = delete_account(client, cookie, username="mira")
    assert (r.status_code, r.json()["error"]["code"]) == (403, "session_too_new")
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1


def test_delete_account_without_password_passes_after_24h(client, con, cookie):
    con.execute("UPDATE users SET password_hash = NULL, tg_id = 5")
    age_sessions(con, ms=sessions.REVOKE_DELAY_MS + 1000)
    assert delete_account(client, cookie, username="mira").status_code == 204


def test_delete_account_with_password_ignores_24h_rule(client, con, cookie):
    # сессия свежая (только что вошли), но пароль и есть подтверждение
    assert delete_account(client, cookie, username="mira", password=PASSWORD).status_code == 204
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 0


def test_delete_account_leaves_support_ledger_seats_reminders_in_expected_shape(client, con, cookie):
    uid = user_id(con)
    friend = client.post("/api/auth/register", json={"login": "bob", "password": PASSWORD, "device": {**PHONE, "id": "bob-phone"}})
    assert friend.status_code == 200
    bob_id = con.execute("SELECT id FROM users WHERE login = 'bob'").fetchone()[0]
    con.execute("INSERT INTO tickets (id, user_id, tg_id, kind, platform, status, created_at) VALUES ('t1', ?, 7, 'bug', 'ios', 'open', 1)", (uid,))
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 100, 'referral', 1)", (uid,))
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?, ?, 1)", (bob_id, uid))
    con.execute("INSERT INTO deep_reminders (user_id, ends_at, kind, sent_at) VALUES (?, 5, 'week', 1)", (uid,))

    r = delete_account(client, cookie, username="mira", password=PASSWORD)

    assert r.status_code == 204
    assert con.execute("SELECT user_id FROM tickets WHERE id = 't1'").fetchone()[0] is None
    assert con.execute("SELECT user_id FROM balance_ledger WHERE delta = 100").fetchone()[0] is None
    assert con.execute("SELECT COUNT(*) FROM sub_seats WHERE owner_id = ?", (uid,)).fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM deep_reminders WHERE user_id = ?", (uid,)).fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM users WHERE id = ?", (bob_id,)).fetchone()[0] == 1    # член места цел


# ---- лимит подбора старого пароля ----

def test_password_change_old_password_guessing_is_limited(client, con, cookie):
    h = {**ORIGIN, **cookie}
    wrong = {"old_password": "nope-nope", "new_password": "brand-new-pass"}
    codes = [client.put("/api/web/password", json=wrong, headers=h).status_code for _ in range(6)]
    assert codes == [403] * 5 + [429]
    # и верный старый пароль в блокировке тоже не проходит
    r = client.put("/api/web/password", json={**wrong, "old_password": PASSWORD}, headers=h)
    assert (r.status_code, r.json()["error"]["code"]) == (429, "too_many")


def test_password_change_in_app_is_limited_too(client, app_token):
    h = bearer(app_token)
    wrong = {"old_password": "nope-nope", "new_password": "brand-new-pass"}
    codes = [client.put("/api/me/password", json=wrong, headers=h).status_code for _ in range(6)]
    assert codes == [403] * 5 + [429]


def test_password_change_right_old_resets_counter(client, con, cookie):
    h = {**ORIGIN, **cookie}
    for _ in range(3):
        client.put("/api/web/password", json={"old_password": "nope-nope", "new_password": "brand-new-pass"}, headers=h)
    ok = client.put("/api/web/password", json={"old_password": PASSWORD, "new_password": "brand-new-pass"}, headers=h)
    assert ok.status_code == 204
    again = client.put("/api/web/password", json={"old_password": "nope-nope", "new_password": "other-new-pass"}, headers=h)
    assert again.status_code == 403


# ---- CSRF и лимит ----

@pytest.mark.parametrize("method, path, body", [
    ("PUT", "/api/web/password", {"new_password": "brand-new-pass", "old_password": PASSWORD}),
    ("POST", "/api/web/telegram/link/start", None),
    ("DELETE", "/api/web/telegram", None),
    ("PUT", "/api/web/privacy", {"privacy.likes": "nobody"}),
    ("DELETE", "/api/web/devices/uuid-phone", None),
    ("POST", "/api/web/devices/revoke-others", None),
    ("DELETE", "/api/web/account", {"username": "mira", "password": PASSWORD}),
])
def test_unsafe_methods_without_origin_are_403(client, con, cookie, app_token, method, path, body):
    r = client.request(method, path, json=body, headers=cookie)
    assert (r.status_code, r.json()["error"]["code"]) == (403, "bad_origin")
    assert client.get("/api/me", headers=bearer(app_token)).status_code == 200
    assert con.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 1


@pytest.mark.parametrize("method, path", [
    ("PUT", "/api/web/password"), ("GET", "/api/web/privacy"), ("GET", "/api/web/devices"),
    ("DELETE", "/api/web/telegram"), ("DELETE", "/api/web/account"),
])
def test_no_session_is_401(client, method, path):
    assert client.request(method, path, json={}, headers=ORIGIN).status_code == 401


def test_app_bearer_is_not_accepted_here(client, app_token):
    r = client.get("/api/web/privacy", headers=bearer(app_token))
    assert r.status_code == 401


def test_web_token_is_not_a_bearer(client, cookie):
    token = cookie["Cookie"].split("sonar_web=", 1)[1]
    assert client.get("/api/me", headers=bearer(token)).status_code == 401            # зависимость `session`
    r = client.post("/api/events", json={"events": []}, headers=bearer(token))        # зависимость `device`
    assert r.status_code == 401
    assert client.get("/api/web/me", headers=cookie).status_code == 200               # по cookie — как раньше


@pytest.mark.parametrize("path", ["/api/auth/telegram/poll/{}", "/api/auth/link/{}/poll"])
def test_web_telegram_request_is_not_pollable_as_app_request(client, con, app_token, path):
    start = client.post("/api/web/telegram/start", headers={**ORIGIN, "User-Agent": "Mozilla/5.0 Chrome/131.0 Safari/537.36"})
    rid = start.json()["request_id"]
    sessions.decide(con, sessions.get_link(con, rid), "approved", user_id(con))      # бот подтвердил
    r = client.get(path.format(rid), headers=bearer(app_token))
    assert r.status_code == 404 and "session" not in r.text
    assert con.execute("SELECT status FROM auth_links").fetchone()[0] == "approved"   # не забрана и не «done»
    secret = start.cookies.get("sonar_tg_login") or start.headers["set-cookie"].split("sonar_tg_login=", 1)[1].split(";", 1)[0]
    own = {**ORIGIN, "Cookie": f"sonar_tg_login={secret}"}
    assert client.post(f"/api/web/telegram/poll/{rid}", headers=own).status_code == 200   # сайту с секретом — отдаёт cookie


def test_purge_drops_stale_browser_sessions_only(client, con, cookie, app_token):
    from sonar import web_sessions
    old = 2 * web_sessions.COOKIE_MAX_AGE_S * 1000
    web_login(client)    # вторая, свежая сессия браузера
    first = con.execute("SELECT id FROM sessions WHERE platform = 'browser' ORDER BY created_at, id").fetchone()[0]
    con.execute("UPDATE sessions SET created_at = created_at - ?, last_seen_at = last_seen_at - ? WHERE id = ?", (old, old, first))
    # приложенческая сессия тоже старая — её purge не трогает
    con.execute("UPDATE sessions SET last_seen_at = last_seen_at - ? WHERE platform = 'ios'", (old,))

    sessions.purge(con)

    assert con.execute("SELECT COUNT(*) FROM sessions WHERE id = ?", (first,)).fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM sessions WHERE platform = 'browser'").fetchone()[0] == 1
    assert con.execute("SELECT COUNT(*) FROM sessions WHERE platform = 'ios'").fetchone()[0] == 1


@pytest.mark.parametrize("method, path", [("PUT", "/api/web/password"), ("DELETE", "/api/web/account")])
def test_password_checks_share_the_strict_limit(client, cookie, method, path):
    # регистрация и вход в фикстурах уже потратили две попытки из AUTH_PER_IP
    codes = [client.request(method, path, json={}, headers={**ORIGIN, **cookie}).status_code for _ in range(AUTH_PER_IP)]
    assert codes[0] == 400 and codes[-1] == 429
    assert codes.count(400) == AUTH_PER_IP - 2
