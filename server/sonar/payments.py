"""Оплата Sonar Deep через Platega (API.md «Оплата»): заказ, статус из вебхука, подписка на срок, рефералка.

Сумму считает сервер — зеркало `windows/src/lib/subscription.ts` / `site/data/plans.json` (тест сверяет). Platega знает
наш номер заказа (`payload`) и сумму; что именно оплачено (тариф, срок, кому), лежит только у нас. Повторный вебхук
и проверка статуса с сайта сходятся в одном `apply` — он идемпотентен по заказу.

Рефералка (юр-текст «Пригласительная ссылка»): 20 % от оплаты приглашённого — на внутренний баланс пригласившего,
вывести нельзя, тратится только на Sonar Deep. Возврат или чарджбек — подписка обрывается, начисление списывается.
"""
from __future__ import annotations

import json
import logging
import math
import re
import secrets
import sqlite3
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation

from . import subs
from .db import now_ms, tx

log = logging.getLogger(__name__)

# id срока → (месяцев, скидка); цены — subs.PLANS
PERIODS = {"1m": (1, 0.0), "3m": (3, 0.1), "6m": (6, 0.15), "12m": (12, 0.25)}
TEST_TOPUP_PLAN = "test_topup"
TEST_TOPUP_RUB = 10  # legacy client default, not the credit amount
TEST_TOPUP_MAX_RUB = 1000
TEST_TOPUP_METHOD = 2  # СБП
ROUND_TO = 5
REFERRAL_PERCENT = 20
OPEN_ORDERS_PER_HOUR = 5
HOUR_MS = 3600_000
# коды способов Platega → ключ для сайта (подписи — на сайте, на всех языках)
METHODS = {2: "sbp", 3: "erip", 11: "card", 12: "intl_card", 13: "crypto", 14: "sberpay"}
OPEN = ("created", "pending")
# включена ли оплата — для `GET /me` (`subscription.limits`): пишет create_app при каждом запуске
ENABLED_KEY = "payments_enabled"
PAID = ("paid", "disputed")


class PayError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(code)
        self.status, self.code, self.message = status, code, message


@dataclass(frozen=True)
class Order:
    id: str
    user_id: str | None  # аккаунт удалён — None, заказ остаётся для учёта
    plan: str
    months: int
    amount: int
    method: int | None
    provider_id: str | None
    status: str
    sub_id: int | None
    created_at: int
    checked_at: int | None
    currency: str

    @classmethod
    def of(cls, r: sqlite3.Row | None) -> Order | None:
        if r is None:
            return None
        return cls(r["id"], r["user_id"], r["plan"], r["months"], r["amount"], r["method"], r["provider_id"],
                   r["status"], r["sub_id"], r["created_at"], r["checked_at"], r["currency"])


def price(plan: str, period: str) -> int:
    """Цена за весь срок, ₽: месяц — как есть, дольше — со скидкой, вниз до 5 ₽ (как `subscription.ts` `price`)."""
    if plan not in subs.PLANS or period not in PERIODS:
        raise PayError(400, "bad_plan", "Нет такого тарифа или срока")
    monthly = subs.PLANS[plan][2]
    months, discount = PERIODS[period]
    if months == 1:
        return monthly
    return max(ROUND_TO, math.floor(monthly * months * (1 - discount) / ROUND_TO) * ROUND_TO)


def period_of(months: int) -> str:
    return next(k for k, (m, _) in PERIODS.items() if m == months)


# ---- заказы ----

def get(con: sqlite3.Connection, order_id: str) -> Order | None:
    return Order.of(con.execute("SELECT * FROM payments WHERE id = ?", (order_id,)).fetchone())


# Предел одной транзакции у провайдера Platega (2026-12-06): самый дорогой заказ сейчас 5130 ₽ (Fleet на 12 месяцев).
MAX_ORDER_RUB = 10_000


