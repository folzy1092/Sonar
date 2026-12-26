"""SVC-04. Изолированная смена настроек между заказами. Касса и бот существуют только в тесте."""
import asyncio
import os
from unittest.mock import AsyncMock

import pytest

from sonar import config, payments, platega_live, startup_environment as startup, subs
from test_payments import add_user
from test_platega_live import Bank, HOOK, TOPUP, live, normal, write_pair  # noqa: F401


def test_rejected_rotation_between_orders_keeps_old_callbacks_and_recovers(live, con, caplog):
    app, client, path, owner = live
    notices = AsyncMock()
    st = app.state
    st.on_platega_reload = notices
    # Первый заказ выдан по паре из настроек процесса. Файла ещё нет.
    path.unlink()
    previous = st.platega
    first_user = add_user(con, "alice")
    first = normal(client, "alice")
    assert first.status_code == 201 and not Bank.probes
    oid = first.json()["order_id"]
    order = payments.get(con, oid)
    assert platega_live.for_order(st, order) is previous

    # Вторая пара пока не прошла проверку. Старый заказ можно сверить по прежней привязке.
    write_pair(path, "merchant-b", "secret-a")
    for _ in range(2):
        assert client.post(TOPUP, json={"amount": 37}).status_code == 503
    assert not platega_live.checkout_ready(st)
    assert notices.await_count == 1 and notices.await_args.args[0] == "rejected"
    assert "401" in notices.await_args.args[1]
    assert con.execute("SELECT count(*) FROM payments").fetchone()[0] == 1
    assert payments.balance(con, owner) == 0
    previous.states[order.provider_id]["status"] = "CONFIRMED"
    event = {"id": order.provider_id, "payload": oid, "status": "CONFIRMED"}
    assert client.post(HOOK, json=event).status_code == 200
    assert subs.effective(con, first_user).plan == "ping"

    write_pair(path, "merchant-b", "secret-b")
    assert client.post(TOPUP, json={"amount": 37}).status_code == 200
    current = st.platega
    assert platega_live.checkout_ready(st) and current is not previous
    assert Bank.probes == [("merchant-b", "secret-a"), ("merchant-b", "secret-b")]
    assert [call.args[0] for call in notices.await_args_list] == ["rejected", "active"]
    second = payments.get(con, current.created[0]["order_id"])
    assert platega_live.for_order(st, order) is previous
    assert platega_live.for_order(st, second) is current
    assert payments.quote_for(con, oid)["quoted_merchant_id"] == previous.merchant_id
    assert payments.quote_for(con, second.id)["quoted_merchant_id"] == current.merchant_id
    current.states[second.provider_id]["status"] = "CONFIRMED"
    for _ in range(2):
        assert client.post(HOOK, json=event).status_code == 200
        assert client.post(HOOK, json={"id": second.provider_id, "payload": second.id,
                                      "status": "CONFIRMED"}).status_code == 200
    assert set(previous.gets) == {order.provider_id} and set(current.gets) == {second.provider_id}
    assert payments.balance(con, owner) == 37
    assert con.execute("SELECT count(*) FROM subscriptions").fetchone()[0] == 1
    assert con.execute("SELECT count(*) FROM balance_ledger").fetchone()[0] == 1
    for value in Bank.accepted.values():
        assert value not in caplog.text + repr(notices.await_args_list)


@pytest.mark.parametrize("enabled", [False, True])
def test_startup_ignores_disabled_dependencies_and_never_reports_values(monkeypatch, tmp_path, enabled):
    # Содержимое тестового файла и окружения различается намеренно.
    path = tmp_path / "startup.fixture"
    path.write_text("PAYMENTS_ENABLED=1\nPLATEGA_SECRET=fixture-file\nPLATEGA_MERCHANT_ID=fixture-issuer\n")
    environment = {
        "SONAR_DATA_DIR": str(tmp_path / "data"), "SONAR_BACKUP_REMOTE": "local",
        "SONAR_BACKUP_ENCRYPTION": "0", "SONAR_BOT_TOKEN": "123456:fixture-token",
        "SONAR_OWNER_TG_ID": "42", "SONAR_LOG_CHAT_ID": "-101",
        "PAYMENTS_ENABLED": "1" if enabled else "0", "PLATEGA_SECRET": "",
        "SONAR_LAUNCH_TELEMETRY_ENABLED": "0", "SONAR_LAUNCH_TELEMETRY_HMAC_KEY": "unused",
        "SONAR_PROMOTIONS_ENABLED": "0", "SONAR_PROMO_METHOD_MINIMUMS": "unused",
        "SONAR_TEST_TOPUP_ENABLED": "0", "PLATEGA_METHODS": "11",
        "PLATEGA_SBP_BUYER_FEE_PERCENT": "unused",
    }
    monkeypatch.setattr(os, "environ", environment)
    settings = config.load(path, startup_report=True)
    assert not settings.payments_enabled and not settings.platega_secret
    assert settings.platega_merchant_id == "fixture-issuer"
    issues = startup.inspect()
    assert [item.name for item in issues] == (["PLATEGA_SECRET"] if enabled else [])

    bot = AsyncMock()

    async def run():
        return await startup.schedule_group(bot, issues)

    assert asyncio.run(run())
    bot.send_message.assert_awaited_once()
    report = bot.send_message.await_args.kwargs
    assert report["chat_id"] == -101
    assert ("PLATEGA_SECRET" in report["text"]) == enabled
    assert ("проблем не найдено" in report["text"]) == (not enabled)
    for marker in ("fixture-file", "fixture-issuer", "fixture-token", "unused", str(tmp_path)):
        assert marker not in report["text"]
