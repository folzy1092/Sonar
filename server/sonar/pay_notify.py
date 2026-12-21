"""Уведомления об оплате в группу поддержки (Э6, пункт E): оплачено, возврат, спор, расхождение суммы,
заказ висит дольше часа, ошибка сверки и ошибка диагностики кассы.

* Уведомление никогда не влияет на заказ: любая ошибка (нет прав у бота, нет сети, таймаут) ловится здесь,
  уходит в `log.warning`, а колбэк и сверка отвечают как обычно.
* Одно сообщение на событие: ключ дедупа лежит в `kv` (`paynotify:…`). Для оплат это `id + status` Platega
  (у возвратов `refundId`), для «висит дольше часа» — заказ, для ошибок сверки и кассы — не чаще раза в час.
* Куда: `app.state.pay_log` (`PayLog`) — группа поддержки `SUPPORT_GROUP_ID`. Своей темы у оплат нет (в группе
  темы заводятся по одной на каждое обращение, `bot/support.py`), поэтому без темы; `thread_id` — для будущей.
* В тексте: номер заказа (последние 8 знаков, как в чеке), сумма, способ, @username, что случилось, время.
  Без почты покупателя, ключей и `X-Secret`.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import re
import sqlite3
from datetime import datetime, timedelta, timezone

from . import payments, subs
from .db import now_ms

log = logging.getLogger("sonar.pay_notify")

SEND_TIMEOUT_S = 10                 # колбэк Platega ждёт ответ 60 с: сообщение в Telegram не должно его задерживать
HOUR_MS = 3_600_000
STUCK_AFTER_MS = HOUR_MS            # заказ pending дольше часа
ERROR_EVERY_MS = HOUR_MS            # одна ошибка сверки на заказ в час
MSK = timezone(timedelta(hours=3))
METHOD_NAMES = {2: "СБП", 3: "ЕРИП", 11: "карта", 12: "карта (международная)", 13: "криптовалюта", 14: "SberPay"}
WHAT = {
    "paid": "оплачено",
    "mismatch": "расхождение: сумма или аккаунт не сошлись, подписка не выдана, нужен разбор",
    "disputed": "открыт спор, деньги заморожены у Platega, нужен разбор",
    "chargeback": "возврат платежа банком (chargeback), оплаченный срок оборван",
    "refunded": "возврат по запросу владельца выполнен, оплаченный срок оборван",
}
EMAIL_RE = re.compile(r"\S+@\S+")


class PayLog:
    """Куда писать: бот (aiogram `Bot`), чат и необязательная тема."""

    def __init__(self, bot, chat_id: int, thread_id: int | None = None):
        self.bot, self.chat_id, self.thread_id = bot, chat_id, thread_id

    async def send(self, text: str) -> None:
        await self.bot.send_message(chat_id=self.chat_id, text=text[:4096], message_thread_id=self.thread_id,
                                    link_preview_options={"is_disabled": True})


# ---- дедуп в kv ----

def _claim(con: sqlite3.Connection, key: str, now: int, window_ms: int | None = None) -> bool:
    """Занять ключ: True — сообщения с таким ключом ещё не было (или окно `window_ms` прошло). Один атомарный запрос."""
    key = "paynotify:" + key
    if window_ms is None:
        return con.execute("INSERT OR IGNORE INTO kv (key, value) VALUES (?, ?)", (key, str(now))).rowcount == 1
    return con.execute("INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value"
                       " WHERE CAST(value AS INTEGER) <= ?", (key, str(now), now - window_ms)).rowcount == 1


def _release(con: sqlite3.Connection, key: str) -> None:
    con.execute("DELETE FROM kv WHERE key = ?", ("paynotify:" + key,))


def clean(text: str, st=None) -> str:
    """Из текста ошибки — почту и ключи Platega долой."""
    s = getattr(st, "settings", None)
    for secret in (getattr(s, "platega_secret", ""), getattr(s, "platega_merchant_id", "")):
        if secret and len(secret) >= 4:
            text = text.replace(secret, "***")
    return EMAIL_RE.sub("***", text)[:400]


async def _send(st, key: str, text: str, window_ms: int | None = None) -> bool:
    """Занять ключ и отправить. Не получилось — ключ освобождается, исключение не выходит наружу."""
    pay_log = getattr(st, "pay_log", None)
    if pay_log is None:
        return False
    try:
        if not _claim(st.con, key, now_ms(), window_ms):
            return False
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об оплате: дедуп не сработал (%s)", type(exc).__name__)
        return False
    try:
        await asyncio.wait_for(pay_log.send(text), SEND_TIMEOUT_S)
        return True
    except BaseException as e:  # noqa: BLE001 — в том числе отмену: ключ не должен остаться занятым
        try:
            _release(st.con, key)
        except Exception:  # noqa: BLE001
            pass
        if isinstance(e, (asyncio.CancelledError, KeyboardInterrupt, SystemExit)):
            raise
        log.warning("уведомление об оплате не ушло в группу поддержки: %s", type(e).__name__)
        return False


# ---- текст ----

def _when(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, tz=MSK).strftime("%d.%m.%Y %H:%M МСК")


def _head(con: sqlite3.Connection, order: payments.Order) -> str:
    """«Оплата: заказ 1a2b3c4d, 299 ₽, СБП, @user»."""
    row = con.execute("SELECT username FROM users WHERE id = ?", (order.user_id,)).fetchone() if order.user_id else None
    who = f"@{row['username']}" if row else "аккаунт удалён"
    method = METHOD_NAMES.get(order.method, "способ не выбран" if order.method is None else "Platega")
    return f"Оплата: заказ {order.id[-8:]}, {order.amount} ₽, {method}, {who}"


def _details(order: payments.Order, now: int) -> str:
    plan = subs.PLANS[order.plan][0] if order.plan in subs.PLANS else order.plan
    lines = [f"Тариф: {plan}, {order.months} мес."]
    if order.provider_id:
        lines.append(f"Platega: {order.provider_id}")
    lines.append(f"Время: {_when(now)}")
    return "\n".join(lines)


def order_text(con: sqlite3.Connection, order: payments.Order, what: str, now: int | None = None) -> str:
    return f"{_head(con, order)} — {what}\n{_details(order, now or now_ms())}"


# ---- события ----

async def announce(st, order_id: str, outcome: str, key: str | None = None) -> bool:
    """Итог `payments.apply` → сообщение в группу (paid, mismatch, disputed, chargeback, refunded). Остальное молчит.
    `key` — `id + status` Platega (у возвратов `refundId`); без него — заказ + итог. У спора к ключу добавляется
    момент, когда заказ перешёл в спор."""
    what = WHAT.get(outcome)
    if what is None or getattr(st, "pay_log", None) is None:
        return False
    try:
        order = payments.get(st.con, order_id)
        if order is None:
            return False
        key = key or f"{order_id}:{outcome}"
        if outcome == "disputed":
            # спор могли снять и открыть снова: каждый новый спор — своё сообщение (ключ с моментом перехода в спор)
            at = st.con.execute("SELECT updated_at FROM payments WHERE id = ?", (order_id,)).fetchone()[0]
            key += f":{at}"
        return await _send(st, key, order_text(st.con, order, what))
    except Exception:  # noqa: BLE001
        log.warning("уведомление об оплате %s: %s", order_id, outcome, exc_info=True)
        return False


async def stuck_orders(st, now: int | None = None) -> int:
    """`pending` дольше часа — по одному сообщению на заказ (дальше двух суток Platega заказ сама отменяет)."""
    if getattr(st, "pay_log", None) is None:
        return 0
    now = now or now_ms()
    sent = 0
    try:
        rows = st.con.execute("SELECT * FROM payments WHERE status = 'pending' AND created_at <= ? AND created_at > ?"
                              " AND plan != ? ORDER BY created_at LIMIT 50",
                              (now - STUCK_AFTER_MS, now - payments.STALE_HORIZON_MS, payments.TEST_TOPUP_PLAN)).fetchall()
        for row in rows:
            order = payments.Order.of(row)
            what = f"не оплачен уже больше часа (создан {_when(order.created_at)})"
            if await _send(st, f"{order.id}:stuck", order_text(st.con, order, what, now)):
                sent += 1
    except Exception:  # noqa: BLE001
        log.warning("уведомления о зависших заказах", exc_info=True)
    return sent


async def recon_error(st, order: payments.Order, err: BaseException) -> bool:
    """Сверка заказа с Platega не удалась. Не чаще одного сообщения на заказ в час."""
    if order.plan == payments.TEST_TOPUP_PLAN or getattr(st, "pay_log", None) is None:
        return False
    try:
        # текст ошибки — только у PlategaError (наши фиксированные строки); у остальных исключений — одно имя класса
        reason = str(err) if type(err).__name__ == "PlategaError" else type(err).__name__
        what = f"ошибка сверки с Platega: {clean(reason, st)}"
        return await _send(st, f"{order.id}:recon-error", order_text(st.con, order, what), ERROR_EVERY_MS)
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об ошибке сверки %s: %s", order.id[-8:], type(exc).__name__)
        return False


async def order_error(st, order: payments.Order, err: BaseException) -> bool:
    """Касса не создала платёж по новому заказу. Одно сообщение в час на одинаковый текст ошибки (не на заказ:
    когда касса лежит, на каждого покупателя поддержку не заваливаем). Не бросает."""
    if getattr(st, "pay_log", None) is None:
        return False
    try:
        reason = str(err) if type(err).__name__ == "PlategaError" else type(err).__name__
        reason = clean(reason, st)
        key = "create:" + hashlib.sha1(reason.encode()).hexdigest()[:12]
        return await _send(st, key, order_text(st.con, order, f"касса не создала платёж: {reason}"), ERROR_EVERY_MS)
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об ошибке создания заказа %s: %s", order.id[-8:], type(exc).__name__)
        return False


async def notify_kassa_error(st, text: str) -> bool:
    """Ошибка диагностики кассы (пункт D): одно сообщение в час на одинаковый текст. Вызывается как
    `await pay_notify.notify_kassa_error(request.app.state, "…")`; не бросает."""
    if getattr(st, "pay_log", None) is None:
        return False
    try:
        text = clean(text, st)
        key = "kassa:" + hashlib.sha1(text.encode()).hexdigest()[:12]
        return await _send(st, key, f"Касса Platega: {text}\nВремя: {_when(now_ms())}", ERROR_EVERY_MS)
    except Exception:  # noqa: BLE001
        log.warning("уведомление об ошибке кассы", exc_info=True)
        return False