def by_provider(con: sqlite3.Connection, provider_id: str) -> Order | None:
    return Order.of(con.execute("SELECT * FROM payments WHERE provider_id = ?", (provider_id,)).fetchone())


SHORT_ID = 8   # сколько последних знаков номера заказа в чеке и уведомлениях (`pay_notify`)


def find(con: sqlite3.Connection, query: str) -> Order | None:
    """Заказ по полному номеру, `transactionId` кассы или последним 8 знакам номера (как в чеке). Не нашли — None.
    Короче 8 знаков по хвосту не ищем: слишком много совпадений. Если хвост совпал у нескольких, берём свежий."""
    q = (query or "").strip()[:64]
    if not q:
        return None
    row = con.execute("SELECT * FROM payments WHERE id = ? OR provider_id = ? LIMIT 1", (q, q)).fetchone()
    if row is None and len(q) >= SHORT_ID:
        row = con.execute("SELECT * FROM payments WHERE substr(id, -?) = ? ORDER BY created_at DESC LIMIT 1",
                          (len(q), q)).fetchone()
    return Order.of(row)


def _check_not_lower(con: sqlite3.Connection, user_id: str, plan: str, now: int) -> None:
    """Живая своя подписка с большим тарифом → 409 plan_lower: меньший откроется, когда она кончится."""
    own = subs.active(con, user_id, now)
    if own is not None and subs.PLANS[plan][1] < subs.PLANS[own.plan][1]:
        raise PayError(409, "plan_lower", "Тариф меньше текущего откроется, когда кончится подписка")


def create(con: sqlite3.Connection, user_id: str, plan: str, period: str, method: int,
           allowed_methods: tuple[int, ...], now: int | None = None, *, sbp_fee: str = '0',
           checkout_id: str | None = None) -> Order:
    now = now or now_ms()
    if checkout_id is not None and (not isinstance(checkout_id, str) or not re.fullmatch(
            r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}", checkout_id)):
        raise PayError(400, "bad_checkout", "Обнови страницу оплаты")
    amount = price(plan, period)
    if amount > MAX_ORDER_RUB:
        raise PayError(400, "too_expensive", "Сумма больше предела одной оплаты")
    if method not in allowed_methods:
        raise PayError(400, "bad_method", "Этот способ оплаты сейчас недоступен")
    _check_not_lower(con, user_id, plan, now)
    open_n = con.execute("SELECT COUNT(*) FROM payments WHERE user_id = ? AND status IN ('created','pending')"
                         " AND created_at > ?", (user_id, now - HOUR_MS)).fetchone()[0]
    if open_n >= OPEN_ORDERS_PER_HOUR:
        raise PayError(429, "too_many_orders", "Слишком много неоплаченных заказов — попробуй через час")
    oid = "p_" + secrets.token_urlsafe(16)
    with tx(con):
        con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, status, created_at, updated_at)"
                    " VALUES (?,?,?,?,?,?,'created',?,?)", (oid, user_id, plan, PERIODS[period][0], amount, method, now, now))
        # Номер попытки фиксируется до первого обращения к кассе. При повторе
        # транзакция откатит и только что созданную строку payments.
        if checkout_id is not None:
            inserted = con.execute("INSERT INTO payment_checkout_attempts(checkout_id,order_id) VALUES(?,?)"
                                   " ON CONFLICT(checkout_id) DO NOTHING", (checkout_id, oid))
            if not inserted.rowcount:
                raise PayError(409, "checkout_exists", "Заказ уже отправлен. Проверь его статус перед повторной оплатой")
        _save_quote(con, oid, amount, method, sbp_fee)
    return get(con, oid)


TEST_TOPUP_REVIEWED = "test_reviewed"   # представление для профиля, не финансовый статус
TEST_TOPUP_REVIEW_ACTION = "pay_test_review"
# Знак сверки и журнал — одна неизменяемая запись. Индекс admin_audit_target ищет ее по заказу.
TEST_TOPUP_REVIEWED_SQL = (
    "EXISTS (SELECT 1 FROM admin_audit WHERE target = payments.id AND action = 'pay_test_review')"
)


