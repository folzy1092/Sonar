"""Клиент Platega (docs.platega.io): создать платёж, спросить статус, проверить вебхук.

Ключи — из `.env` (`PLATEGA_MERCHANT_ID`, `PLATEGA_SECRET`), в журнал не пишутся. Ссылку на форму оплаты берём из
ответа каждый раз: домен у Platega меняется.
"""
from __future__ import annotations

import hmac
import logging
from dataclasses import dataclass

import aiohttp

log = logging.getLogger(__name__)
TIMEOUT_S = 20


class PlategaError(Exception):
    """Platega не ответила или ответила ошибкой — заказ не создан / статус неизвестен."""


@dataclass(frozen=True)
class Created:
    transaction_id: str
    url: str


@dataclass(frozen=True)
class Payer:
    """Кто платит — для антифрода Platega. Почты Sonar не собирает, поэтому `metadata.user_email` — постоянный номер
    пользователя с известным почтовым доменом (`<номер>@mail.ru`, сценарий 3 памятки Platega): один человек — один адрес
    во всех платежах, по нему Platega видит историю покупателя."""
    user_id: str
    number: int
    username: str
    ip: str


def user_email(number: int) -> str:
    """Идентификатор покупателя для Platega: тот же номер — тот же адрес в каждом платеже."""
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
                "metadata": {"user_email": user_email(payer.number), "userId": payer.user_id,
                             "userName": payer.username, "clientIp": payer.ip}}
        path = "/v2/transaction/process"
        if method is not None:
            body["paymentMethod"] = method
            path = "/transaction/process"
        data = await self._call("POST", path, body)
        tid, url = data.get("transactionId"), data.get("redirect") or data.get("url")
        if not isinstance(tid, str) or not isinstance(url, str) or not url.startswith("https://"):
            raise PlategaError("в ответе нет transactionId или ссылки на оплату")
        return Created(tid, url)

    async def status(self, transaction_id: str) -> dict | None:
        """`{id, status, paymentDetails: {amount, currency}, payload, …}`; None — Platega такого платежа не знает."""
        return await self._call("GET", f"/transaction/{transaction_id}", None, missing_ok=True)

    async def _call(self, method: str, path: str, body: dict | None, missing_ok: bool = False) -> dict | None:
        try:
            async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as http:
                async with http.request(method, self.base_url + path, json=body, headers=self._headers()) as r:
                    if r.status == 404 and missing_ok:
                        return None
                    data = await r.json(content_type=None)
                    if r.status >= 400 or not isinstance(data, dict):
                        code = data.get("code") if isinstance(data, dict) else None
                        log.warning("Platega %s %s → %s %s", method, path.split("/")[1], r.status, code)
                        raise PlategaError(f"Platega ответила {r.status}")
                    return data
        except (aiohttp.ClientError, TimeoutError, ValueError) as err:
            log.warning("Platega %s %s: %s", method, path.split("/")[1], type(err).__name__)
            raise PlategaError("нет связи с Platega") from None
