"""Кабинет сайта, WEB_ACCOUNT Э12: cookie `sonar_who` для шапки и `GET /web/referral` (API.md «Сайт: веб-сессии»)."""
import pytest
from fastapi.testclient import TestClient

from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def login(client) -> dict:
    """Аккаунт `mira` → ответ входа и заголовок с cookie веб-сессии (Secure-cookie по http обратно не шлётся)."""
    r = client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PHONE})
    assert r.status_code == 200, r.text
    return client.post("/api/web/login", json={"login": "mira", "password": "secret-pass"}, headers=ORIGIN)


def set_cookies(response) -> dict[str, str]:
    """Все `Set-Cookie` ответа: имя → вся строка."""
    return {c.split("=", 1)[0]: c for c in response.headers.get_list("set-cookie")}


@pytest.fixture
def cookie(client):
    r = login(client)
    assert r.status_code == 200, r.text
    return {"Cookie": "sonar_web=" + set_cookies(r)["sonar_web"].split("=", 1)[1].split(";", 1)[0]}


_numbers = iter(range(1000, 2000))


def add_friend(con, name, referred_by):
    uid = f"u-{name}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, referred_by)"
                " VALUES (?,?,?,?,?,?,?)", (uid, next(_numbers), name, name, name, 1, referred_by))
    return uid


def my_id(con) -> str:
    return con.execute("SELECT id FROM users WHERE login = 'mira'").fetchone()[0]


def pay(con, user_id, status="paid", oid="ord-1"):
    con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, status, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?,?)", (oid, user_id, "echo", 1, 100, None, status, 1, 1))


# ---- sonar_who ----

def test_who_set_on_login(client):
    jar = set_cookies(login(client))
    who = jar["sonar_who"]
    assert who.startswith("sonar_who=mira;")
    low = who.lower()
    assert "path=/" in low and "secure" in low and "samesite=lax" in low and "httponly" not in low
    assert "max-age=15552000" in low
    assert "httponly" in jar["sonar_web"].lower()   # секретная cookie по-прежнему HttpOnly


def test_who_reissued_on_me_and_follows_rename(client, con, cookie):
    r = client.get("/api/web/me", headers=cookie)
    assert r.status_code == 200 and set_cookies(r)["sonar_who"].startswith("sonar_who=mira;")
    con.execute("UPDATE users SET username = 'mira2' WHERE login = 'mira'")
    r = client.get("/api/web/me", headers=cookie)
    assert set_cookies(r)["sonar_who"].startswith("sonar_who=mira2;")


def test_who_not_set_on_me_without_session(client):
    r = client.get("/api/web/me")
    assert r.status_code == 401 and "sonar_who" not in set_cookies(r)


def test_who_cleared_on_logout(client, cookie):
    r = client.post("/api/web/logout", headers={**cookie, **ORIGIN})
    assert r.status_code == 204
    jar = set_cookies(r)
    assert "sonar_web" in jar and "sonar_who" in jar
    assert 'sonar_who=""' in jar["sonar_who"] or "sonar_who=;" in jar["sonar_who"]
    assert "max-age=0" in jar["sonar_who"].lower()


# ---- GET /web/referral ----

def test_referral_requires_session(client):
    assert client.get("/api/web/referral").status_code == 401


def test_referral_without_invited(client, con, cookie):
    data = client.get("/api/web/referral", headers=cookie).json()
    code = con.execute("SELECT referral_code FROM users WHERE login = 'mira'").fetchone()[0]
    assert data == {"code": code, "link": f"https://try-sonar.ru/?ref={code}", "invited": 0, "paid": 0, "balance": 0}


def test_referral_invited_but_not_paid(client, con, cookie):
    add_friend(con, "bob", my_id(con))
    pay(con, "u-bob", status="created")
    data = client.get("/api/web/referral", headers=cookie).json()
    assert (data["invited"], data["paid"]) == (1, 0)


def test_referral_counts_paid_friend_once_and_balance(client, con, cookie):
    me = my_id(con)
    add_friend(con, "bob", me)
    add_friend(con, "ann", me)
    add_friend(con, "zed", None)                          # чужой, не приглашённый
    pay(con, "u-bob", oid="ord-1")
    pay(con, "u-bob", oid="ord-2")                        # два платежа одного друга — один оплативший
    pay(con, "u-zed", oid="ord-3")
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?,?,?,?)", (me, 20, "referral", 1))
    data = client.get("/api/web/referral", headers=cookie).json()
    assert (data["invited"], data["paid"], data["balance"]) == (2, 1, 20)


def test_referral_does_not_count_owner_check_as_friend_subscription(client, con, cookie):
    friend = add_friend(con, "topup_friend", my_id(con))
    pay(con, friend, oid="p_topup_friend")
    con.execute("UPDATE payments SET plan='test_topup' WHERE id='p_topup_friend'")
    assert client.get("/api/web/referral", headers=cookie).json()["paid"] == 0


def test_referral_issues_missing_code(client, con, cookie):
    con.execute("UPDATE users SET referral_code = NULL WHERE login = 'mira'")
    data = client.get("/api/web/referral", headers=cookie).json()
    assert len(data["code"]) == 6
    assert con.execute("SELECT referral_code FROM users WHERE login = 'mira'").fetchone()[0] == data["code"]
