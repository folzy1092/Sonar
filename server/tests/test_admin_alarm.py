"""Тревога о попытках входа в админку (WEB_ACCOUNT Э10, п. 3): кто, откуда, сводка вместо спама, без токена в тексте."""
import re
import sqlite3

import pytest
from fastapi.testclient import TestClient

from sonar import web_sessions
from starlette.requests import Request

from sonar.admin import alarm as alarm_mod, web as admin_web
from sonar.admin.alarm import (AlarmBox, Attempt, DIGEST_EVERY_S, DIGEST_MAX_CHARS, IMMEDIATE_MAX, PENDING_MAX,
                               WINDOW_S, format_alarm, format_digest, make_attempt, who_from_site)
from sonar.admin.auth import FACTORY_LOGIN, AdminAuth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

HOUR_MS = WINDOW_S * 1000
T0 = 1_800_000_000_000
CF_HEADERS = {"cf-ipcountry": "NL", "user-agent": "Mozilla/5.0 test"}


@pytest.fixture
def password(con):
    return AdminAuth(con).ensure_factory()


@pytest.fixture
def app(con, tmp_path, password):
    return create_app(con, Settings(data_dir=tmp_path))


@pytest.fixture
def caught(app):
    """Тревоги, дошедшие до app.state.on_admin_alarm."""
    items: list[Attempt] = []
    app.state.on_admin_alarm = items.append
    return items


def add_user(con, uid="u_bob", name="bob", n=1):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, n, name, name, name, now_ms()))
    return uid


def post_login(app, login, secret, cookies=None, ip="testclient", headers=None):
    client = TestClient(app, base_url="http://testserver", client=(ip, 5000), follow_redirects=False,
                        headers=headers or CF_HEADERS)
    for k, v in (cookies or {}).items():
        client.cookies.set(k, v)
    page = client.get("/admin/login")
    csrf = re.search(r'name="csrf" value="([^"]+)"', page.text).group(1)
    return client.post("/admin/login", data={"login": login, "password": secret, "csrf": csrf})


def attempt(reason="bad", ip="1.1.1.1", login="admin", **kw):
    base = dict(reason=reason, login=login, ip=ip, country="NL", user_agent="UA", at=T0)
    return Attempt(**{**base, **kw})


# ---- кто это: cookie сайта ----

def test_site_cookie_gives_nick_and_hash_but_never_the_token(app, con, caught):
    token = web_sessions.create(con, add_user(con), "Mozilla/5.0")
    post_login(app, FACTORY_LOGIN, "wrong", cookies={web_sessions.COOKIE: token})
    assert len(caught) == 1 and caught[0].reason == "bad"
    assert caught[0].who == "@bob"
    text = format_alarm(caught[0], 1)
    assert "@bob" in text and caught[0].session8 in text and len(caught[0].session8) == 8
    assert token not in text and token not in repr(caught[0])
    assert "NL" in text and "Mozilla/5.0 test" in text and FACTORY_LOGIN in text


def test_no_cookie_means_nobody_is_named(app, caught):
    post_login(app, FACTORY_LOGIN, "wrong")
    assert caught[0].who is None and caught[0].session8 is None
    assert "вошёл на сайте" not in format_alarm(caught[0], 1)


def test_dead_or_app_token_is_not_a_site_session(con):
    assert who_from_site(con, "no-such-token") == (None, None)
    assert who_from_site(con, None) == (None, None)


def test_missing_country_header_becomes_question_mark(con):
    a = make_attempt(con, "bad", "x", "1.1.1.1", "", "UA", None)
    assert a.country == "?"


def test_login_and_agent_are_trimmed(con):
    a = make_attempt(con, "bad", "l" * 300, "1.1.1.1", "NL", "u" * 900, None)
    assert len(a.login) <= 64 and len(a.user_agent) == 200


def test_unknown_login_is_masked_in_alarm_but_admin_is_not(con, password):
    real = con.execute("SELECT login FROM admins LIMIT 1").fetchone()[0]
    assert make_attempt(con, "bad", real, "1.1.1.1", "NL", "UA", None).login == real
    a = make_attempt(con, "bad", "MyPassword123", "1.1.1.1", "NL", "UA", None)
    assert a.login == "My…(13 зн.)" and "Password" not in format_alarm(a, 1)


# ---- причины ----

def test_too_many_reason_in_text(app, caught):
    for _ in range(8):
        post_login(app, FACTORY_LOGIN, "wrong")
    assert "too_many" in {a.reason for a in caught}
    blocked = next(a for a in caught if a.reason == "too_many")
    assert "блокировка по лимиту" in format_alarm(blocked, 6)


