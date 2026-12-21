"""Админка «Оплаты», вторая часть: платежи в карточке пользователя и ручная корректировка баланса (B4), CSV (B5),
дашборд выручки и комиссии (B6), возврат (F)."""
import asyncio

import pytest
from fastapi.testclient import TestClient

from sonar import payments
from sonar.admin import payments as admin_pay
from sonar.admin import prefs
from sonar.db import now_ms
from sonar.platega import PlategaError
from tests.test_admin_payments import (FakePlatega, _panel_helper, act, add_order, add_user, audit_rows, csrf,  # noqa: F401
                                       site, sub_count)

DAY = 86_400_000


def ledger(con, uid):
    return [dict(r) for r in con.execute("SELECT * FROM balance_ledger WHERE user_id = ? ORDER BY id", (uid,))]


def adjust(client, uid, amount, reason, token=None):
    token = token or csrf(client.get(f"/admin/users/{uid}").text)
    return client.post(f"/admin/users/{uid}/balance", data={"csrf": token, "amount": amount, "reason": reason},
                       follow_redirects=False)


def mark_paid(con, oid, at=None, status="paid"):
    at = at or now_ms()
    con.execute("UPDATE payments SET status = ?, paid_at = ?, updated_at = ? WHERE id = ?", (status, at, at, oid))


# ---- B4: «Платежи» в карточке пользователя ----

def test_user_card_shows_orders_balance_and_ledger(site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "paid", amount=765)
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, payment_id, created_at) VALUES (?,?,?,?,?)",
                (bob, 150, "referral", oid, now_ms()))
    con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?,?,?,?)", (bob, -50, "spend", now_ms()))
    html = site.owner.get(f"/admin/users/{bob}").text
    assert f"/admin/payments/{oid}" in html and "баланс 100" in html
    assert "Начисление пригласившему" in html and "Оплата Deep с баланса" in html and "Корректировка баланса" in html


def test_adjust_needs_reason_and_valid_amount(site, con):
    bob = add_user(con, "bob")
    assert adjust(site.owner, bob, "+500", "  ").headers["location"].endswith("e=bal_need_reason")
    for bad in ("", "abc", "0", "+0", "1.5", "100001", "-"):
        assert adjust(site.owner, bob, bad, "причина").headers["location"].endswith("e=bal_bad_amount"), bad
    assert adjust(site.owner, bob, "+500", "x" * 301).headers["location"].endswith("e=pay_reason_long")
    assert ledger(con, bob) == [] and not audit_rows(con, "balance_adjust")


def test_adjust_writes_ledger_and_audit(site, con):
    bob = add_user(con, "bob")
    r = adjust(site.owner, bob, "+500", "компенсация за сбой оплаты")
    assert r.headers["location"] == f"/admin/users/{bob}?m=bal_done"
    rows = ledger(con, bob)
    assert [(x["delta"], x["reason"], x["payment_id"]) for x in rows] == [(500, "admin_adjust", None)]
    assert payments.balance(con, bob) == 500
    a = audit_rows(con, "balance_adjust")
    assert len(a) == 1 and a[0]["target"] == bob and a[0]["admin"] == "folzy"
    assert "компенсация за сбой оплаты" in a[0]["detail"] and '"after": 500' in a[0]["detail"]
    assert adjust(site.owner, bob, "−200", "вернули лишнее").headers["location"].endswith("m=bal_done")   # длинное тире
    assert payments.balance(con, bob) == 300
    html = site.owner.get(f"/admin/users/{bob}").text
    assert "Корректировка админом" in html and "+500" in html


def test_adjust_cannot_go_negative(site, con):
    bob = add_user(con, "bob")
    adjust(site.owner, bob, "+100", "старт")
    r = adjust(site.owner, bob, "-101", "слишком много")
    assert r.headers["location"].endswith("e=bal_negative")
    assert payments.balance(con, bob) == 100 and len(ledger(con, bob)) == 1
    assert adjust(site.owner, bob, "-100", "ровно в ноль").headers["location"].endswith("m=bal_done")
    assert payments.balance(con, bob) == 0


