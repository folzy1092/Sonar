"""No actual credentials, network or payment; exercise real checkout/callback routes."""
import asyncio
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

from sonar import payments, platega_live, subs, web_sessions
from sonar.config import Settings
from sonar.platega import Platega, Created
from sonar.web import create_app
from test_payments import add_user

HOOK = "/api/pay/platega/callback"
TOPUP = "/api/web/profile/test-topup"


class Bank(Platega):
    instances = []
    probes = []
    accepted = {"merchant-a": "secret-a", "merchant-b": "secret-b"}

    def __init__(self, *args):
        super().__init__(*args)
        self.created, self.states, self.gets = [], {}, []
        self.instances.append(self)

    async def balance_probe(self):
        self.probes.append((self.merchant_id, self.secret))
        return 200 if self.accepted.get(self.merchant_id) == self.secret else 401

    async def create(self, **kw):
        assert self.accepted.get(self.merchant_id) == self.secret
        self.created.append(kw)
        tid = f"{self.merchant_id}-{len(self.created)}"
        self.states[tid] = {"id": tid, "payload": kw["order_id"], "merchantId": self.merchant_id,
                            "status": "PENDING", "paymentMethod": "SBPQR",
                            "paymentDetails": {"currency": "RUB", "amount": Decimal(kw["amount"]) * Decimal("1.01")}}
        return Created(tid, "https://pay.invalid/" + tid)

    async def status(self, tid):
        self.gets.append(tid)
        return self.states.get(tid)


def write_pair(path, merchant="merchant-a", secret="secret-a"):
    path.write_text(f"PLATEGA_MERCHANT_ID={merchant}\nPLATEGA_SECRET={secret}\n")


@pytest.fixture
def live(con, tmp_path, monkeypatch):
    from sonar import web
    Bank.instances, Bank.probes = [], []
    monkeypatch.setattr(Bank, "accepted", {"merchant-a": "secret-a", "merchant-b": "secret-b"})
    monkeypatch.setattr(web, "Platega", Bank)
    monkeypatch.setattr(platega_live, "Platega", Bank)
    path = tmp_path / "synthetic.env"
    write_pair(path)
    settings = Settings(data_dir=tmp_path, payments_enabled=True, owner_tg_id=42, test_topup_enabled=True,
                        platega_sbp_buyer_fee_percent="1", platega_merchant_id="merchant-a",
                        platega_secret="secret-a", platega_env_path=path)
    app = create_app(con, settings)
    uid = add_user(con, "bob")
    con.execute("UPDATE users SET tg_id=42 WHERE id=?", (uid,))
    token = web_sessions.create(con, uid, None)
    client = TestClient(app, base_url="https://try-sonar.ru",
                        headers={"Origin": settings.site_url}, cookies={"sonar_web": token})
    return app, client, path, uid


def normal(client, username):
    return client.post("/api/pay/orders", json={"username": username, "plan": "ping",
                                                "period": "1m", "method": 2, "agree": True})


def test_new_topup_uses_new_pair_and_old_order_keeps_old_bank(live, con):
    app, client, path, uid = live
    old = app.state.platega
    other = add_user(con, "alice")
    first = normal(client, "alice")
    assert first.status_code == 201, first.text
    oid = first.json()["order_id"]
    write_pair(path, "merchant-b", "secret-b")
    started = client.post(TOPUP, json={"amount": 10})
    assert started.status_code == 200, started.text
    new = app.state.platega
    assert new is not old and Bank.probes == [("merchant-a", "secret-a"), ("merchant-b", "secret-b")]
    assert len(old.created) == len(new.created) == 1
    assert payments.quote_for(con, oid)["quoted_merchant_id"] == "merchant-a"
    old.states["merchant-a-1"]["status"] = "CONFIRMED"
    new.states["merchant-b-1"]["status"] = "CONFIRMED"
    for _ in range(2):
        assert client.post(HOOK, json={"id": "merchant-a-1", "payload": oid, "status": "CONFIRMED"}).status_code == 200
        assert client.post(HOOK, json={"id": "merchant-b-1", "payload": new.created[0]["order_id"], "status": "CONFIRMED"}).status_code == 200
    assert subs.effective(con, other).plan == "ping"
    assert payments.balance(con, uid) == 10
    assert set(old.gets) == {"merchant-a-1"} and set(new.gets) == {"merchant-b-1"}


def test_rejected_pair_pauses_checkout_without_creating_order(live, con, caplog):
    app, client, path, uid = live
    old = app.state.platega
    write_pair(path, "merchant-b", "secret-a")
    for _ in range(2):
        assert client.post(TOPUP, json={"amount":10}).status_code == 503
    assert Bank.probes == [("merchant-b", "secret-a")]
    assert not old.created and not con.execute("SELECT id FROM payments").fetchone()
    assert "secret-a" not in caplog.text and "merchant-b" not in caplog.text
    write_pair(path, "merchant-b", "secret-b")
    assert client.post(TOPUP, json={"amount":10}).status_code == 200