def test_topup_reviewed(con: sqlite3.Connection, order_id: str) -> bool:
    return con.execute("SELECT 1 FROM admin_audit WHERE target = ? AND action = ?",
                       (order_id, TEST_TOPUP_REVIEW_ACTION)).fetchone() is not None


def can_start_test_topup(con: sqlite3.Connection, user_id: str) -> bool:
    return con.execute(
        f"SELECT 1 FROM payments WHERE user_id = ? AND plan = ? AND NOT {TEST_TOPUP_REVIEWED_SQL}",
        (user_id, TEST_TOPUP_PLAN),
    ).fetchone() is None


def current_test_topup(con: sqlite3.Connection, user_id: str) -> tuple[Order | None, bool]:
    row = con.execute(
        f"SELECT *, {TEST_TOPUP_REVIEWED_SQL} AS reviewed FROM payments WHERE user_id = ? AND plan = ?"
        " ORDER BY reviewed, created_at DESC, rowid DESC LIMIT 1",
        (user_id, TEST_TOPUP_PLAN),
    ).fetchone()
    return Order.of(row), row is None or bool(row["reviewed"])


def can_close_test_topup(con: sqlite3.Connection, order) -> bool:
    if order.plan != TEST_TOPUP_PLAN or not order.user_id or order.sub_id is not None:
        return False
    quote = quote_for(con, order.id)
    split = quote is not None and quote["buyer_percent"] == 1
    # Covers a stopped checkout both before URL issuance and after a never-used link expires.
    # No automatic retry: as with mismatch, the owner must verify the merchant ledger and supply a reason.
    if order.status != "mismatch" and not (split and order.status in ("failed", "canceled")):
        return False
    return (bool(order.provider_id or (split and quote["quoted_provider_id"] is None))
            and not test_topup_reviewed(con, order.id)
            and con.execute(
                "SELECT 1 FROM payments WHERE id = ? AND paid_at IS NULL"
                " AND NOT EXISTS (SELECT 1 FROM balance_ledger WHERE payment_id = payments.id)",
                (order.id,),
            ).fetchone() is not None)


def _save_quote(con, oid, amount, method, sbp_fee, *, variable=False):
    if method != TEST_TOPUP_METHOD:
        return
    if sbp_fee not in ("0", "1"):
        raise PayError(503, "pay_quote_config", "Проверь настройку комиссии СБП")
    if sbp_fee == "1" or variable:
        percent = int(sbp_fee)
        con.execute("INSERT INTO payment_sbp_quotes(order_id,principal_rub,charge_minor,buyer_percent) VALUES(?,?,?,?)",
                    (oid, amount, amount * (100 + percent), percent))


def quote_for(con, oid):
    return con.execute("SELECT * FROM payment_sbp_quotes WHERE order_id=?", (oid,)).fetchone()


def expire_unissued_quotes(con, now):
    # No checkout URL was issued unless quoted_provider_id was committed first. A crash
    # either side of the provider POST must not leave the owner permanently unable to review.
    cur = con.execute("UPDATE payments SET status='mismatch',updated_at=? WHERE status IN ('created','pending')"
                      " AND created_at<? AND paid_at IS NULL AND id IN (SELECT order_id FROM payment_sbp_quotes"
                      " WHERE buyer_percent=1 AND quoted_provider_id IS NULL)", (now, now - 5 * 60_000))
    if cur.rowcount:
        log.warning("СБП: %s невыданных ссылок переданы на ручную сверку; деньги не зачислены",cur.rowcount)


