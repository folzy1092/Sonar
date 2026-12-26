"""Разрешенные поля журнала оператора. При решении о зачислении этот модуль не используется."""
from __future__ import annotations

import json
import re
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation


def _observed_decimal(raw: str) -> Decimal | None:
    # Не роняем выдачу ссылки из-за слишком длинного числа в ответе кассы.
    try:
        return Decimal(raw) if len(raw) <= 128 else None
    except ArithmeticError:
        return None


def loads_receipt(raw: str | bytes):
    return json.loads(raw, parse_float=_observed_decimal)


def _safe_amount(value) -> str:
    if type(value) not in (str, int, float, Decimal):
        return "—"
    text = str(value)
    if not re.fullmatch(r"[0-9]{1,12}(?:[.][0-9]{1,8})?", text):
        return "—"
    try:
        return format(Decimal(text), "f")
    except InvalidOperation:
        return "—"


def _safe_topup_amount(value) -> str:
    """Только отображение: GET может передать копейки с длинным нулевым хвостом."""
    if type(value) is Decimal:
        # Не разворачиваем неограниченную экспоненту в строку журнала.
        if (not value.is_finite() or value.is_signed() or value.adjusted() > 11
                or value.as_tuple().exponent < -64):
            return "—"
        value = format(value, "f")
    if type(value) is str:
        if not re.fullmatch(r"[0-9]{1,12}(?:[.][0-9]{1,64})?", value):
            return "—"
        whole, dot, fraction = value.partition(".")
        return whole + dot + fraction.rstrip("0").ljust(2, "0") if dot else whole
    return _safe_amount(value)


def _safe_currency(value) -> str:
    return value.upper() if type(value) is str and value.upper() in {"RUB", "USD", "EUR", "BYN", "KZT", "USDT"} else "—"


@dataclass(frozen=True)
class ReceiptFields:
    amount: str = "—"
    amount_type: str = "missing"
    currency: str = "—"
    commission: str = "—"
    commission_type: str = "—"

    @classmethod
    def from_data(cls, data: dict, source: str) -> ReceiptFields:
        details = data if source == "callback" else data.get("paymentDetails")
        # В POST поле строковое, например «100 RUB». Это не доказывает базу без комиссии.
        if source == "create" and type(details) is str:
            match = re.fullmatch(r"([0-9]{1,12}(?:[.][0-9]{1,64})?) ([A-Z]{3,4})", details)
            amount, currency = match.groups() if match else (None, None)
            kind = "string"
        else:
            fields = details if type(details) is dict else {}
            amount, currency = fields.get("amount"), fields.get("currency")
            kind = ("missing" if "amount" not in fields else
                    "number" if type(amount) in (int, float, Decimal) else
                    "string" if type(amount) is str else "invalid")
        code = data.get("comissionType")  # Поле так называется у кассы; не выводим плательщика из этого кода.
        return cls(_safe_topup_amount(amount), kind, _safe_currency(currency),
                   _safe_topup_amount(data.get("comission")), str(code) if type(code) is int and 0 <= code <= 255 else "—")