def test_adjust_unknown_user_and_csrf(site, con):
    bob = add_user(con, "bob")
    token = csrf(site.owner.get(f"/admin/users/{bob}").text)
    assert adjust(site.owner, "u_nope", "+5", "x", token).headers["location"].endswith("e=bal_no_user")
    assert adjust(site.owner, bob, "+5", "x", "bad").headers["location"].endswith("e=csrf")
    assert ledger(con, bob) == []


def test_adjust_not_owner_is_forbidden(site, con):
    bob = add_user(con, "bob")
    helper = _panel_helper(site)
    page = helper.get(f"/admin/users/{bob}")
    assert page.status_code == 200 and "Корректировка баланса" not in page.text and "баланс 0" in page.text
    token = csrf(helper.get("/admin/").text)
    r = helper.post(f"/admin/users/{bob}/balance", data={"csrf": token, "amount": "+500", "reason": "я помощник"},
                    follow_redirects=False)
    assert r.status_code == 403
    assert ledger(con, bob) == [] and not audit_rows(con, "balance_adjust")


# ---- B5: CSV ----

def test_csv_has_bom_and_applies_filter(site, con):
    bob, amy = add_user(con, "bob"), add_user(con, "amy")
    paid = add_order(con, bob, "paid", provider="tx-paid", amount=765)
    other = add_order(con, amy, "canceled", provider="tx-cancel", amount=300, method=None)
    r = site.owner.get("/admin/payments.csv?s=paid")
    assert r.status_code == 200 and r.headers["content-type"].startswith("text/csv")
    assert "attachment" in r.headers["content-disposition"] and r.headers["cache-control"] == "no-store"
    assert r.content.startswith(b"\xef\xbb\xbf")
    text = r.content.decode("utf-8-sig")
    assert text.splitlines()[0].startswith("created_at,order_id,transaction_id")
    assert paid in text and "tx-paid" in text and "СБП" in text and other not in text
    everything = site.owner.get("/admin/payments.csv").content.decode("utf-8-sig")
    assert paid in everything and other in everything and "выбор на форме кассы" in everything
    assert other not in site.owner.get("/admin/payments.csv?method=2").content.decode("utf-8-sig")
    assert paid not in site.owner.get("/admin/payments.csv?q=amy").content.decode("utf-8-sig")


def test_csv_has_no_email_or_secrets(site, con):
    bob = add_user(con, "bob", tg_id=987654321)   # длинный tg_id: случайно не совпадёт ни со временем, ни с суммой
    add_order(con, bob, "paid")
    text = site.owner.get("/admin/payments.csv").content.decode("utf-8-sig")
    assert "@" not in text and "telegram.org" not in text and "mail.ru" not in text and "secret" not in text.lower()
    assert "987654321" not in text   # tg_id в файл не идёт


def test_csv_access_and_link(site, con):
    bob = add_user(con, "bob")
    add_order(con, bob, "paid")
    anon = TestClient(site.app, base_url="http://testserver")
    assert anon.get("/admin/payments.csv", follow_redirects=False).headers["location"].startswith("/admin/login")
    assert _panel_helper(site).get("/admin/payments.csv").status_code == 200   # право как у списка: panel
    html = site.owner.get("/admin/payments?s=paid&method=2").text
    assert "Скачать CSV" in html and "/payments.csv?s=paid&amp;method=2" in html


# ---- B6: дашборд ----

def _fixture_orders(con):
    bob = add_user(con, "bob")
    now = now_ms()
    for amount, method in ((1000, 2), (600, 2), (2000, 13)):
        mark_paid(con, add_order(con, bob, "pending", amount=amount, method=method, created=now - 3600_000), now - 1800_000)
    mark_paid(con, add_order(con, bob, "pending", amount=500, method=3, created=now - 3600_000), now - 1800_000)
    add_order(con, bob, "pending", amount=999, method=2)
    add_order(con, bob, "canceled", amount=888, method=2)
    mark_paid(con, add_order(con, bob, "pending", amount=777, method=2, created=now - 3600_000), now - 1800_000, "refunded")
    old = now - 40 * DAY
    mark_paid(con, add_order(con, bob, "pending", amount=4000, method=2, created=old), old, "paid")   # вне периода в 30 дней
    return now