def create_test_topup(con: sqlite3.Connection, user_id: str, amount: int = TEST_TOPUP_RUB, *, sbp_fee: str = '0') -> Order:
    if type(amount) is not int or not TEST_TOPUP_RUB <= amount <= TEST_TOPUP_MAX_RUB:
        raise PayError(400, "bad_test_amount", "Выбери целую сумму от 10 до 1000 ₽")
    now = now_ms()
    with tx(con):
        if not can_start_test_topup(con, user_id):
            raise PayError(409, "pay_test_exists", "Проверочный заказ уже создан")
        oid = "p_" + secrets.token_urlsafe(16)
        con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, status, created_at, updated_at)"
                    " VALUES (?,?,?,1,?,?,'created',?,?)",
                    (oid, user_id, TEST_TOPUP_PLAN, amount, TEST_TOPUP_METHOD, now, now))
        _save_quote(con, oid, amount, TEST_TOPUP_METHOD, sbp_fee, variable=amount != TEST_TOPUP_RUB)
    return get(con, oid)


def exact_amount(amount, currency, expected_minor: int) -> bool:
    # Never round input from the bank. Scaling the bounded integer expectation is exact even
    # if the incoming Decimal has more significant digits than the active decimal context.
    if currency != "RUB" or type(amount) not in (str, Decimal, int):
        return False
    if isinstance(amount, str) and not re.fullmatch(r"[0-9]{1,12}(?:[.][0-9]{1,64})?", amount):
        return False
    try:
        actual = Decimal(str(amount))
        return actual.is_finite() and actual == Decimal(expected_minor).scaleb(-2)
    except (InvalidOperation, ValueError):
        return False


def sbp_receipt(order, receipt, provider_id):
    return (isinstance(receipt, dict) and bool(provider_id) and receipt.get("id") == provider_id
            and receipt.get("payload") == order.id and receipt.get("paymentMethod") in ("SBPQR", 2)
            and order.currency == "RUB" and order.method == TEST_TOPUP_METHOD)


def _apply_topup(con, order, status, amount, currency, now):
    """Только после сверки привязанной транзакции. Денежная проводка и состояние — одна транзакция."""
    if order.status in ("refunded", "chargeback") or test_topup_reviewed(con, order.id):
        return "noop"
    if status in ("REFUNDED", "CHARGEBACKED"):
        outcome = "chargeback" if status == "CHARGEBACKED" and not _own_refund(con, order.id) else "refunded"
        con.execute("INSERT OR IGNORE INTO balance_ledger (user_id, delta, reason, payment_id, created_at)"
                    " SELECT user_id, -delta, 'topup_test_back', payment_id, ? FROM balance_ledger"
                    " WHERE payment_id = ? AND reason = 'topup_test'", (now, order.id))
        _set(con, order.id, outcome, now)
        return outcome
    if order.status in ("partial_review", "mismatch"):
        return "noop"
    if status == "PARTIALLY_REFUNDED":
        # GET не даёт проверенной накопленной суммы возврата. Не выдаём остаток и не списываем все 10.
        _set(con, order.id, "partial_review", now)
        return "partial_review"
    if status == "DISPUTED" and order.status != "disputed":
        _set(con, order.id, "disputed", now)
        return "disputed"
    if status == "CANCELED" and order.status in OPEN:
        _set(con, order.id, "canceled", now)
        return "canceled"
    # По документации первоначальный CONFIRMED и снятие спора неразличимы, даже с верными заголовками.
    # Запоздавший повтор исходного callback не может раскрыть замороженный остаток.
    if status != "CONFIRMED" or order.status != "pending":
        return "noop"
    quote = quote_for(con, order.id)
    principal = quote["principal_rub"] if quote else TEST_TOPUP_RUB
    if (not order.user_id or order.amount != principal or order.currency != "RUB"
            or order.method != TEST_TOPUP_METHOD or not exact_amount(amount, currency, principal * 100)):
        _set(con, order.id, "mismatch", now)
        return "mismatch"
    con.execute("INSERT OR IGNORE INTO balance_ledger (user_id, delta, reason, payment_id, created_at)"
                " VALUES (?,?,'topup_test',?,?)", (order.user_id, principal, order.id, now))
    con.execute("UPDATE payments SET status = 'paid', paid_at = COALESCE(paid_at, ?), updated_at = ? WHERE id = ?",
                (now, now, order.id))
    return "paid"