def test_new_ip_alarm_once_per_ip(app, caught, password):
    post_login(app, FACTORY_LOGIN, password, ip="2.2.2.2")
    assert [a.reason for a in caught] == ["new_ip"] and caught[0].ip == "2.2.2.2"
    post_login(app, FACTORY_LOGIN, password, ip="2.2.2.2")
    assert len(caught) == 1                          # тот же IP — тревоги нет
    post_login(app, FACTORY_LOGIN, password, ip="3.3.3.3")
    assert [a.ip for a in caught] == ["2.2.2.2", "3.3.3.3"]


def test_no_hook_no_alarm_and_login_still_works(app, password):
    assert post_login(app, FACTORY_LOGIN, password).status_code == 303


def test_failing_hook_does_not_break_the_response(app, password):
    def boom(_attempt):
        raise RuntimeError("telegram упал")
    app.state.on_admin_alarm = boom
    assert post_login(app, FACTORY_LOGIN, "wrong").status_code == 303


def test_db_error_while_collecting_attempt_does_not_break_login(app, con, monkeypatch):
    app.state.on_admin_alarm = lambda _a: None

    def boom(*_a, **_k):
        raise sqlite3.OperationalError("database is locked")
    monkeypatch.setattr(alarm_mod, "who_from_site", boom)
    monkeypatch.setattr(alarm_mod, "ip_seen", boom)
    assert post_login(app, FACTORY_LOGIN, "wrong").status_code == 303


def test_db_error_on_new_ip_check_keeps_successful_login(app, password, monkeypatch):
    app.state.on_admin_alarm = lambda _a: None

    def boom(*_a, **_k):
        raise sqlite3.OperationalError("database is locked")
    monkeypatch.setattr(alarm_mod, "ip_seen", boom)
    resp = post_login(app, FACTORY_LOGIN, password)
    assert resp.status_code == 303 and "sonar_admin" in resp.headers.get("set-cookie", "")


# ---- IP из Cloudflare Access ----

def fake_request(state=None, client="10.0.0.1"):
    scope = {"type": "http", "headers": [], "client": (client, 5000), "state": state or {}}
    return Request(scope)


def test_ip_takes_verified_value_from_access_state():
    assert admin_web._ip(fake_request({"sonar_client_ip": " 203.0.113.7 "})) == "203.0.113.7"


@pytest.mark.parametrize("bad", ["", "   ", "not-an-ip", "1.1.1.1; DROP", "1" * 100, 12345, None])
def test_ip_ignores_missing_or_garbage_access_value(bad):
    assert admin_web._ip(fake_request({"sonar_client_ip": bad})) == "10.0.0.1"


# ---- копилка ----

def test_first_attempt_is_sent_second_waits_for_digest():
    box = AlarmBox()
    assert "неверный пароль" in box.add(attempt(), T0)
    assert box.add(attempt(login="root"), T0 + 1000) is None
    digest = box.drain(T0 + DIGEST_EVERY_S * 1000)
    assert digest and "1.1.1.1" in digest and "×1" in digest and "root" in digest
    assert box.drain(T0 + DIGEST_EVERY_S * 2000) is None


def test_digest_counts_every_waiting_attempt_per_ip():
    box = AlarmBox()
    box.add(attempt(), T0)
    for i in range(3):
        box.add(attempt(login=f"u{i}", who="@bob", session8="abcd1234"), T0 + 1000 + i)
    box.add(attempt(ip="9.9.9.9", reason="too_many"), T0 + 2000)    # первая с этого IP — ушла сразу
    box.add(attempt(ip="9.9.9.9", reason="too_many"), T0 + 3000)
    digest = box.drain(T0 + 5000)
    assert "попыток: 4" in digest and "×3" in digest and "@bob" in digest and "блокировка по лимиту ×1" in digest


def test_ip_is_first_again_after_an_hour_of_silence():
    box = AlarmBox()
    assert box.add(attempt(), T0)
    assert box.add(attempt(), T0 + 60_000) is None
    assert box.add(attempt(), T0 + 60_000 + HOUR_MS) is not None