def test_dashboard_numbers(con):
    now = _fixture_orders(con)
    d = admin_pay.dashboard(con, 30, now)
    assert (d["revenue"], d["count"], d["avg"]) == (4100, 4, 1025)          # 1000 + 600 + 2000 + 500; возврат и старый — нет
    assert (d["created"], d["ever_paid"], d["conversion"]) == (7, 5, 71.4)   # 7 за период, из них оплаты были у 5
    rows = {r["method"]: r for r in d["methods"]}
    assert (rows[2]["revenue"], rows[2]["rate"], rows[2]["fee"], rows[2]["net"]) == (1600, 7.5, 120, 1480)
    assert (rows[13]["revenue"], rows[13]["rate"], rows[13]["fee"], rows[13]["net"]) == (2000, 4.0, 80, 1920)
    assert rows[3]["fee"] == 0 and rows[3]["unset"] and not rows[2]["unset"]
    assert (d["fee"], d["net"], d["any_unset"]) == (200, 3900, True)
    assert sum(x["revenue"] for x in d["series"]) == 4100 and len(d["series"]) == 30
    assert admin_pay.dashboard(con, 90, now)["revenue"] == 8100   # старый заказ попал в 90 дней


def test_dashboard_uses_rates_from_settings(con):
    now = _fixture_orders(con)
    prefs.save(con, {**prefs.values(con), "pay_fee_3": "10", "pay_fee_2": "5"})
    d = admin_pay.dashboard(con, 30, now)
    rows = {r["method"]: r for r in d["methods"]}
    assert rows[3]["fee"] == 50 and not rows[3]["unset"] and rows[2]["fee"] == 80
    assert (d["fee"], d["net"], d["any_unset"]) == (210, 3890, False)


def test_dashboard_empty(con):
    d = admin_pay.dashboard(con, 7, now_ms())
    assert (d["revenue"], d["count"], d["avg"], d["conversion"], d["fee"], d["net"]) == (0, 0, 0, None, 0, 0)


def test_dashboard_on_page(site, con):
    _fixture_orders(con)
    html = site.owner.get("/admin/payments").text
    assert "оценка" in html and "4\u202f100 ₽" in html and "71,4 %" in html and "3\u202f900 ₽" in html and "не задано" in html
    assert "<svg" in html and "Чистая выручка" in html
    assert "1\u202f025 ₽" in html
    assert "4\u202f100 ₽" in site.owner.get("/admin/payments?d=7").text   # 7 дней: те же свежие заказы
    assert "8\u202f100 ₽" in site.owner.get("/admin/payments?d=90").text   # 90 дней: старый заказ тоже в выручке
    assert site.owner.get("/admin/payments?d=abc").status_code == 200


def test_fee_settings_page_and_validation(site, con):
    html = site.owner.get("/admin/settings").text
    assert "Оплата: комиссия кассы" in html and 'name="pay_fee_2"' in html and 'value="7.5"' in html
    assert 'name="pay_fee_13"' in html and 'value="4"' in html
    form = {**{k: v for k, v in prefs.values(con).items() if v != "0" or not prefs.ALL[k].kind == "toggle"},
            "csrf": csrf(html)}
    r = site.owner.post("/admin/settings", data={**form, "pay_fee_2": "8,25"}, follow_redirects=False)
    assert r.headers["location"].endswith("m=saved") and prefs.get(con, "pay_fee_2") == "8.25"
    r = site.owner.post("/admin/settings", data={**form, "pay_fee_2": "много"}, follow_redirects=False)
    assert "e=bad_percent" in r.headers["location"] and prefs.get(con, "pay_fee_2") == "8.25"
    r = site.owner.post("/admin/settings", data={**form, "pay_fee_2": "101"}, follow_redirects=False)
    assert "e=bad_percent" in r.headers["location"]
    r = site.owner.post("/admin/settings", data={**form, "pay_fee_2": ""}, follow_redirects=False)
    assert prefs.get(con, "pay_fee_2") == "7.5"   # пусто — умолчание