def attach(con: sqlite3.Connection, order_id: str, provider_id: str, now: int | None = None) -> bool:
    """Platega приняла заказ: запомнить её номер, ждём оплату."""
    now = now or now_ms()
    return con.execute("UPDATE payments SET provider_id = ?, status = 'pending', updated_at = ?, checked_at = ?"
                       " WHERE id = ? AND provider_id IS NULL AND status = 'created' AND trim(?) != ''",
                       (provider_id, now, now, order_id, provider_id)).rowcount == 1


def fail(con: sqlite3.Connection, order_id: str, now: int | None = None) -> None:
    con.execute("UPDATE payments SET status = 'failed', updated_at = ? WHERE id = ? AND status = 'created'",
                (now or now_ms(), order_id))


def touch(con: sqlite3.Connection, order_id: str, now: int | None = None) -> None:
    con.execute("UPDATE payments SET checked_at = ? WHERE id = ?", (now or now_ms(), order_id))


STALE_MS = 5 * 60_000
STALE_HORIZON_MS = 2 * 24 * HOUR_MS


def stale_pending(con: sqlite3.Connection, now: int | None = None) -> list[Order]:
    """Заказы, ждущие оплату дольше 5 минут без сверки (но не старше двух суток — дальше Platega их сама отменяет)."""
    now = now or now_ms()
    rows = con.execute("SELECT * FROM payments WHERE status = 'pending' AND provider_id IS NOT NULL"
                       " AND COALESCE(checked_at, 0) < ? AND created_at > ? ORDER BY created_at LIMIT 50",
                       (now - STALE_MS, now - STALE_HORIZON_MS)).fetchall()
    return [Order.of(r) for r in rows]


