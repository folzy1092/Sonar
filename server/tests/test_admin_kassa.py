"""Админка: блок «Касса» на /admin/server (admin/kassa.py) и настройки оплаты без деплоя (admin/prefs.py, api/pay.py).
Сети нет: DNS, HTTPS, колбэк и Platega — моки."""
import itertools
import re
import socket
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from sonar import pay_notify, payments
from sonar.admin import kassa, prefs
from sonar.admin.auth import AdminAuth
from sonar.config import Settings
from sonar.db import kv_set, now_ms
from sonar.platega import Created, PlategaError
from sonar.web import create_app

NEW_PASSWORD = "river-sonar-42"
HELPER_PASSWORD = "helper-pass-777"
SECRET = "SECRET-KEY-VALUE-123"
_n = itertools.count(1)


class FakePlatega:
    def __init__(self):
        self.created, self.states, self.probe_code, self.probe_fail, self.probes = [], {}, 200, False, 0

    def authentic(self, headers):
        return False

    async def balance_probe(self):
        self.probes += 1
        if self.probe_fail:
            raise PlategaError("нет связи")
        return self.probe_code

    async def create(self, **kw):
        self.created.append(kw)
        tid = f"tx-{len(self.created)}"
        self.states[tid] = {"id": tid, "status": "PENDING", "payload": kw["order_id"],
                            "paymentDetails": {"amount": kw["amount"], "currency": "RUB"}}
        return Created(tid, f"https://pay.example/{tid}")

    async def status(self, tid):
        return self.states.get(tid)


def csrf(html: str) -> str:
    return re.search(r'name="csrf" value="([^"]+)"', html).group(1)


def sign_in(client, login, password, new):
    client.post("/admin/login", data={"login": login, "password": password, "csrf": csrf(client.get("/admin/login").text)})
    r = client.post("/admin/password", data={"csrf": csrf(client.get("/admin/password").text), "old": password,
                                             "new": new, "again": new}, follow_redirects=False)
    assert r.headers["location"] == "/admin/?m=password_changed"


def add_user(con, login):
    uid = f"u_{login}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, next(_n) + 100, login, login, login, now_ms()))
    return uid


@pytest.fixture
def site(con, tmp_path, monkeypatch):
    factory = AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path, payments_enabled=True, platega_merchant_id="m-1",
                                   platega_secret=SECRET))
    app.state.platega = FakePlatega()
    app.state.settings.platega_methods = (2, 11)
    owner = TestClient(app, base_url="http://testserver")
    sign_in(owner, "folzy", factory, NEW_PASSWORD)

    calls = SimpleNamespace(dns=[], https=[], callback=[], notify=[])

    async def resolve(host, timeout):
        calls.dns.append(host)

    async def https_probe(url, timeout):
        calls.https.append(url)
        return 404   # любой ответ — хост доступен

    async def callback_probe(url, timeout):
        calls.callback.append(url)
        return 200

    async def notify(st, text):
        calls.notify.append(text)
        return True

    monkeypatch.setattr(kassa, "resolve", resolve)
    monkeypatch.setattr(kassa, "https_probe", https_probe)
    monkeypatch.setattr(kassa, "callback_probe", callback_probe)
    monkeypatch.setattr(pay_notify, "notify_kassa_error", notify)
    return SimpleNamespace(app=app, owner=owner, con=con, platega=app.state.platega, calls=calls)


def check(client):
    token = csrf(client.get("/admin/server").text)
    return client.post("/admin/server/kassa", data={"csrf": token}, follow_redirects=False)


def helper(site, perm):
    """Помощник с одним правом, вошёл в админку."""
    con = site.con
    uid = add_user(con, "mira")
    number = con.execute("SELECT number FROM users WHERE id = ?", (uid,)).fetchone()[0]
    r = site.owner.post("/admin/access", data={"csrf": csrf(site.owner.get("/admin/access").text),
                                               "user": f"#{number}", f"perm_{perm}": "1", "perm_panel": "1"})
    password = re.search(r'одноразовый пароль <span class="mono">([^<]+)</span>', r.text).group(1)
    client = TestClient(site.app, base_url="http://testserver")
    sign_in(client, "mira", password, HELPER_PASSWORD)
    return client


