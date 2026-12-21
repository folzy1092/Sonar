"""Клиент Platega (docs.platega.com): создать платёж, спросить статус, сверить заголовки вебхука.

Ключи — из `.env` (`PLATEGA_MERCHANT_ID`, `PLATEGA_SECRET`), в журнал не пишутся. Ссылку на форму оплаты берём из
ответа каждый раз: домен у Platega меняется.
"""
from __future__ import annotations

import hmac
import json
import logging
import re
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
from functools import partial

import aiohttp

log = logging.getLogger(__name__)
TIMEOUT_S = 20
# Не округлять сумму ответа кассы к 10.00 ещё на этапе декодирования JSON.
_STATUS_JSON = partial(json.loads, parse_float=Decimal)


class PlategaError(Exception):
    """Platega не ответила или ответила ошибкой — заказ не создан / статус неизвестен."""


@dataclass(frozen=True)
class Created:
    transaction_id: str
    url: str
    invoice_kopecks: int | None = None


def _sbp_invoice(data: dict, merchant: str) -> int | None:
    """Ответ POST /transaction/process содержит строку вида «100 RUB», в GET другой формат."""
    if data.get("paymentMethod") not in ("SBPQR", 2) or data.get("merchantId", merchant) != merchant:
        return None
    raw = data.get("paymentDetails")
    # Не выводим номинал из итоговой суммы и не отбрасываем значащие доли копейки.
    match = re.fullmatch(r"([0-9]{1,12})(?:[.]([0-9]{1,2})0{0,62})? RUB", raw) if isinstance(raw, str) else None
    if not match:
        return None
    return int(match[1]) * 100 + int((match[2] or "").ljust(2, "0"))


@dataclass(frozen=True)
class Payer:
    """Кто платит — для антифрода Platega. Почты Sonar не собирает, поэтому `metadata.user_email` — постоянный
    идентификатор покупателя: у кого привязан Telegram — `<telegram_id>@telegram.org` (сценарий «Telegram» в доке),
    у остальных — номер в Sonar с известным почтовым доменом (`<номер>@mail.ru`, сценарий «не собираете e-mail»).
    Один человек — один адрес во всех платежах, по нему Platega видит историю покупателя."""
    user_id: str
    number: int
    username: str
    ip: str
    tg_id: int | None = None


def user_email(number: int, tg_id: int | None = None) -> str:
    """Идентификатор покупателя для Platega: тот же человек — тот же адрес в каждом платеже. Только числовой
    Telegram ID (не @username и не голое число)."""
    if tg_id:
        return f"{tg_id}@telegram.org"
    return f"{number}@mail.ru"


class Platega:
    def __init__(self, merchant_id: str, secret: str, base_url: str):
        self.merchant_id, self.secret, self.base_url = merchant_id, secret, base_url.rstrip("/")

    def _headers(self) -> dict[str, str]:
        return {"X-MerchantId": self.merchant_id, "X-Secret": self.secret, "Content-Type": "application/json"}

    def authentic(self, headers) -> bool:
        """Вебхук от Platega: те же X-MerchantId и X-Secret, что у нас (сравнение без утечки по времени)."""
        merchant = headers.get("x-merchantid", "")
        secret = headers.get("x-secret", "")
        return (hmac.compare_digest(merchant.encode(), self.merchant_id.encode())
                and hmac.compare_digest(secret.encode(), self.secret.encode()))

    async def create(self, *, order_id: str, amount: int, method: int | None, description: str,
                     return_url: str, failed_url: str, payer: Payer) -> Created:
        body = {"paymentDetails": {"amount": amount, "currency": "RUB"}, "description": description,
                "return": return_url, "failedUrl": failed_url, "payload": order_id,
                "metadata": {"user_email": user_email(payer.number, payer.tg_id), "userId": payer.user_id,
                             "userName": payer.username, "clientIp": payer.ip}}
        path = "/v2/transaction/process"
        if method is not None:
            body["paymentMethod"] = method
            path = "/transaction/process"
        data = await self._call("POST", path, body)
        tid, url = data.get("transactionId"), data.get("redirect") or data.get("url")
        if not isinstance(tid, str) or not tid.strip() or not isinstance(url, str) or not url.startswith("https://"):
            raise PlategaError("в ответе нет transactionId или ссылки на оплату")
        return Created(tid, url, _sbp_invoice(data, self.merchant_id) if method == 2 else None)

    async def status(self, transaction_id: str) -> dict | None:
        """`{id, status, paymentDetails: {amount, currency}, payload, …}`; None — Platega такого платежа не знает."""
        return await self._call("GET", f"/transaction/{transaction_id}", None, missing_ok=True, status_json=True)

    async def cancel_supported(self, transaction_id: str) -> dict | None:
        """`GET /transaction/{id}/cancel-supported` (полный возврат): `{supported, totalDeductUsdt, blockReason, …}`.
        Ничего не меняет и денег не двигает; `supported: false` — не хватает баланса кассы или платёж не возвращается.
        None — Platega такого платежа не знает."""
        return await self._call("GET", f"/transaction/{transaction_id}/cancel-supported", None, missing_ok=True)

    async def cancel(self, transaction_id: str) -> dict:
        """`POST /transaction/{id}/cancel` — вернуть плательщику ВСЮ сумму (тело и сумма не передаются, иначе 400).
        Ответ: `{transactionId, accepted, manualControlRequired, message, refundOperationId}`; повтор, пока возврат идёт,
        — `200` c `accepted: false`. Итог приходит колбэком `CHARGEBACKED` (в нём `refundId` = `refundOperationId`)."""
        return await self._call("POST", f"/transaction/{transaction_id}/cancel", None)

    async def balance_probe(self) -> int:
        """Лёгкая проверка пары ключей для «Касса» в админке: `GET /balance/all`, вернуть только код ответа
        (200 — ключи приняты, 401 — нет). Тело не читаем и не логируем: там суммы. Нет связи — PlategaError."""
        try:
            async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as http:
                async with http.get(self.base_url + "/balance/all", headers=self._headers()) as r:
                    return r.status
        except (aiohttp.ClientError, TimeoutError) as err:
            log.warning("Platega balance: %s", type(err).__name__)
            raise PlategaError("нет связи с Platega") from None

    async def _call(self, method: str, path: str, body: dict | None, missing_ok: bool = False, *,
                    status_json: bool = False) -> dict | None:
        try:
            async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as http:
                async with http.request(method, self.base_url + path, json=body, headers=self._headers()) as r:
                    if r.status == 404 and missing_ok:
                        return None
                    data = await r.json(content_type=None, loads=_STATUS_JSON if status_json else json.loads)
                    if r.status >= 400 or not isinstance(data, dict):
                        log.warning("Platega %s %s → HTTP %s", method, path.split("/")[1], r.status)
                        raise PlategaError(f"Platega ответила {r.status}")
                    return data
        except (aiohttp.ClientError, TimeoutError, ValueError, InvalidOperation) as err:
            log.warning("Platega %s %s: %s", method, path.split("/")[1], type(err).__name__)
            raise PlategaError("нет связи с Platega") from None
