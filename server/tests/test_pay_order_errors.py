"""Отказы `POST /api/pay/orders`: каждый — одна строка WARNING в журнал, в Telegram — только отказ кассы."""
import asyncio
import logging

import pytest
from fastapi.testclient import TestClient

from sonar import pay_notify, payments, subs
from sonar.config import Settings
from sonar.pay_notify import PayLog
from sonar.platega import PlategaError
from sonar.web import create_app

from test_payments import FakePlatega, add_user, order

LOGGER = "sonar.api.pay"
KEY = "sec-ret-0123"
GROUP = -1003910646265


class FakeBot:
    def __init__(self):
        self.sent = []

    async def send_message(self, **kw):
        self.sent.append(kw)


@pytest.fixture
def bot():
    return FakeBot()


@pytest.fixture
def app(con, tmp_path, bot):
    app = create_app(con, Settings(data_dir=tmp_path, platega_merchant_id="merch-0456", platega_secret=KEY))
    app.state.platega = FakePlatega()
    app.state.settings.platega_methods = (2, 11)
    app.state.pay_log = PayLog(bot, GROUP)
    return app


@pytest.fixture
def client(app):
    return TestClient(app, base_url="http://testserver")


def refusals(caplog):
    return [r for r in caplog.records if r.name == LOGGER and r.levelno == logging.WARNING
            and r.getMessage().startswith("заказ не создан")]


def one_refusal(caplog, status, code):
    rows = refusals(caplog)
    assert len(rows) == 1, caplog.text
    line = rows[0].getMessage()
    assert f": {status} {code} " in line
    assert KEY not in caplog.text and "merch-0456" not in caplog.text
    return line


@pytest.fixture(autouse=True)
def _level(caplog):
    caplog.set_level(logging.INFO, logger=LOGGER)


def test_agree_required(client, con, caplog, bot):
    add_user(con, "bob")
    assert order(client, agree=False).status_code == 400
    line = one_refusal(caplog, 400, "agree_required")
    assert line.endswith("plan=echo period=3m method=2 user=@bob")
    assert bot.sent == []


def test_bad_plan(client, con, caplog, bot):
    add_user(con, "bob")
    assert order(client, plan="gold").status_code == 400
    assert one_refusal(caplog, 400, "bad_plan").endswith("plan=gold period=3m method=2 user=@bob")
    assert bot.sent == []


def test_bad_method(client, con, caplog, bot):
    add_user(con, "bob")
    assert order(client, method=14).status_code == 400
    assert one_refusal(caplog, 400, "bad_method").endswith("plan=echo period=3m method=14 user=@bob")
    assert bot.sent == []


def test_user_not_found(client, con, caplog, bot):
    add_user(con, "bob")
    assert order(client, username="nobody").status_code == 404
    assert one_refusal(caplog, 404, "user_not_found").endswith("plan=echo period=3m method=2 user=@nobody")
    assert bot.sent == []


def test_plan_lower(client, con, caplog, bot):
    bob = add_user(con, "bob")
    subs.grant(con, bob, "echo", 30)
    assert order(client, plan="ping", period="1m").status_code == 409
    assert one_refusal(caplog, 409, "plan_lower").endswith("plan=ping period=1m method=2 user=@bob")
    assert bot.sent == []


def test_too_many_orders(client, con, caplog, bot):
    add_user(con, "bob")
    for _ in range(payments.OPEN_ORDERS_PER_HOUR):
        assert order(client).status_code == 201
    caplog.clear()
    assert order(client).status_code == 429
    assert one_refusal(caplog, 429, "too_many_orders").endswith("plan=echo period=3m method=2 user=@bob")
    assert bot.sent == []


def test_payments_off(con, tmp_path, caplog):
    client = TestClient(create_app(con, Settings(data_dir=tmp_path, platega_secret=KEY)))
    add_user(con, "bob")
    assert order(client).status_code == 503
    # до разбора тела не дошли: поля неизвестны
    assert one_refusal(caplog, 503, "payments_off").endswith("plan=- period=- method=- user=-")


def test_bad_json(client, caplog):
    r = client.post("/api/pay/orders", content=b"{oops", headers={"content-type": "application/json"})
    assert r.status_code == 400
    assert one_refusal(caplog, 400, "bad_json").endswith("plan=- period=- method=- user=-")