# ---- D: «Касса» ----

def test_server_page_shows_kassa_block_before_check(site):
    html = site.owner.get("/admin/server").text
    assert "Касса" in html and "Ещё не проверялась" in html and "api.payplatform.cc" in html
    assert "https://try-sonar.ru/api/pay/platega/callback" in html


def test_check_all_ok(site, con):
    kv_set(con, "pay:last_check", str(now_ms()))
    kv_set(con, "pay:last_callback", f"{now_ms()}:200")
    con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, provider_id, status, created_at, updated_at)"
                " VALUES ('p_m1', NULL, 'echo', 3, 765, 2, 'tx-m', 'mismatch', ?, ?)", (now_ms(), now_ms()))
    r = check(site.owner)
    assert r.status_code == 303 and r.headers["location"] == "/admin/server?m=kassa_checked"
    html = site.owner.get("/admin/server").text
    for text in ("api.payplatform.cc резолвится", "отвечает, сертификат принят", "ключи приняты", "пустой POST принят (200)"):
        assert text in html
    assert "сбой" not in html and "не проверено" not in html
    assert re.search(r"требует внимания: <a[^>]*>1</a>", html) and "ответ <span class=\"mono\">200</span>" in html
    assert site.calls.dns == ["api.payplatform.cc"] and site.calls.callback == [kassa.CALLBACK_URL]
    assert site.platega.probes == 1 and site.calls.notify == []
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action = 'kassa_check'").fetchone()[0] == 1


def test_page_never_shows_keys_or_balance(site):
    check(site.owner)
    html = site.owner.get("/admin/server").text
    assert SECRET not in html and "m-1" not in html and "balance" not in html.lower()


def test_check_keys_rejected_401(site):
    site.platega.probe_code = 401
    check(site.owner)
    html = site.owner.get("/admin/server").text
    assert "401: пара ключей не принята" in html and "сбой" in html
    assert len(site.calls.notify) == 1 and "Ключи" in site.calls.notify[0] and SECRET not in site.calls.notify[0]


def test_check_keys_error_code_and_no_answer(site):
    site.platega.probe_code = 500
    check(site.owner)
    assert "ошибка 500" in site.owner.get("/admin/server").text
    site.platega.probe_fail = True
    check(site.owner)
    assert "касса не ответила" in site.owner.get("/admin/server").text
    assert len(site.calls.notify) == 2


def test_check_dns_failure_notifies_and_skips_rest(site):
    async def broken(host, timeout):
        raise socket.gaierror("no such host")
    kassa.resolve = broken   # откат — monkeypatch из фикстуры вернёт исходное при выходе
    check(site.owner)
    html = site.owner.get("/admin/server").text
    assert "api.payplatform.cc не резолвится" in html and "не проверено: нет DNS" in html
    assert site.platega.probes == 0 and site.calls.https == []
    assert len(site.calls.notify) == 1 and "DNS" in site.calls.notify[0]


def test_check_https_failure_notifies(site, monkeypatch):
    async def down(url, timeout):
        raise OSError("connection refused")
    monkeypatch.setattr(kassa, "https_probe", down)
    check(site.owner)
    html = site.owner.get("/admin/server").text
    assert "не отвечает по HTTPS" in html and "не проверено: касса недоступна" in html
    assert site.platega.probes == 0 and len(site.calls.notify) == 1


def test_callback_unreachable_is_honestly_not_checked(site, monkeypatch):
    async def offline(url, timeout):
        raise OSError("no route")
    monkeypatch.setattr(kassa, "callback_probe", offline)
    check(site.owner)
    assert "не проверено: до своего адреса не достучаться" in site.owner.get("/admin/server").text
    assert site.calls.notify == []


def test_callback_wrong_code_is_failure_but_not_notified(site, monkeypatch):
    async def bad(url, timeout):
        return 401
    monkeypatch.setattr(kassa, "callback_probe", bad)
    check(site.owner)
    assert "пустой POST дал 401, а нужен 200" in site.owner.get("/admin/server").text
    assert site.calls.notify == []


