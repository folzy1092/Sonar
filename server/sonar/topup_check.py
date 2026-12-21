"""Проверка СБП для подписок и тестового пополнения. Сумма счёта берётся из GET, не из уведомления или комиссии."""
from __future__ import annotations

import re
from decimal import Decimal
from typing import TYPE_CHECKING

from .db import kv_get, kv_set

if TYPE_CHECKING:
    from .payments import Order


INCOMPLETE = {"method_unverified", "amount_missing", "amount_invalid", "currency_missing"}

REASONS = {
    "invoice_missing": "Касса не подтвердила исходную сумму счёта при создании",
    "invoice_mismatch": "Сумма при создании счёта не совпала с заказом",
    "provider_failed": "Касса сообщила о сбое платежа",
    "provider_unavailable": "Касса недоступна",
    "transaction_missing": "Касса не нашла транзакцию",
    "transaction_mismatch": "ID транзакции не совпал с сохранённым",
    "payload_mismatch": "Касса не подтвердила номер заказа в payload",
    "status_missing": "В ответе кассы нет статуса",
    "provider_status_unknown": "Касса вернула неизвестный статус",
    "status_unverified": "Касса пока не подтвердила заявленный статус",
    "method_unverified": "Касса не подтвердила способ оплаты СБП",
    "amount_missing": "Касса не вернула сумму счёта",
    "amount_invalid": "Не удалось прочитать сумму счёта",
    "currency_missing": "Касса не подтвердила валюту счёта",
    "amount_mismatch": "Сумма счёта не совпала с заказом",
    "currency_mismatch": "Валюта счёта не совпала с заказом",
    "account_missing": "Аккаунт заказа недоступен",
    "callback_conflict": "Подлинный вебхук и проверка кассы расходятся",
    "review_required": "Заказ уже на сверке. Автоматического зачисления нет",
}


def amount(value) -> Decimal | None:
    # GET декодируется через parse_float=Decimal. Не округляем даже доли копейки.
    if type(value) is str:
        if not re.fullmatch(r"[0-9]{1,12}(?:[.][0-9]{1,64})?", value):
            return None
        value = Decimal(value)
    elif type(value) is int:
        value = Decimal(value)
    elif type(value) is float:
        value = Decimal.from_float(value)
    if type(value) is not Decimal or not value.is_finite() or value < 0:
        return None
    return value


def display(value) -> str:
    n = amount(value)
    if n is None or n.adjusted() > 11 or n.as_tuple().exponent < -64:
        return "—"
    whole, _, fraction = format(n, "f").partition(".")
    return whole + "." + fraction.rstrip("0").ljust(2, "0")


def identity(order: Order, data: dict | None) -> str | None:
    if data is None:
        return "transaction_missing"
    if not order.provider_id or data.get("id") != order.provider_id:
        return "transaction_mismatch"
    if data.get("payload") != order.id:
        return "payload_mismatch"
    if not isinstance(data.get("status"), str) or not data["status"].strip():
        return "status_missing"
    return None


def details(data: dict) -> dict:
    return data["paymentDetails"] if isinstance(data.get("paymentDetails"), dict) else {}


def paid_summary(order: Order) -> str:
    # Состояние paid нового пополнения означает, что GET точно совпал с сохранённым итогом.
    total = str(order.expected).replace(".", ",")
    return f"Счёт {order.amount} ₽. По сверке кассы {total} ₽. Зачислено {order.amount} ₽."


def invoice_issue(order: Order) -> str | None:
    # У старых счетов без надбавки GET должен сам подтвердить ровно номинал.
    if order.plan == "test_topup":
        if order.invoice_kopecks is None:
            return "invoice_missing" if order.buyer_fee_kopecks else None
        if order.invoice_kopecks != order.amount * 100:
            return "invoice_mismatch"
    return None


def issue(order: Order, data: dict, signed: dict | None = None) -> str | None:
    """После проверки привязки и статуса CONFIRMED. Подлинный callback может только остановить зачисление."""
    if order.method != 2 or data.get("paymentMethod") not in ("SBPQR", 2):
        return "method_unverified"
    info = details(data)
    raw, currency = info.get("amount"), info.get("currency")
    if raw is None or (isinstance(raw, str) and not raw.strip()):
        return "amount_missing"
    actual = amount(raw)
    if actual is None:
        return "amount_invalid"
    if not isinstance(currency, str) or not re.fullmatch(r"[a-zA-Z]{3,4}", currency):
        return "currency_missing"
    if currency.upper() != "RUB":
        return "currency_mismatch"
    if problem := invoice_issue(order):
        return problem
    if actual != order.expected:
        return "amount_mismatch"
    if not order.user_id:
        return "account_missing"
    if signed:
        if (("status" in signed and str(signed["status"]).upper() != "CONFIRMED")
                or ("amount" in signed and amount(signed["amount"]) != actual)
                or ("currency" in signed and str(signed["currency"]).upper() != currency.upper())
                or ("payload" in signed and signed["payload"] != order.id)
                or ("paymentMethod" in signed and signed["paymentMethod"] not in ("SBPQR", 2))):
            return "callback_conflict"
    return None


def remember(con, order_id: str, reason: str | None, verified: dict | None = None) -> None:
    # Только код и пригодная сумма из уже привязанного GET. Никаких полей вебхука.
    key = "topup_check:" + order_id
    if reason not in REASONS:
        con.execute("DELETE FROM kv WHERE key = ?", (key,))
        return
    value = reason
    if verified and verified["status"].upper() == "CONFIRMED":
        info = details(verified)
        actual = display(info.get("amount"))
        currency = info.get("currency")
        if (actual != "—" and isinstance(currency, str)
                and currency.upper() in {"RUB", "USD", "EUR", "BYN", "KZT", "USDT"}):
            value += f" {actual} {currency.upper()}"
    kv_set(con, key, value)


def _result(con, order_id: str) -> tuple[str | None, str]:
    value = kv_get(con, "topup_check:" + order_id) or ""
    code, _, actual = value.partition(" ")
    return (code if code in REASONS else None), actual


def reason_code(con, order_id: str) -> str | None:
    return _result(con, order_id)[0]


def reason(con, order_id: str) -> str | None:
    code, actual = _result(con, order_id)
    note = REASONS.get(code)
    if note and actual:
        return f"{note}. По сверке кассы {actual}"
    return note