def apply(con: sqlite3.Connection, order_id: str, status: str, amount, currency, now: int | None = None,
          from_callback: bool = False, *, verified_provider: bool = False, promo_receipt: dict | None = None,
          promo_authenticated_event: bool = False) -> str:
    from . import promotions, promo_settlement
    with tx(con):
        r = promotions.reservation(con, order_id)
        if r is not None:
            o = get(con, order_id)
            if o is None or not verified_provider:
                return 'noop'
            return promo_settlement.apply(con, o, r, status, promo_receipt, now or now_ms(),
                                         promo_authenticated_event, _apply_regular)
        quote = quote_for(con, order_id)
        split = quote is not None and quote["buyer_percent"] == 1
        has_receipt = verified_provider and isinstance(promo_receipt, dict)
        if split and not has_receipt:
            return "noop"
        if has_receipt:
            o = get(con, order_id)
            if (not o or not o.provider_id or promo_receipt.get("id") != o.provider_id
                    or promo_receipt.get("payload") != o.id):
                return "noop"
        if split:
            if quote["quoted_provider_id"] is None:
                # A concurrent GET saw the transaction leave PENDING before the preflight could
                # seal its older PENDING snapshot. Invalidate the link, never grant without a quote.
                if (o.status == "pending" and str(promo_receipt.get("status", "")).upper() != "PENDING"
                        and status.upper() in ("CANCELED", "EXPIRED", "FAILED", "CONFIRMED", "PARTIALLY_REFUNDED",
                                                "REFUNDED", "DISPUTED", "CHARGEBACKED")):
                    _set(con, o.id, "mismatch", now or now_ms())
                    return "quote_unverified"
                return "noop"
            if quote["quoted_provider_id"] != o.provider_id:
                return "noop"
            if status.upper() == "CONFIRMED":
                if not sbp_receipt(o, promo_receipt, o.provider_id) or promo_receipt.get("status") != "CONFIRMED":
                    return "method_unverified"
                if str(promo_receipt.get("refundStatus", "")).lower() == "succeeded":
                    status = "PARTIALLY_REFUNDED"
                else:
                    if o.status == "disputed":
                        return "dispute_needs_review"  # initial replay and dispute release look identical
                    allowed = ("pending", "paid") if o.plan == TEST_TOPUP_PLAN else ("pending", "paid", "canceled")
                    if o.amount != quote["principal_rub"] or o.status not in allowed:
                        return "noop"
                    details = promo_receipt.get("paymentDetails")
                    good = isinstance(details, dict) and exact_amount(details.get("amount"), details.get("currency"),
                                                                      quote["charge_minor"])
                    # Verified gross is the evidence; only the agreed principal is grantable.
                    amount, currency = (o.amount, "RUB") if good else (None, None)
        # У старых заказов нет снимка комиссии. Отказ и возврат всё равно
        # учитываем по ответу кассы, даже если подтверждение придёт позже.
        if has_receipt:
            status = (status or "").upper()
            actual = str(promo_receipt.get("status", "")).upper()
            if o.status in ("pending", "canceled") and status in ("FAILED", "EXPIRED") and actual == status:
                _set(con, o.id, "mismatch", now or now_ms())
                return "mismatch"
            if status == actual == "CONFIRMED" and str(promo_receipt.get("refundStatus", "")).lower() == "succeeded":
                status = "PARTIALLY_REFUNDED"
            # A reversal can arrive before the first confirmation. Do not grant on a delayed CONFIRMED.
            if (o.plan != TEST_TOPUP_PLAN and o.status in ("pending", "canceled") and
                    status in ("PARTIALLY_REFUNDED", "REFUNDED", "CHARGEBACKED", "DISPUTED")):
                _set(con, o.id, "mismatch", now or now_ms())
                return "mismatch"
        return _apply_regular(con, order_id, status, amount, currency, now, from_callback,
                              verified_provider=verified_provider)


def _apply_regular(con: sqlite3.Connection, order_id: str, status: str, amount: float | None, currency: str | None,
          now: int | None = None, from_callback: bool = False, *, verified_provider: bool = False) -> str:
    """Статус Platega → наш заказ. Вернёт, что случилось: paid · canceled · refunded · chargeback · disputed ·
    mismatch (сумма не та или аккаунт удалён — ничего не выдаём, заказ так и помечается: разбирает владелец) ·
    released (спор снят, заказ снова paid) · noop (уже учтено или неизвестный статус).

    `from_callback` — статус пришёл колбэком кассы. Спор снимает только колбэк `CONFIRMED`: ответ `GET` у спорного
    платежа тоже `CONFIRMED`, и сверка (кнопка в админке, фоновая, сайт) заказ из спора не выводит.
    `CHARGEBACKED` по заказу, который владелец сам вернул из админки, — это `refunded`, а не `chargeback`."""
    now = now or now_ms()
    status = (status or "").upper()
    with tx(con):
        order = get(con, order_id)
        if order is None:
            return "noop"
        if order.plan == TEST_TOPUP_PLAN:
            if not verified_provider or not order.provider_id:
                return "noop"
            return _apply_topup(con, order, status, amount, currency, now)
        if status == "CONFIRMED":
            return _on_confirmed(con, order, amount, currency, now, from_callback)
        if status == "CANCELED":
            if order.status not in OPEN:
                return "noop"
            _set(con, order.id, "canceled", now)
            return "canceled"
        if status in ("CHARGEBACKED", "PARTIALLY_REFUNDED", "REFUNDED"):
            if order.status not in PAID:
                return "noop"
            own = status == "CHARGEBACKED" and _own_refund(con, order.id)
            outcome = "chargeback" if status == "CHARGEBACKED" and not own else "refunded"
            _revoke(con, order, outcome, now)
            return outcome
        if status == "DISPUTED" and order.status == "paid":
            _set(con, order.id, "disputed", now)
            return "disputed"
    return "noop"