# ---- F: возврат ----

class RefundPlatega(FakePlatega):
    def __init__(self):
        super().__init__()
        self.supported = {"supported": True, "partialSupported": False, "totalDeductUsdt": 8.5, "blockReason": None}
        self.cancel_result = {"accepted": True, "manualControlRequired": False, "message": None,
                              "refundOperationId": "r-1"}
        self.cancel_fail = False
        self.cancelled = []

    async def cancel_supported(self, tid):
        if self.fail:
            raise PlategaError("нет связи")
        return self.supported

    async def cancel(self, tid):
        self.cancelled.append(tid)
        if self.cancel_fail:
            raise PlategaError("нет связи")
        return self.cancel_result


@pytest.fixture
def refund_site(site):
    site.app.state.platega = site.platega = RefundPlatega()
    return site


def paid_order(con, uid="u_bob", provider="tx-r1"):
    """Оплаченный заказ с живой подпиской (через `payments.apply`, как настоящая оплата)."""
    oid = add_order(con, uid, "pending", provider=provider, amount=765)
    assert payments.apply(con, oid, "CONFIRMED", 765, "RUB") == "paid"
    return oid


def refund(client, oid, reason="покупатель попросил", confirm="1", token=None):
    token = token or csrf(client.get(f"/admin/payments/{oid}/refund").text)
    data = {"csrf": token, "reason": reason}
    if confirm:
        data["confirm"] = confirm
    return client.post(f"/admin/payments/{oid}/refund", data=data, follow_redirects=False)


def sub_end(con, uid):
    return con.execute("SELECT MAX(ends_at) FROM subscriptions WHERE user_id = ?", (uid,)).fetchone()[0]