def test_probe_does_not_touch_last_callback_mark(site, con):
    """Пустой POST с заголовком проверки метку «последний колбэк» не меняет, обычный — меняет."""
    app_client = TestClient(site.app, base_url="http://testserver")
    assert app_client.post("/api/pay/platega/callback", headers={"X-Sonar-Probe": "1"}).status_code == 200
    assert con.execute("SELECT 1 FROM kv WHERE key = 'pay:last_callback'").fetchone() is None
    assert app_client.post("/api/pay/platega/callback").status_code == 200
    assert con.execute("SELECT value FROM kv WHERE key = 'pay:last_callback'").fetchone()[0].endswith(":200")


def test_checks_keys_even_when_payments_off_in_env(con, tmp_path, monkeypatch):
    """Оплата выключена в .env, ключи заданы: пару можно проверить до включения."""
    factory = AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path, platega_merchant_id="m-1", platega_secret=SECRET))
    assert app.state.platega is None
    probes = []

    async def balance_probe(self):
        probes.append(self.merchant_id)
        return 200
    monkeypatch.setattr("sonar.platega.Platega.balance_probe", balance_probe)

    async def ok(*a):
        return 200

    async def dns(*a):
        return None
    monkeypatch.setattr(kassa, "resolve", dns)
    monkeypatch.setattr(kassa, "https_probe", ok)
    monkeypatch.setattr(kassa, "callback_probe", ok)
    owner = TestClient(app, base_url="http://testserver")
    sign_in(owner, "folzy", factory, NEW_PASSWORD)
    check(owner)
    html = owner.get("/admin/server").text
    assert probes == ["m-1"] and "ключи приняты" in html and "выключена в .env" in html


def test_kassa_check_needs_server_right_owner_and_csrf(site):
    anon = TestClient(site.app, base_url="http://testserver")
    assert anon.post("/admin/server/kassa", data={}, follow_redirects=False).headers["location"].startswith("/admin/login")
    panel_only = helper(site, "moderation")   # право panel и moderation, но не server
    token = csrf(panel_only.get("/admin/").text)
    r = panel_only.post("/admin/server/kassa", data={"csrf": token}, follow_redirects=False)
    assert r.status_code == 403 and site.calls.dns == [] and site.platega.probes == 0
    assert panel_only.get("/admin/server").status_code == 403
    r = site.owner.post("/admin/server/kassa", data={"csrf": "bad"}, follow_redirects=False)
    assert r.headers["location"] == "/admin/server?e=csrf" and site.calls.dns == []


def test_helper_with_server_right_can_check(site):
    c = helper(site, "server")
    assert check(c).headers["location"] == "/admin/server?m=kassa_checked" and site.calls.dns


# ---- C: настройки оплаты ----

def order(client, **kw):
    data = {"username": "bob", "plan": "echo", "period": "3m", "method": 2, "agree": True, **kw}
    return client.post("/api/pay/orders", json=data)


def save_prefs(owner, con, **over):
    """Форма «Настроек» целиком: текущие значения, галочки — только у включённых; `over` — что поменять."""
    form = dict(prefs.values(con))
    form.update({k: str(v) for k, v in over.items()})
    form = {k: v for k, v in form.items() if not (prefs.ALL[k].kind == "toggle" and v != "1")}
    r = owner.post("/admin/settings", data={"csrf": csrf(owner.get("/admin/settings").text), **form}, follow_redirects=False)
    assert r.status_code == 303
    return r


@pytest.fixture
def pay(site, con):
    add_user(con, "bob")
    site.api = TestClient(site.app, base_url="http://testserver")
    return site


def test_pay_settings_default_is_on(pay, con):
    assert prefs.pay_switch_on(con) and prefs.pay_methods(con, pay.app.state.settings) == (2, 11)
    assert order(pay.api).status_code == 201
    assert pay.api.get("/api/config").json()["payments"]["methods"] == [{"id": 2, "key": "sbp"}, {"id": 11, "key": "card"}]


def test_switch_off_stops_new_orders_and_hides_payments(pay, con):
    save_prefs(pay.owner, con, payments_on="0")
    r = order(pay.api)
    assert r.status_code == 503 and r.json()["error"]["code"] == "payments_off"
    assert pay.platega.created == []
    assert pay.api.get("/api/config").json()["payments"] == {"enabled": False, "methods": [], "any": False}
    audit = con.execute("SELECT detail FROM admin_audit WHERE action = 'settings'").fetchall()
    assert any("payments_on" in a["detail"] for a in audit)
    save_prefs(pay.owner, con, payments_on="1")
    assert order(pay.api).status_code == 201