def _own_refund(con: sqlite3.Connection, order_id: str) -> bool:
    """Был ли по заказу возврат, который владелец запустил из админки (запись `pay_refund` в журнале, касса его приняла
    или он уже выполняется). Тогда `CHARGEBACKED` — итог этого возврата, а не чарджбек."""
    for (detail,) in con.execute("SELECT detail FROM admin_audit WHERE target = ? AND action = 'pay_refund'", (order_id,)):
        try:
            if json.loads(detail or "{}").get("outcome") in ("accepted", "running"):
                return True
        except (ValueError, AttributeError):
            continue
    return False


def _on_confirmed(con: sqlite3.Connection, order: Order, amount, currency, now: int, from_callback: bool = False) -> str:
    if order.status == "disputed":
        if not from_callback:
            return "noop"
        # проверка снята (DISPUTED → CONFIRMED): деньги остаются у нас, заказ снова «оплачен», второй раз ничего не выдаём
        _set(con, order.id, "paid", now)
        return "released"
    # отменённый, а потом подтверждённый заказ — деньги пришли, выдаём (порядок вебхуков не гарантирован)
    if order.status in PAID or order.status in ("refunded", "chargeback", "mismatch"):
        return "noop"
    if order.currency != "RUB" or not exact_amount(amount, currency, order.amount * 100):
        log.warning("оплата %s: расхождение суммы или валюты, ждали %s RUB — подписку не выдаю",
                    order.id[-8:], order.amount)
        _set(con, order.id, "mismatch", now)
        return "mismatch"
    if order.user_id is None:
        log.warning("оплата %s: аккаунт удалён — подписку выдать некому", order.id[-8:])
        _set(con, order.id, "mismatch", now)
        return "mismatch"
    sub_id = subs.grant(con, order.user_id, order.plan, order.months * subs.MONTH_DAYS, amount=order.amount,
                        source="platega", note=order.id, now=now)
    con.execute("UPDATE payments SET status = 'paid', sub_id = ?, paid_at = ?, updated_at = ? WHERE id = ?",
                (sub_id, now, now, order.id))
    _referral(con, order, now)
    return "paid"


def _set(con: sqlite3.Connection, order_id: str, status: str, now: int) -> None:
    con.execute("UPDATE payments SET status = ?, updated_at = ? WHERE id = ?", (status, now, order_id))


def _referral(con: sqlite3.Connection, order: Order, now: int) -> None:
    r = con.execute("SELECT u.referred_by AS ref FROM users u JOIN users p ON p.id = u.referred_by"
                    " WHERE u.id = ? AND p.banned = 0", (order.user_id,)).fetchone()
    if r is None or not r["ref"] or r["ref"] == order.user_id:
        return
    delta = order.amount * REFERRAL_PERCENT // 100
    if delta > 0:
        con.execute("INSERT OR IGNORE INTO balance_ledger (user_id, delta, reason, payment_id, from_user, created_at)"
                    " VALUES (?,?,'referral',?,?,?)", (r["ref"], delta, order.id, order.user_id, now))


def _revoke(con: sqlite3.Connection, order: Order, outcome: str, now: int) -> None:
    """Деньги вернулись: оплаченный срок обрывается сейчас, начисление пригласившему списывается."""
    if order.sub_id is not None:
        _cut(con, order.sub_id, now)
    credit = con.execute("SELECT user_id, delta FROM balance_ledger WHERE payment_id = ? AND reason = 'referral'",
                         (order.id,)).fetchone()
    if credit is not None:
        con.execute("INSERT OR IGNORE INTO balance_ledger (user_id, delta, reason, payment_id, from_user, created_at)"
                    " VALUES (?,?,'referral_back',?,?,?)", (credit["user_id"], -credit["delta"], order.id, order.user_id, now))
    _set(con, order.id, outcome, now)