def test_refund_page_shows_order_and_amount(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    card = refund_site.owner.get(f"/admin/payments/{oid}").text
    assert f"/admin/payments/{oid}/refund" in card and "Вернуть 765" in card
    page = refund_site.owner.get(f"/admin/payments/{oid}/refund").text
    assert oid in page and "765 ₽" in page and 'name="confirm"' in page and 'name="reason"' in page


def test_refund_only_for_paid_orders(refund_site, con):
    bob = add_user(con, "bob")
    oid = add_order(con, bob, "pending")
    r = refund_site.owner.get(f"/admin/payments/{oid}/refund", follow_redirects=False)
    assert r.headers["location"].endswith("e=pay_not_refundable")
    token = csrf(refund_site.owner.get(f"/admin/payments/{oid}").text)
    r = refund(refund_site.owner, oid, token=token)
    assert r.headers["location"].endswith("e=pay_not_refundable")
    assert refund_site.platega.cancelled == [] and "/refund" not in refund_site.owner.get(f"/admin/payments/{oid}").text


def test_refund_owner_only(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    helper = _panel_helper(refund_site)
    assert "/refund" not in helper.get(f"/admin/payments/{oid}").text
    assert helper.get(f"/admin/payments/{oid}/refund").status_code == 403
    token = csrf(helper.get("/admin/").text)
    assert helper.post(f"/admin/payments/{oid}/refund", data={"csrf": token, "reason": "x", "confirm": "1"},
                       follow_redirects=False).status_code == 403
    assert refund_site.platega.cancelled == [] and payments.get(con, oid).status == "paid"


def test_refund_needs_reason_confirm_and_csrf(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    assert refund(refund_site.owner, oid, reason=" ").headers["location"].endswith("e=pay_need_reason")
    assert refund(refund_site.owner, oid, confirm="").headers["location"].endswith("e=pay_no_confirm")
    assert refund(refund_site.owner, oid, token="bad").headers["location"].endswith("e=csrf")
    assert refund_site.platega.cancelled == [] and not audit_rows(con, "pay_refund")


def test_refund_not_supported_is_refused(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    end = sub_end(con, bob)
    refund_site.platega.supported = {"supported": False, "totalDeductUsdt": 0, "blockReason": "INSUFFICIENT_FUNDS"}
    r = refund(refund_site.owner, oid)
    assert r.headers["location"].endswith("e=pay_refund_blocked")
    assert refund_site.platega.cancelled == []   # /cancel не вызывали
    assert payments.get(con, oid).status == "paid" and sub_end(con, bob) == end
    a = audit_rows(con, "pay_refund_refused")
    assert len(a) == 1 and "INSUFFICIENT_FUNDS" in a[0]["detail"] and not audit_rows(con, "pay_refund")


def test_refund_unknown_payment_and_no_keys(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    refund_site.platega.supported = None   # касса такого платежа не знает
    assert refund(refund_site.owner, oid).headers["location"].endswith("e=pay_refund_blocked")
    refund_site.platega.fail = True
    assert refund(refund_site.owner, oid).headers["location"].endswith("e=pay_no_answer")
    refund_site.app.state.platega = None
    assert refund(refund_site.owner, oid).headers["location"].endswith("e=pay_off")
    assert payments.get(con, oid).status == "paid"


def test_refund_success_then_callback_revokes_once(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    end = sub_end(con, bob)
    r = refund(refund_site.owner, oid)
    assert r.headers["location"].endswith("m=pay_refund_sent")
    assert refund_site.platega.cancelled == ["tx-r1"]
    # до подтверждения кассы заказ и подписка не тронуты
    assert payments.get(con, oid).status == "paid" and sub_end(con, bob) == end
    a = audit_rows(con, "pay_refund")
    assert len(a) == 1 and "покупатель попросил" in a[0]["detail"] and "r-1" in a[0]["detail"] and '"amount": 765' in a[0]["detail"]
    # касса подтвердила возврат колбэком CHARGEBACKED
    refund_site.platega.states["tx-r1"] = {"id": "tx-r1", "status": "CHARGEBACKED", "payload": oid,
                                           "paymentDetails": {"amount": 765, "currency": "RUB"}}
    client = TestClient(refund_site.app, base_url="http://testserver")
    hook = {"id": "tx-r1", "status": "CHARGEBACKED", "payload": oid, "refundId": "r-1", "refundStatus": "Succeeded"}
    assert client.post("/api/pay/platega/callback", json=hook).status_code == 200
    assert payments.get(con, oid).status == "refunded"   # возврат запустил владелец — это не чарджбек
    cut = sub_end(con, bob)
    assert cut < end and cut <= now_ms()
    # повтор колбэка и «Сверить сейчас» второй раз ничего не откатывают
    assert client.post("/api/pay/platega/callback", json=hook).status_code == 200
    assert act(refund_site.owner, oid, "check").headers["location"].endswith("m=pay_out_noop")
    assert sub_end(con, bob) == cut and payments.get(con, oid).status == "refunded"
    assert sub_count(con, bob) == 1
    assert payments.get(con, oid).id not in [r["id"] for r in admin_pay.attention(con)["rows"]]   # «Требует внимания» молчит
    # а на обратную ссылку возврата заказ уже не пустит
    assert refund(refund_site.owner, oid, token=csrf(refund_site.owner.get(f"/admin/payments/{oid}").text)
                  ).headers["location"].endswith("e=pay_not_refundable")
    assert refund_site.platega.cancelled == ["tx-r1"]


def test_refund_reconcile_path_revokes_once(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    end = sub_end(con, bob)
    refund(refund_site.owner, oid)
    refund_site.platega.states["tx-r1"] = {"id": "tx-r1", "status": "CHARGEBACKED", "payload": oid,
                                           "paymentDetails": {"amount": 765, "currency": "RUB"}}
    assert act(refund_site.owner, oid, "check").headers["location"].endswith("m=pay_out_refunded")
    cut = sub_end(con, bob)
    assert cut < end
    assert act(refund_site.owner, oid, "check").headers["location"].endswith("m=pay_out_noop")
    assert sub_end(con, bob) == cut


def test_refund_repeat_click_while_running_does_not_start_second(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    refund_site.platega.cancel_result = {"accepted": False, "manualControlRequired": False,
                                         "message": "Возврат по этому платежу уже выполняется.", "refundOperationId": "r-1"}
    assert refund(refund_site.owner, oid).headers["location"].endswith("m=pay_refund_running")
    assert payments.get(con, oid).status == "paid"
    a = audit_rows(con, "pay_refund")
    assert len(a) == 1 and "running" in a[0]["detail"]


def test_refund_no_answer_to_cancel_keeps_order_and_warns(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    end = sub_end(con, bob)
    refund_site.platega.cancel_fail = True
    assert refund(refund_site.owner, oid).headers["location"].endswith("e=pay_refund_unknown")
    assert payments.get(con, oid).status == "paid" and sub_end(con, bob) == end
    a = audit_rows(con, "pay_refund")
    assert len(a) == 1 and "no_answer" in a[0]["detail"]


def test_refund_actions_known_to_audit_page(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    refund(refund_site.owner, oid)
    page = refund_site.owner.get("/admin/audit").text
    assert "Оплата: возврат отправлен в кассу" in page


def test_chargeback_without_own_refund_stays_chargeback(refund_site, con):
    """Не наш возврат (банк сам вернул деньги): чарджбек, заказ в «Требует внимания»."""
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    refund_site.platega.states["tx-r1"] = {"id": "tx-r1", "status": "CHARGEBACKED", "payload": oid,
                                           "paymentDetails": {"amount": 765, "currency": "RUB"}}
    assert act(refund_site.owner, oid, "check").headers["location"].endswith("m=pay_out_chargeback")
    assert payments.get(con, oid).status == "chargeback"
    assert oid in [r["id"] for r in admin_pay.attention(con)["rows"]]


def test_refund_still_running_then_chargeback_is_own_refund(refund_site, con):
    bob = add_user(con, "bob")
    oid = paid_order(con, bob)
    refund_site.platega.cancel_result = {"accepted": False, "manualControlRequired": False,
                                         "message": "уже выполняется", "refundOperationId": "r-1"}
    refund(refund_site.owner, oid)
    assert payments.apply(con, oid, "CHARGEBACKED", 765, "RUB") == "refunded"


def test_refund_blocked_logging_has_no_raw_provider_reason(refund_site, con, caplog):
    import logging

    from sonar.pay_notify import PayLog
    from test_pay_notify import FakeBot

    st = refund_site.app.state
    bot = FakeBot()
    st.pay_log = PayLog(bot, -1234)
    caplog.set_level(logging.INFO, logger="sonar.pay_notify")
    user = add_user(con, "owner_refund_privacy")
    oid = add_order(con, user, "paid")
    order = payments.get(con, oid)
    assert order is not None
    private = "private@example.test https://private.test/?token=PRIVATE"

    async def blocked(_):
        return {"supported": False, "blockReason": private}

    st.platega.cancel_supported = blocked
    r = refund(refund_site.owner, oid)
    assert "pay_refund_blocked" in r.headers["location"]
    assert payments.get(con, oid).status == "paid"
    assert "stage=admin_refund outcome=requested" in caplog.text
    assert "stage=admin_refund outcome=refund_blocked" in caplog.text
    assert len(bot.sent) == 1 and "не подтвердила возможность возврата" in bot.sent[0]["text"]
    assert private not in caplog.text and private not in bot.sent[0]["text"]
    assert "owner_refund_privacy" not in bot.sent[0]["text"] and order.provider_id not in bot.sent[0]["text"]