def test_switch_cannot_enable_without_env_flag_or_keys(con, tmp_path):
    """Нет флага или ключей в .env: оплаты нет, что бы ни стояло в переключателе."""
    factory = AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path, platega_merchant_id="m-1", platega_secret=SECRET))
    owner = TestClient(app, base_url="http://testserver")
    sign_in(owner, "folzy", factory, NEW_PASSWORD)
    add_user(con, "bob")
    save_prefs(owner, con, payments_on="1")
    assert prefs.pay_switch_on(con) and not prefs.pay_available(app.state)
    api = TestClient(app, base_url="http://testserver")
    assert order(api).status_code == 503
    assert api.get("/api/config").json()["payments"] == {"enabled": False, "methods": [], "any": False}
    # «флаг есть, ключей нет» (config.py обнуляет payments_enabled) покрыт в test_payments.py


def test_disabled_method_is_rejected_and_not_listed(pay, con):
    save_prefs(pay.owner, con, pay_method_2="0")
    assert prefs.pay_methods(con, pay.app.state.settings) == (11,)
    r = order(pay.api, method=2)
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_method"
    r = order(pay.api, method=None)   # «выбрать на форме кассы» убрано
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_method"
    assert pay.platega.created == []
    assert order(pay.api, method=11).status_code == 201
    assert pay.api.get("/api/config").json()["payments"]["methods"] == [{"id": 11, "key": "card"}]


def test_method_none_rejected_even_when_nothing_disabled(pay, con):
    r = order(pay.api, method=None)
    assert r.status_code == 400 and r.json()["error"]["code"] == "bad_method"


def test_only_sbp(pay, con):
    save_prefs(pay.owner, con, pay_method_11="0")
    assert order(pay.api, method=11).status_code == 400
    assert order(pay.api, method=2).status_code == 201
    assert pay.api.get("/api/config").json()["payments"]["methods"] == [{"id": 2, "key": "sbp"}]


def test_all_methods_off_means_payments_off(pay, con):
    save_prefs(pay.owner, con, pay_method_2="0", pay_method_11="0")
    assert order(pay.api, method=2).json()["error"]["code"] == "payments_off"
    assert pay.api.get("/api/config").json()["payments"] == {"enabled": False, "methods": [], "any": False}


def test_method_off_in_prefs_does_not_add_methods_missing_in_env(pay, con):
    """Способ, которого нет в PLATEGA_METHODS, остаётся недоступным, даже если в админке он включён."""
    assert prefs.get(con, "pay_method_13") == "1"
    assert order(pay.api, method=13).json()["error"]["code"] == "bad_method"


def test_callback_for_old_order_credits_with_switch_off(pay, con):
    oid = order(pay.api).json()["order_id"]
    save_prefs(pay.owner, con, payments_on="0")
    assert order(pay.api).status_code == 503
    receipt = pay.platega.states["tx-1"]
    receipt.update(status="CONFIRMED", paymentMethod=11)
    hook = {"id": "tx-1", "status": "CONFIRMED", "amount": 765, "currency": "RUB", "payload": oid}
    assert pay.api.post("/api/pay/platega/callback", json=hook).status_code == 503
    assert payments.get(con, oid).status == "pending"
    assert not con.execute("SELECT 1 FROM subscriptions WHERE user_id = 'u_bob'").fetchone()
    receipt["paymentMethod"] = "SBPQR"
    assert pay.api.post("/api/pay/platega/callback", json=hook).json() == {"ok": True}
    assert payments.get(con, oid).status == "paid"
    assert con.execute("SELECT COUNT(*) FROM subscriptions WHERE user_id = 'u_bob'").fetchone()[0] == 1


def test_settings_page_shows_pay_section(pay):
    html = pay.owner.get("/admin/settings").text
    assert "Оплата включена" in html and "Способ: СБП" in html and "PAYMENTS_ENABLED" in html