def _cut(con: sqlite3.Connection, sub_id: int, now: int) -> None:
    """Оборвать оплаченный период сейчас (ещё не начался — в ноль), а то, что стояло за ним в очереди, подтянуть
    на освободившееся место: без дыры, в которую у человека пропал бы Deep."""
    r = con.execute("SELECT user_id, started_at, ends_at FROM subscriptions WHERE id = ?", (sub_id,)).fetchone()
    if r is None:
        return
    new_end = max(r["started_at"], min(r["ends_at"], now))
    gap = r["ends_at"] - new_end
    con.execute("UPDATE subscriptions SET ends_at = ?, amount = 0 WHERE id = ?", (new_end, sub_id))
    if gap > 0:
        con.execute("UPDATE subscriptions SET started_at = started_at - ?, ends_at = ends_at - ?"
                    " WHERE user_id = ? AND id != ? AND started_at >= ?", (gap, gap, r["user_id"], sub_id, r["ends_at"]))
    if new_end < r["ends_at"]:
        subs.silence_ended(con, r["user_id"], now)   # возврат — не «подписка закончилась», бот об этом молчит


# ---- внутренний баланс ----

def wallet_parts(con: sqlite3.Connection, user_id: str) -> tuple[int, int]:
    """Доступные бонусы и внесённые рубли (со знаком). Источник денег нужен для возврата и модерации.
    В споре / частичном возврате исходные 10 недоступны; уже сделанная трата не исчезает."""
    row = con.execute(
        "SELECT COALESCE(SUM(CASE WHEN l.reason NOT IN ('topup_test','topup_test_back','spend_topup')"
        " THEN l.delta ELSE 0 END), 0),"
        " COALESCE(SUM(CASE WHEN l.reason = 'topup_test' AND p.status IN ('disputed','partial_review') THEN 0"
        " WHEN l.reason IN ('topup_test','topup_test_back','spend_topup') THEN l.delta ELSE 0 END), 0)"
        " FROM balance_ledger l LEFT JOIN payments p ON p.id = l.payment_id WHERE l.user_id = ?",
        (user_id,)).fetchone()
    return row[0], row[1]


def balance(con: sqlite3.Connection, user_id: str) -> int:
    return sum(wallet_parts(con, user_id))


def pay_from_balance(con: sqlite3.Connection, user_id: str, plan: str, period: str, now: int | None = None) -> int:
    """Оплатить Deep с баланса целиком. Вернёт id строки подписки. Деньгами это не считается (amount = 0)."""
    now = now or now_ms()
    cost = price(plan, period)
    with tx(con):
        _check_not_lower(con, user_id, plan, now)
        bonus, paid = wallet_parts(con, user_id)
        if bonus + paid < cost:
            raise PayError(402, "low_balance", "На балансе не хватает")
        sub_id = subs.grant(con, user_id, plan, PERIODS[period][0] * subs.MONTH_DAYS, source="balance",
                            note=f"с баланса {cost} ₽", now=now)
        from_bonus = min(cost, max(0, bonus))
        for used, reason in ((from_bonus, "spend"), (cost - from_bonus, "spend_topup")):
            if used:
                con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?,?,?,?)",
                            (user_id, -used, reason, now))
    return sub_id


def reset_balance(con: sqlite3.Connection, user_id: str, now: int | None = None) -> int:
    """Накрутка: списать только доступную бонусную часть, не затрагивая внесённые деньги или долг."""
    with tx(con):
        bonus, paid = wallet_parts(con, user_id)
        left = min(bonus, bonus + paid)
        if left > 0:
            con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?,?,'reset',?)",
                        (user_id, -left, now or now_ms()))
    return max(left, 0)