def test_tries_is_a_sliding_hour_window():
    box = AlarmBox()
    for minute in (0, 10, 50):
        box.add(attempt(), T0 + minute * 60_000)
    assert box.tries("1.1.1.1", T0 + 55 * 60_000) == 3
    assert box.tries("1.1.1.1", T0 + 65 * 60_000) == 2      # самая первая вышла из окна
    assert box.tries("1.1.1.1", T0 + 3 * HOUR_MS) == 0
    assert box.tries("8.8.8.8", T0) == 0


def test_immediate_text_counts_the_current_attempt():
    box = AlarmBox()
    text = box.add(attempt(), T0)
    assert "за час: 1" in text


def test_new_ip_is_always_sent_at_once():
    box = AlarmBox()
    box.add(attempt(), T0)
    assert "новог" in box.add(attempt(reason="new_ip"), T0 + 1000)


def test_inputs_are_not_mutated():
    a = attempt()
    box = AlarmBox()
    box.add(a, T0)
    box.add(a, T0 + 1)
    assert a == attempt()


# ---- HTML ----

def test_login_and_agent_are_escaped():
    a = attempt(login="<b>root</b>", user_agent="<script>x</script>", who="@<i>", session8="abcd1234")
    for text in (format_alarm(a, 1), format_digest([a])):
        assert "<b>root</b>" not in text and "<script>" not in text and "<i>" not in text
    assert "&lt;b&gt;root&lt;/b&gt;" in format_alarm(a, 1)


# ---- проводка в процессе ----

@pytest.mark.asyncio
async def test_main_hook_sends_first_at_once_and_rest_in_digest():
    from sonar.__main__ import admin_alarm_hook

    sent: list[str] = []

    class FakeLogs:
        async def admin_alarm(self, text):
            sent.append(text)

    box = AlarmBox()
    hook = admin_alarm_hook(box, FakeLogs())
    await hook(attempt(at=now_ms()))
    await hook(attempt(at=now_ms()))
    assert len(sent) == 1
    assert box.drain(now_ms()) is not None


# ---- длина сводки, предел немедленных, счёт выброшенных ----

def test_digest_with_many_ips_fits_telegram_and_counts_the_rest():
    items = [attempt(ip=f"10.0.{i}.1", login=f"{n}" * 64) for i in range(20) for n in range(5)]
    text = format_digest(items)
    assert len(text) <= DIGEST_MAX_CHARS < 4096
    assert "…и ещё" in text and "IP," in text and "попыток" in text
    assert "1" * 30 not in text and "…" in text           # логины режутся до 24 знаков
    assert text.count("<b>") == text.count("</b>") and text.count("<code>") == text.count("</code>")


def test_short_digest_has_no_tail():
    assert "и ещё" not in format_digest([attempt(), attempt(ip="2.2.2.2")])


def test_eleventh_immediate_goes_to_digest():
    box = AlarmBox()
    sent = [box.add(attempt(ip=f"7.7.7.{i}"), T0 + i) for i in range(IMMEDIATE_MAX + 1)]
    assert all(sent[:IMMEDIATE_MAX]) and sent[IMMEDIATE_MAX] is None
    digest = box.drain(T0 + 1000)
    assert digest and f"7.7.7.{IMMEDIATE_MAX}" in digest and "попыток: 1" in digest


def test_immediate_limit_resets_after_the_window():
    box = AlarmBox()
    for i in range(IMMEDIATE_MAX):
        box.add(attempt(ip=f"7.7.7.{i}"), T0)
    assert box.add(attempt(ip="8.8.8.8"), T0 + 1) is None
    assert box.add(attempt(ip="8.8.4.4"), T0 + DIGEST_EVERY_S * 1000 + 5) is not None


def test_new_ip_ignores_the_immediate_limit():
    box = AlarmBox()
    for i in range(IMMEDIATE_MAX):
        box.add(attempt(ip=f"7.7.7.{i}"), T0)
    assert box.add(attempt(reason="new_ip", ip="5.5.5.5"), T0 + 1)
    assert box.add(attempt(reason="new_ip", ip="5.5.5.6"), T0 + 2)
    assert box.add(attempt(ip="6.6.6.6"), T0 + 3) is None      # new_ip в предел не считался и не освободил его


def test_overflowing_pending_reports_dropped_count_and_drain_resets_it():
    box = AlarmBox()
    box.add(attempt(), T0)
    for i in range(PENDING_MAX + 7):
        box.add(attempt(), T0 + 1 + i)
    digest = box.drain(T0 + 10_000)
    assert "ещё 7 попыток не вошли в сводку" in digest
    box.add(attempt(), T0 + 20_000)
    assert "не вошли" not in box.drain(T0 + 30_000)