def test_restart_does_not_send_old_order_to_new_merchant(live, con):
    app, client, path, uid = live
    other = add_user(con, "alice")
    oid = normal(client, "alice").json()["order_id"]
    write_pair(path, "merchant-b", "secret-b")
    asyncio.run(app.state.platega_live.refresh())
    # New process starts with the newly configured merchant; old secret is not persisted.
    settings = app.state.settings
    new_app = create_app(con, settings)
    assert platega_live.for_order(new_app.state, payments.get(con, oid)) is None
    other_client = TestClient(new_app)
    assert other_client.post(HOOK, json={"id":"merchant-a-1","payload":oid,"status":"CONFIRMED"}).status_code == 503
    assert not new_app.state.platega.gets
    assert not subs.effective(con, other)


def test_same_merchant_secret_rotation_preserves_order(live, con):
    app, client, path, uid = live
    assert client.post(TOPUP, json={"amount":10}).status_code == 200
    old = app.state.platega
    oid = old.created[0]["order_id"]
    Bank.accepted["merchant-a"] = "new-secret"
    write_pair(path, "merchant-a", "new-secret")
    asyncio.run(app.state.platega_live.refresh())
    new = app.state.platega
    assert new.secret == "new-secret" and platega_live.for_order(app.state, payments.get(con, oid)) is new
    new.states = old.states
    new.states["merchant-a-1"]["status"] = "CONFIRMED"
    assert client.post(HOOK, json={"id":"merchant-a-1","payload":oid,"status":"CONFIRMED"}).status_code == 200
    assert payments.balance(con, uid) == 10


@pytest.mark.parametrize("value", ["PLATEGA_SECRET=secret-b\n", "PLATEGA_MERCHANT_ID=merchant-b\nPLATEGA_SECRET=\n",
    "PLATEGA_MERCHANT_ID=merchant-b\nPLATEGA_SECRET=secret-b\nPLATEGA_SECRET=other\n",
    "PLATEGA_MERCHANT_ID=merchant-b\nPLATEGA_SECRET=${SOMETHING}\n"])
def test_partial_or_ambiguous_pair_never_probed(live, value):
    app, client, path, uid = live
    path.write_text(value)
    assert client.post(TOPUP, json={"amount":10}).status_code == 503
    assert not Bank.probes and not app.state.platega.created


def test_pair_changed_during_probe_not_activated(live, monkeypatch):
    app, client, path, uid = live
    old = app.state.platega
    write_pair(path, "merchant-b", "secret-b")
    async def probe(self):
        write_pair(path, "merchant-a", "secret-a")
        return 200
    monkeypatch.setattr(Bank, "balance_probe", probe)
    assert client.post(TOPUP, json={"amount":10}).status_code == 503
    assert app.state.platega is old and not old.created
    assert client.post(TOPUP, json={"amount":10}).status_code == 200


def test_rotation_during_checkout_keeps_quote_and_callback_on_original_bank(live, con, monkeypatch):
    app, client, path, uid = live
    old = app.state.platega
    create = old.create
    async def create_and_rotate(**kw):
        result = await create(**kw)
        write_pair(path, "merchant-b", "secret-b")
        await app.state.platega_live.refresh()
        return result
    monkeypatch.setattr(old, "create", create_and_rotate)
    assert client.post(TOPUP, json={"amount":10}).status_code == 200
    oid = old.created[0]["order_id"]
    assert payments.quote_for(con, oid)["quoted_merchant_id"] == "merchant-a"
    assert app.state.platega.merchant_id == "merchant-b" and not app.state.platega.gets
    old.states["merchant-a-1"]["status"] = "CONFIRMED"
    assert client.post(HOOK, json={"id":"merchant-a-1","payload":oid,"status":"CONFIRMED"}).status_code == 200
    assert payments.balance(con, uid) == 10


def test_unbound_legacy_order_held_on_rotation(live, con):
    app, client, path, uid = live
    legacy = payments.create(con, uid, "ping", "1m", 2, (2,))
    assert payments.attach(con, legacy.id, "legacy-transaction")
    write_pair(path, "merchant-b", "secret-b")
    asyncio.run(app.state.platega_live.refresh())
    assert platega_live.for_order(app.state, legacy) is None
    assert client.post(HOOK, json={"id":"legacy-transaction","payload":legacy.id,"status":"CONFIRMED"}).status_code == 503
    assert not app.state.platega.gets and payments.get(con, legacy.id).status == "pending"


def test_notice_once_per_real_rotation_and_never_keys(live):
    app, _, path, _ = live
    events = []
    async def notice(code, msg):
        events.append((code, msg))
    app.state.on_platega_reload = notice
    for pair in [("merchant-b","secret-b"), ("merchant-b","secret-b"), ("merchant-a","secret-a")]:
        write_pair(path, *pair)
        asyncio.run(app.state.platega_live.refresh())
    assert [code for code, _ in events] == ["active", "active"]
    assert all("secret-" not in msg and "merchant-" not in msg for _, msg in events)