def test_provider_error_is_logged_and_sent_to_support(client, app, con, caplog, bot):
    add_user(con, "bob")
    app.state.platega.fail = True
    assert order(client).status_code == 502
    assert con.execute("SELECT status FROM payments").fetchone()[0] == "failed"
    line = one_refusal(caplog, 502, "provider_error")
    assert line.endswith("plan=echo period=3m method=2 user=@bob")
    crashes = [r for r in caplog.records if r.name == LOGGER and r.levelno == logging.ERROR]
    assert len(crashes) == 1 and "нет связи" in crashes[0].getMessage()
    assert crashes[0].exc_info is None
    assert len(bot.sent) == 1
    text = bot.sent[0]["text"]
    assert "касса не создала платёж: нет связи" in text and "@bob" in text and KEY not in text


def test_provider_log_redacts_exception_chain(client, app, con, caplog, bot):
    add_user(con, "bob")

    async def fail(**kwargs):
        raise PlategaError(f"401 {KEY} merch-0456 a@b.ru") from ValueError("private cause")

    app.state.platega.create = fail
    assert order(client).status_code == 502
    for text in (caplog.text, bot.sent[0]["text"]):
        assert "401" in text
        assert all(raw not in text for raw in (KEY, "merch-0456", "a@b.ru", "private cause"))


def test_provider_error_without_group_is_silent(client, app, con, caplog):
    add_user(con, "bob")
    app.state.pay_log = None
    app.state.platega.fail = True
    assert order(client).status_code == 502
    one_refusal(caplog, 502, "provider_error")


def test_weird_fields_cannot_forge_log_lines(client, con, caplog):
    add_user(con, "bob")
    r = order(client, plan="a" * 100 + "\n2026 INFO fake line", period=["x"], method=2.5, username="x\nHACK")
    assert r.status_code == 400
    line = one_refusal(caplog, 400, "bad_plan")
    assert "\n" not in line and "a" * 41 not in line
    assert "period=<list>" in line and "user='x\\nHACK'" in line


def test_trailing_newline_does_not_split_log_line(client, con, caplog):
    add_user(con, "bob")
    r = order(client, plan="echo\n", username="@bob")
    assert r.status_code == 400
    line = one_refusal(caplog, 400, "bad_plan")
    assert "\n" not in line and "plan='echo\\n'" in line and "user=@bob" in line


def test_unexpected_exception_is_logged_with_fields_and_reraised(app, con, caplog):
    add_user(con, "bob")

    async def boom(*a, **kw):
        raise RuntimeError("boom")
    app.state.platega.create = boom
    client = TestClient(app, base_url="http://testserver", raise_server_exceptions=False)
    assert order(client).status_code == 500
    rows = [r for r in caplog.records if r.name == LOGGER and "500 unexpected" in r.getMessage()]
    assert len(rows) == 1 and rows[0].getMessage().endswith("plan=echo period=3m method=2 user=@bob: RuntimeError")


def test_order_error_dedup_by_text(app, con, bot):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2, 11))
    st = app.state
    assert asyncio.run(pay_notify.order_error(st, o, PlategaError("нет связи"))) is True
    assert asyncio.run(pay_notify.order_error(st, o, PlategaError("нет связи"))) is False
    assert len(bot.sent) == 1
    # другой текст — своё сообщение; секрет и почта вычищаются
    assert asyncio.run(pay_notify.order_error(st, o, PlategaError(f"401, ключ {KEY}, a@b.ru"))) is True
    assert len(bot.sent) == 2
    assert KEY not in bot.sent[1]["text"] and "a@b.ru" not in bot.sent[1]["text"]


def test_order_error_without_group_or_with_broken_send(app, con, bot, caplog):
    bob = add_user(con, "bob")
    o = payments.create(con, bob, "echo", "3m", 2, (2, 11))
    app.state.pay_log = None
    assert asyncio.run(pay_notify.order_error(app.state, o, PlategaError("x"))) is False

    class Broken:
        async def send(self, text):
            raise RuntimeError(f"Forbidden {KEY} private@example.com")
    app.state.pay_log = Broken()
    assert asyncio.run(pay_notify.order_error(app.state, o, PlategaError("x"))) is False
    assert "RuntimeError" in caplog.text
    assert KEY not in caplog.text and "private@example.com" not in caplog.text
