"""Блок «Касса» на странице `/admin/server` (Э6, пункт D): кнопка «Проверить» и итог последней проверки.

Проверяем по порядку: DNS до хоста кассы, HTTPS до него, пару ключей лёгким `GET /balance/all` (только «принята / 401 /
ошибка N», без сумм и ключей), доступность нашего callback URL снаружи (пустой POST должен дать 200). На всё про сеть
отведено 35 секунд на проверку, как у `/diag` в магазине. Итог лежит в `kv` (`pay:kassa_check`) и показывается на странице:
кнопка работает без JS (POST → редирект). Упал DNS, HTTPS или ключи — одно сообщение в группу поддержки
(`pay_notify.notify_kassa_error`, не чаще раза в час). Ключи и `X-Secret` в ответ, журнал и сообщения не попадают.
"""
from __future__ import annotations

import asyncio
import json
import logging
import socket
import sqlite3
import time
from urllib.parse import urlsplit

import aiohttp

from .. import pay_notify
from ..db import kv_get, kv_set, now_ms
from ..platega import Platega, PlategaError
from . import payments as admin_payments
from . import prefs

log = logging.getLogger("sonar.admin.kassa")

CHECK_KEY = "pay:kassa_check"                       # kv: JSON {at, items} последней проверки
CALLBACK_URL = "https://try-sonar.ru/api/pay/platega/callback"   # вписан в кабинете Platega, менять нельзя
DEFAULT_HOST = "api.payplatform.cc"
BUDGET_S = 35


def _host(base_url: str) -> str:
    return urlsplit(base_url).hostname or DEFAULT_HOST


def _left(deadline: float) -> float:
    return max(1.0, deadline - time.monotonic())


# ---- сетевые шаги: по отдельности, чтобы тест подменял их без сети ----

async def resolve(host: str, timeout: float) -> None:
    """DNS: хост резолвится. Не вышло — OSError / TimeoutError."""
    loop = asyncio.get_running_loop()
    await asyncio.wait_for(loop.getaddrinfo(host, 443, type=socket.SOCK_STREAM), timeout)


async def https_probe(url: str, timeout: float) -> int:
    """HTTPS до хоста с проверкой сертификата; любой ответ (даже 404) — хост доступен. → код ответа."""
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as http:
        async with http.get(url) as r:
            return r.status


async def callback_probe(url: str, timeout: float) -> int:
    """Пустой POST в наш callback — так его проверяет Platega при сохранении адреса. Метку «последний колбэк» не трогает."""
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=timeout)) as http:
        async with http.post(url, data=b"", headers={"X-Sonar-Probe": "1"}) as r:
            return r.status


def _client(st) -> Platega | None:
    """Клиент кассы: рабочий, а если оплата выключена в .env, но ключи заданы — временный (проверить ключи до включения)."""
    client = getattr(st, "platega", None)
    if client is not None:
        return client
    s = st.settings
    if s.platega_merchant_id and s.platega_secret:
        return Platega(s.platega_merchant_id, s.platega_secret, s.platega_base_url)
    return None


def _item(key: str, label: str, ok: bool | None, text: str) -> dict:
    """`ok`: True — в порядке, False — сломано, None — не проверено."""
    return {"key": key, "label": label, "ok": ok, "text": text}


async def run(st) -> dict:
    """Прогнать проверку, сохранить итог, при поломке (DNS / HTTPS / ключи) — написать в группу поддержки."""
    deadline = time.monotonic() + BUDGET_S
    host = _host(st.settings.platega_base_url)
    items: list[dict] = []

    dns_ok = False
    try:
        await resolve(host, _left(deadline))
        dns_ok = True
        items.append(_item("dns", "DNS", True, f"{host} резолвится"))
    except (OSError, TimeoutError):
        items.append(_item("dns", "DNS", False, f"{host} не резолвится"))

    https_ok = False
    if not dns_ok:
        items.append(_item("https", "HTTPS", None, "не проверено: нет DNS"))
    else:
        try:
            await https_probe(st.settings.platega_base_url, _left(deadline))
            https_ok = True
            items.append(_item("https", "HTTPS", True, f"{host} отвечает, сертификат принят"))
        except aiohttp.ClientSSLError:
            items.append(_item("https", "HTTPS", False, f"{host}: сертификат не принят"))
        except (aiohttp.ClientError, OSError, TimeoutError):
            items.append(_item("https", "HTTPS", False, f"{host} не отвечает по HTTPS"))

    client = _client(st)
    if client is None:
        items.append(_item("keys", "Ключи", None, "не проверено: ключи Platega не заданы в .env"))
    elif not https_ok:
        items.append(_item("keys", "Ключи", None, "не проверено: касса недоступна"))
    else:
        try:
            code = await asyncio.wait_for(client.balance_probe(), _left(deadline))
            if code == 200:
                items.append(_item("keys", "Ключи", True, "ключи приняты"))
            elif code in (401, 403):
                items.append(_item("keys", "Ключи", False, f"{code}: пара ключей не принята"))
            else:
                items.append(_item("keys", "Ключи", False, f"ошибка {code}"))
        except (PlategaError, TimeoutError):
            items.append(_item("keys", "Ключи", False, "касса не ответила"))

    try:
        code = await callback_probe(CALLBACK_URL, _left(deadline))
        items.append(_item("callback", "Callback снаружи", code == 200,
                           "пустой POST принят (200)" if code == 200 else f"пустой POST дал {code}, а нужен 200"))
    except (aiohttp.ClientError, OSError, TimeoutError):
        items.append(_item("callback", "Callback снаружи", None, "не проверено: до своего адреса не достучаться"))

    result = {"at": now_ms(), "items": items}
    kv_set(st.con, CHECK_KEY, json.dumps(result, ensure_ascii=False))
    broken = [f"{i['label']}: {i['text']}" for i in items if i["key"] != "callback" and i["ok"] is False]
    if broken:
        await pay_notify.notify_kassa_error(st, "проверка из админки не прошла. " + "; ".join(broken))
    return result


def last_result(con: sqlite3.Connection) -> dict | None:
    try:
        data = json.loads(kv_get(con, CHECK_KEY) or "")
    except ValueError:
        return None
    return data if isinstance(data, dict) and isinstance(data.get("items"), list) else None


def state(st) -> str:
    """Одной строкой, почему оплата включена или нет."""
    if getattr(st, "platega", None) is None:
        return "выключена в .env (нет PAYMENTS_ENABLED=1 или ключей Platega)"
    return "включена" if prefs.pay_switch_on(st.con) else "выключена переключателем в «Настройках»"


def page_data(st) -> dict:
    """Всё, что рисует блок «Касса» в server.html."""
    att = admin_payments.attention(st.con)
    return {"state": state(st), "check": last_result(st.con), "last_check": att["last_check"],
            "last_callback": att["last_callback"], "last_callback_code": att["last_callback_code"],
            "attention": att["total"], "host": _host(st.settings.platega_base_url), "callback_url": CALLBACK_URL}