def test_panel_only_does_not_require_env_file(live):
    app, client, path, _ = live
    path.unlink()
    assert client.post(TOPUP, json={"amount":10}).status_code == 200
    assert not Bank.probes


def test_initial_wrong_pair_never_creates_payment(live, con):
    app, client, path, uid = live
    Bank.accepted["merchant-a"] = "different-secret"
    assert client.post(TOPUP, json={"amount":10}).status_code == 503
    assert Bank.probes == [("merchant-a","secret-a")]
    assert not app.state.platega.created
    assert not con.execute("SELECT id FROM payments").fetchone()


def test_first_installation_holds_unknown_legacy_but_preserves_verified_merchant(con, tmp_path, monkeypatch):
    from sonar import web
    monkeypatch.setattr(web, "Platega", Bank)
    uid = add_user(con, "bob")
    unknown = payments.create(con, uid, "ping", "1m", 2, (2,))
    bound = payments.create(con, uid, "echo", "1m", 2, (2,), sbp_fee="1")
    assert payments.attach(con, unknown.id, "unknown-tx")
    assert payments.attach(con, bound.id, "known-tx")
    con.execute("UPDATE payment_sbp_quotes SET quoted_provider_id=?, quoted_merchant_id=? WHERE order_id=?",
                ("known-tx", "merchant-b", bound.id))
    path = tmp_path / "synthetic.env"
    write_pair(path, "merchant-b", "secret-b")
    app = create_app(con, Settings(data_dir=tmp_path, payments_enabled=True, platega_merchant_id="merchant-b",
                                  platega_secret="secret-b", platega_env_path=path))
    assert platega_live.for_order(app.state, unknown) is None
    assert platega_live.for_order(app.state, bound) is app.state.platega
    assert [r[0] for r in con.execute("SELECT merchant_id FROM payment_merchant_bindings WHERE order_id=?", (unknown.id,))] == [""]



def test_partial_file_removed_does_not_fall_back_to_old_panel_keys(live):
    app, client, path, _ = live
    path.write_text("PLATEGA_SECRET=secret-b\n")
    assert client.post(TOPUP, json={"amount":10}).status_code == 503
    path.unlink()
    assert client.post(TOPUP, json={"amount":10}).status_code == 503
    assert not app.state.platega.created
    write_pair(path, "merchant-b", "secret-b")
    assert client.post(TOPUP, json={"amount":10}).status_code == 200


def test_rejected_rotation_distinguishes_temporary_failure_from_invalid_pair(live, monkeypatch, caplog):
    app, client, path, _ = live
    events = []
    codes = iter([503, 401, 200])

    async def notice(code, message):
        events.append((code, message))

    async def probe(self):
        return next(codes)

    app.state.on_platega_reload = notice
    monkeypatch.setattr(Bank, "balance_probe", probe)
    old = app.state.platega
    write_pair(path, "merchant-b", "secret-a")
    assert client.post(TOPUP, json={"amount": 10}).status_code == 503
    write_pair(path, "merchant-a", "secret-b")
    assert client.post(TOPUP, json={"amount": 10}).status_code == 503
    assert app.state.platega is old and not old.created
    assert [code for code, _ in events] == ["unavailable", "rejected"]
    assert "503" in events[0][1] and "401" in events[1][1]
    assert all(value not in caplog.text + str(events) for value in ("merchant-", "secret-"))
    write_pair(path, "merchant-b", "secret-b")
    assert client.post(TOPUP, json={"amount": 10}).status_code == 200
    assert events[-1][0] == "active"
    assert app.state.platega.merchant_id == "merchant-b" and not old.created


def test_synthetic_process_and_file_pair_used_at_distinct_stages(live, con, monkeypatch, tmp_path, caplog):
    import os
    from sonar import config

    _, _, path, _ = live
    panel = "p" * 10
    saved = "f" * 64
    write_pair(path, "merchant-b", saved)
    monkeypatch.setattr(os, "environ", {
        "PAYMENTS_ENABLED": "1", "PLATEGA_MERCHANT_ID": "merchant-a", "PLATEGA_SECRET": panel,
        "SONAR_DATA_DIR": str(tmp_path / "data"), "PLATEGA_SBP_BUYER_FEE_PERCENT": "1",
    })
    Bank.accepted["merchant-b"] = saved
    settings = config.load(path, startup_report=True)
    app = create_app(con, settings)
    initial = app.state.platega
    assert initial.merchant_id == "merchant-a" and initial.secret == panel
    assert normal(TestClient(app), "bob").status_code == 201
    assert Bank.probes == [("merchant-b", saved)]
    assert not initial.created and app.state.platega.merchant_id == "merchant-b"
    assert os.environ["PLATEGA_SECRET"] == panel
    assert panel not in caplog.text and saved not in caplog.text
    oid = app.state.platega.created[0]["order_id"]
    assert platega_live.for_order(app.state, payments.get(con, oid)) is app.state.platega
