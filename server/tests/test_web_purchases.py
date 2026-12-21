"""Кабинет сайта, вкладка «Покупки» (WEB_ACCOUNT Э5): `GET /api/web/purchases` — заказы и траты баланса по cookie."""
import pytest
from fastapi.testclient import TestClient

from sonar import payments
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

ORIGIN = {"Origin": "https://try-sonar.ru"}
PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 239}
PASSWORD = "secret-pass"
T0 = 1_800_000_000_000


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=api_auth.REGISTER_PER_IP, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def register(client, login) -> dict:
    r = client.post("/api/auth/register", json={"login": login, "password": PASSWORD, "device": PHONE})
    assert r.status_code == 200, r.text
    r = client.post("/api/web/login", json={"login": login, "password": PASSWORD}, headers=ORIGIN)
    assert r.status_code == 200, r.text
    token = r.headers["set-cookie"].split("sonar_web=", 1)[1].split(";", 1)[0]
    return {"Cookie": f"sonar_web={token}"}


@pytest.fixture
def cookie(client):
    return register(client, "mira")


def uid(con, login="mira") -> str:
    return con.execute("SELECT id FROM users WHERE login = ?", (login,)).fetchone()[0]


def add_order(con, user, oid, created_at, status="paid", plan="echo", months=1, amount=285, method=2):
    paid_at = created_at + 1000 if status == "paid" else None
    con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, status, created_at, updated_at, paid_at)"
                " VALUES (?,?,?,?,?,?,?,?,?,?)", (oid, user, plan, months, amount, method, status, created_at, created_at, paid_at))


def get(client, cookie, **params):
    return client.get("/api/web/purchases", params=params, headers=cookie)


def test_empty_list(client, cookie):
    r = get(client, cookie)

    assert r.status_code == 200
    assert r.json() == {"items": [], "next_before": None}


def test_other_users_orders_are_hidden(client, con, cookie):
    register(client, "oleg")
    add_order(con, uid(con, "oleg"), "p_oleg", T0)
    add_order(con, uid(con), "p_mira", T0 + 1)

    items = get(client, cookie).json()["items"]

    assert [i["id"] for i in items] == ["p_mira"]


def test_abandoned_orders_are_hidden(client, con, cookie):
    add_order(con, uid(con), "p_topup", T0, plan=payments.TEST_TOPUP_PLAN, amount=10)
    for n, status in enumerate(("created", "failed", "canceled", "mismatch")):
        add_order(con, uid(con), f"p_hidden_{status}", T0 + n, status=status)
    for n, status in enumerate(("pending", "paid", "disputed", "refunded", "chargeback")):
        add_order(con, uid(con), f"p_shown_{status}", T0 + 10 + n, status=status)

    items = get(client, cookie).json()["items"]

    assert sorted(i["status"] for i in items) == ["chargeback", "disputed", "paid", "pending", "refunded"]


def test_order_fields(client, con, cookie):
    add_order(con, uid(con), "p_1", T0, plan="pod", months=3, amount=1150, method=11)
    add_order(con, uid(con), "p_2", T0 - 1, method=None, status="pending")

    first, second = get(client, cookie).json()["items"]

    assert first == {"id": "p_1", "kind": "order", "plan": "pod", "months": 3, "amount": 1150, "currency": "RUB",
                     "method": "card", "status": "paid", "created_at": T0, "paid_at": T0 + 1000}
    assert second["method"] is None and second["paid_at"] is None


def test_balance_purchase_is_listed_with_method_balance(client, con, cookie):
    user = uid(con)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 5000, 'referral', ?)", (user, T0))
    payments.pay_from_balance(con, user, "echo", "3m", now=T0 + 5)

    [item] = get(client, cookie).json()["items"]

    assert item["kind"] == "balance" and item["method"] == "balance" and item["status"] == "paid"
    assert item["plan"] == "echo" and item["months"] == 3
    assert item["amount"] == payments.price("echo", "3m")
    assert item["created_at"] == T0 + 5 and item["paid_at"] == T0 + 5


def test_balance_purchase_after_revoke_keeps_months(client, con, cookie):
    from sonar import subs
    user = uid(con)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 5000, 'referral', ?)", (user, T0))
    payments.pay_from_balance(con, user, "echo", "6m", now=T0 + 5)
    subs.revoke(con, user, now=T0 + 10)

    [item] = get(client, cookie).json()["items"]

    assert item["months"] == 6


def test_pagination_merges_both_sources_without_gaps_or_duplicates(client, con, cookie):
    user = uid(con)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?, 100000, 'referral', ?)", (user, T0))
    expected = []
    for n in range(45):
        created = T0 + 100 + n // 3 * 10  # по три строки на одну и ту же миллисекунду
        if n % 3 == 2:
            sub_id = payments.pay_from_balance(con, user, "ping", "1m", now=created)
            expected.append((created, f"b_{sub_id}"))
        else:
            add_order(con, user, f"p_{n:02d}", created)
            expected.append((created, f"p_{n:02d}"))

    seen, before = [], None
    for _ in range(10):
        params = {"limit": 7, **({"before": before} if before else {})}
        body = get(client, cookie, **params).json()
        seen += [i["id"] for i in body["items"]]
        before = body["next_before"]
        if before is None:
            break

    assert seen == [i for _, i in sorted(expected, reverse=True)]


def test_default_limit_is_20_and_cursor_by_bare_created_at(client, con, cookie):
    for n in range(25):
        add_order(con, uid(con), f"p_{n:02d}", T0 + n)

    body = get(client, cookie).json()
    older = get(client, cookie, before=str(T0 + 5)).json()

    assert len(body["items"]) == 20 and body["next_before"] is not None
    assert [i["created_at"] for i in older["items"]] == [T0 + 4, T0 + 3, T0 + 2, T0 + 1, T0]
    assert older["next_before"] is None


@pytest.mark.parametrize("params", [{"limit": "abc"}, {"limit": "0"}, {"limit": "51"}, {"limit": "-3"},
                                    {"before": "xyz"}, {"before": ":p_1"}])
def test_garbage_params_are_rejected(client, cookie, params):
    r = get(client, cookie, **params)

    assert r.status_code == 400
    assert r.json()["error"]["code"] == "bad_request"


def test_limit_maximum_is_accepted(client, cookie):
    assert get(client, cookie, limit=50).status_code == 200


def test_without_cookie_is_unauthorized(client):
    r = client.get("/api/web/purchases")

    assert r.status_code == 401
    assert r.json()["error"]["code"] == "unauthorized"
