"""Уведомления об оплате в группу поддержки (Э6, пункт E): оплачено, возврат, спор, расхождение суммы,
заказ висит дольше часа, ошибка сверки и ошибка диагностики кассы.

* Уведомление никогда не влияет на заказ: любая ошибка (нет прав у бота, нет сети, таймаут) ловится здесь,
  уходит в `log.warning`, а колбэк и сверка отвечают как обычно.
* Одно сообщение на событие: ключ дедупа лежит в `kv` (`paynotify:…`). Для оплат это `id + status` Platega
  (у возвратов `refundId`), для «висит дольше часа» — заказ, для ошибок сверки и кассы — не чаще раза в час.
* Куда: `app.state.pay_log` (`PayLog`) — группа поддержки `SUPPORT_GROUP_ID`. Своей темы у оплат нет (в группе
  темы заводятся по одной на каждое обращение, `bot/support.py`), поэтому без темы; `thread_id` — для будущей.
* В тексте: номер заказа (последние 8 знаков, как в чеке), сумма, способ, что случилось, время.
  Без аккаунта покупателя, идентификатора кассы, ссылок, ключей или `X-Secret`.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import re
import sqlite3
from datetime import datetime, timedelta, timezone

from . import payments, subs
from .platega_observation import ReceiptFields, _safe_amount, _safe_currency, _safe_topup_amount
from .db import now_ms, tx

log = logging.getLogger("sonar.pay_notify")

SEND_TIMEOUT_S = 10                 # колбэк Platega ждёт ответ 60 с: сообщение в Telegram не должно его задерживать
HOUR_MS = 3_600_000
OUTBOX_MAX = 2_000
OUTBOX_BATCH = 5
OUTBOX_LIFE_MS = 26 * HOUR_MS
OUTBOX_MAX_ATTEMPTS = 8
OUTBOX_LEASE_MS = 60_000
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


def _delivered(con: sqlite3.Connection, key: str, now: int, window_ms: int | None) -> bool:
    row = con.execute("SELECT value FROM kv WHERE key = ?", ("paynotify:" + key,)).fetchone()
    return row is not None and (window_ms is None or int(row[0]) > now - window_ms)


def _destination(pay_log) -> tuple[int | None, int | None]:
    chat = getattr(pay_log, "chat_id", None)
    thread = getattr(pay_log, "thread_id", None)
    return (chat if type(chat) is int else None, thread if type(thread) is int else None)


def _queue(st, key: str, text: str, window_ms: int | None, now: int) -> bool:
    """Сохранить только сообщение, уже собранное внутренним безопасным форматтером. Не меняет оплату."""
    con = st.con
    if con.in_transaction:
        # Даже SQLITE_FULL может отменить всю транзакцию: уведомление пишется только после коммита оплаты.
        log.warning("уведомление об ошибке оплаты не сохранено: активна другая транзакция")
        return False
    chat, thread = _destination(getattr(st, "pay_log", None))
    try:
        with tx(con):
            if _delivered(con, key, now, window_ms):
                return False
            if con.execute("SELECT 1 FROM pay_notify_outbox WHERE dedup_key = ?", (key,)).fetchone():
                return True
            if con.execute("SELECT COUNT(*) FROM pay_notify_outbox").fetchone()[0] >= OUTBOX_MAX:
                log.warning("уведомление об ошибке оплаты не сохранено: очередь заполнена")
                return False
            con.execute("INSERT INTO pay_notify_outbox"
                        " (dedup_key, message, window_ms, target_chat, target_thread, next_at, expires_at)"
                        " VALUES (?, ?, ?, ?, ?, ?, ?)", (key, text, window_ms, chat, thread, now, now + OUTBOX_LIFE_MS))
        return True
    except (sqlite3.Error, ValueError) as exc:
        log.warning("уведомление об ошибке оплаты не сохранено (%s)", type(exc).__name__)
        return False


def _finish(con: sqlite3.Connection, key: str, lease: int, now: int) -> bool:
    with tx(con):
        if con.execute("DELETE FROM pay_notify_outbox WHERE dedup_key = ? AND lease_until = ?", (key, lease)).rowcount != 1:
            return False
        con.execute("INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                    ("paynotify:" + key, str(now)))
    return True


async def _attempt(st, key: str, now: int) -> bool:
    pay_log = getattr(st, "pay_log", None)
    if pay_log is None:
        return False
    chat, thread = _destination(pay_log)
    lease = now + OUTBOX_LEASE_MS
    con = st.con
    row = con.execute("UPDATE pay_notify_outbox SET lease_until = ?, attempts = attempts + 1,"
                      " target_thread = CASE WHEN target_chat IS NULL THEN ? ELSE target_thread END,"
                      " target_chat = COALESCE(target_chat, ?)"
                      " WHERE dedup_key = ? AND expires_at > ? AND next_at <= ? AND lease_until <= ?"
                      " AND attempts < ? AND (target_chat IS NULL OR (target_chat = ? AND target_thread IS ?))"
                      " RETURNING message, attempts, expires_at",
                      (lease, thread, chat, key, now, now, now, OUTBOX_MAX_ATTEMPTS, chat, thread)).fetchone()
    if row is None:
        return False
    message, tries, expires = row
    try:
        await asyncio.wait_for(pay_log.send(message), SEND_TIMEOUT_S)
    except asyncio.CancelledError:
        # После перезапуска другой процесс сможет продолжить после истечения аренды.
        raise
    except Exception as exc:  # noqa: BLE001
        attempt_at = max(now, now_ms())
        delay = min(60_000 * (2 ** (tries - 1)), 4 * HOUR_MS)
        if tries >= OUTBOX_MAX_ATTEMPTS or attempt_at + delay >= expires:
            _finish(con, key, lease, attempt_at)
            log.warning("уведомление об оплате не ушло в группу оплат, повторы исчерпаны (%s)", type(exc).__name__)
        else:
            con.execute("UPDATE pay_notify_outbox SET attempts = ?, next_at = ?, lease_until = 0"
                        " WHERE dedup_key = ? AND lease_until = ?", (tries, attempt_at + delay, key, lease))
            log.warning("уведомление об оплате не ушло в группу оплат, повтор запланирован (%s)", type(exc).__name__)
        return False
    return _finish(con, key, lease, max(now, now_ms()))


async def retry_pending(st, *, now: int | None = None) -> int:
    """Ограниченный проход, не зависит от Platega и не меняет финансовые записи."""
    fixed_now = now
    now = now_ms() if now is None else now
    con = st.con
    expired = con.execute("SELECT dedup_key, lease_until, expires_at FROM pay_notify_outbox"
                          " WHERE (expires_at <= ? OR attempts >= ?) AND lease_until <= ? LIMIT ?",
                          (now, OUTBOX_MAX_ATTEMPTS, now, OUTBOX_BATCH)).fetchall()
    for key, lease, expires_at in expired:
        if _finish(con, key, lease, now):
            cause = "вышел срок повторов" if expires_at <= now else "исчерпан лимит попыток"
            log.warning("уведомление об ошибке оплаты не доставлено: %s", cause)
    pay_log = getattr(st, "pay_log", None)
    if pay_log is None:
        return 0
    chat, thread = _destination(pay_log)
    due = con.execute("SELECT dedup_key FROM pay_notify_outbox WHERE next_at <= ?"
                      " AND expires_at > ? AND lease_until <= ? AND attempts < ?"
                      " AND (target_chat IS NULL OR (target_chat = ? AND target_thread IS ?))"
                      " ORDER BY next_at, dedup_key LIMIT ?",
                      (now, now, now, OUTBOX_MAX_ATTEMPTS, chat, thread, OUTBOX_BATCH)).fetchall()
    count = 0
    for (key,) in due:
        count += int(await _attempt(st, key, now_ms() if fixed_now is None else fixed_now))
    return count


async def _send(st, key: str, text: str, window_ms: int | None = None, *, durable: bool = False) -> bool:
    """Занять ключ и отправить. Не получилось — ключ освобождается, исключение не выходит наружу."""
    pay_log = getattr(st, "pay_log", None)
    if durable:
        now = now_ms()
        if not _queue(st, key, text, window_ms, now):
            return False
        if pay_log is None:
            log.warning("уведомление об оплате ожидает отправки: группа оплат не настроена")
            return False
        try:
            return await _attempt(st, key, now)
        except sqlite3.Error as exc:
            log.warning("уведомление об ошибке оплаты не отправлено (%s)", type(exc).__name__)
            return False
    if pay_log is None:
        log.warning("уведомление об оплате не отправлено: группа оплат не настроена")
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
        log.warning("уведомление об оплате не ушло в группу оплат: %s", type(e).__name__)
        return False


# ---- текст ----

def _when(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, tz=MSK).strftime("%d.%m.%Y %H:%M МСК")


def _group_order_text(order: payments.Order, what: str, now: int | None = None) -> str:
    """Общий журнал: только безопасный идентификатор заказа и фиксированные поля."""
    test = order.plan == payments.TEST_TOPUP_PLAN
    label = "Тестовое пополнение" if test else "Оплата"
    method = METHOD_NAMES.get(order.method, "способ не выбран" if order.method is None else "Platega")
    lines = [f"{label}: заказ {order.id[-8:]}, {order.amount} ₽, {method} — {what}"]
    if order.plan in subs.PLANS:
        lines.append(f"Тариф: {subs.PLANS[order.plan][0]}, {order.months} мес.")
    lines.append(f"Время: {_when(now or now_ms())}")
    return "\n".join(lines)


# ---- события ----

_PROVIDER_STATUS = frozenset({"PENDING", "CONFIRMED", "CANCELED", "FAILED", "EXPIRED", "CHARGEBACKED",
                              "REFUNDED", "DISPUTED", "PARTIALLY_REFUNDED"})
_TECHNICAL = {
    "create_failed": "касса не создала платёж",
    "late_confirmation": "касса подтвердила оплату закрытого заказа; зачисления нет, проверь вручную",
    "attach_conflict": "не удалось привязать ответ кассы к ожидающему заказу; ссылка не выдана",
    "provider_unavailable": "не удалось сверить платёж с кассой",
    "identity_mismatch": "касса не подтвердила привязку транзакции к заказу",
    "method_unverified": "касса не подтвердила способ оплаты СБП",
    "dispute_needs_review": "по спорному заказу касса снова вернула CONFIRMED; проверь решение по спору в кабинете. Повторной выдачи нет",
    "quote_unverified": "касса не подтвердила сумму к оплате до выдачи ссылки; ссылка не выдана",
    "status_unverified": "касса пока не подтвердила заявленный статус",
    "provider_status_unknown": "касса вернула неизвестный статус",
    "callback_auth": "заголовки кассы не подтвердились",
    "refund_declined": "касса отклонила возврат",
    "refund_check_unavailable": "не удалось проверить доступность возврата в кассе",
    "refund_blocked": "касса не подтвердила возможность возврата",
    "refund_result_unknown": "касса не ответила на запрос возврата; сначала проверь статус, не повторяй запрос",
    "mismatch": "расхождение: сумма, валюта или аккаунт не сошлись; зачисления нет",
    "provider_failed": "касса сообщила о сбое платежа",
}


def provider_error(err: BaseException) -> str:
    """Только фиксированные категории и HTTP-код, не тело ответа, URL или текст исключения."""
    if type(err) in (ValueError, TypeError, RuntimeError, TimeoutError):
        return type(err).__name__
    text = str(err) if type(err).__name__ == "PlategaError" else ""
    if text in ("нет связи", "нет связи с Platega"):
        return "нет связи"
    if text == "в ответе нет transactionId или ссылки на оплату":
        return "ответ без идентификатора или ссылки"
    http = re.match(r"^(?:Platega ответила )?([45][0-9]{2})(?:\b|$)", text)
    return f"HTTP {http[1]}" if http else "ошибка кассы"


def payment_logged(order: payments.Order, stage: str, outcome: str, *, data=None) -> str:
    details = data.get("paymentDetails") if isinstance(data, dict) else None
    details = details if isinstance(details, dict) else {}
    test = order.plan == payments.TEST_TOPUP_PLAN
    display = _safe_topup_amount if test else _safe_amount
    actual = f"{display(details.get('amount'))} {_safe_currency(details.get('currency'))}"
    kind = "test_topup" if test else "subscription"
    status = data.get("status") if isinstance(data, dict) else None
    status = status.upper() if type(status) is str and status.upper() in _PROVIDER_STATUS else "—"
    log.log(logging.WARNING if outcome in _TECHNICAL else logging.INFO,
            "payment kind=%s order=%s stage=%s outcome=%s provider_status=%s expected=%s RUB actual=%s",
            kind, order.id[-8:], stage, outcome, status, order.amount, actual)
    return actual


def receipt_logged(order: payments.Order, source: str, receipt: ReceiptFields) -> None:
    """Наблюдение источника, не решение о деньгах. Только после установления привязки."""
    log.info("payment kind=test_topup order=%s receipt_source=%s observed_at_ms=%s nominal=%s %s "
             "amount=%s amount_type=%s currency=%s commission=%s commission_type=%s",
             order.id[-8:], source, now_ms(), _safe_topup_amount(order.amount), _safe_currency(order.currency),
             receipt.amount, receipt.amount_type, receipt.currency, receipt.commission, receipt.commission_type)


def _technical_text(order: payments.Order, outcome: str, actual: str, quote=None) -> str:
    suffix = f"; ожидалось {order.amount} RUB, по сверке кассы {actual}" if outcome == "mismatch" else ""
    if quote and quote["buyer_percent"] and outcome == "mismatch":
        rub, kop = divmod(quote["charge_minor"], 100)
        suffix = (f"; номинал {quote['principal_rub']} RUB, ожидалось к оплате {rub}.{kop:02} RUB, "
                  f"по сверке кассы {actual}")
    return _group_order_text(order, _TECHNICAL[outcome] + suffix)


async def payment_event(st, order: payments.Order, stage: str, outcome: str, *, data=None) -> bool:
    actual = payment_logged(order, stage, outcome, data=data)
    test = order.plan == payments.TEST_TOPUP_PLAN
    quote = payments.quote_for(st.con, order.id)
    if quote and quote["buyer_percent"] and stage in ("callback","poll"):
        details = data.get("paymentDetails") if isinstance(data, dict) else None
        if isinstance(details, dict):
            actual = f"{_safe_topup_amount(details.get('amount'))} {_safe_currency(details.get('currency'))}"
        log.info("payment order=%s nominal_rub=%s expected_payer_minor=%s observed=%s outcome=%s",
                 order.id[-8:], quote["principal_rub"], quote["charge_minor"], actual, outcome)
    if outcome in _TECHNICAL:
        # Долговечен только факт уже зафиксированного расхождения. Временный сбой не должен
        # прийти в группу после того, как касса подтвердила платёж.
        historical = outcome in ("mismatch", "late_confirmation")
        return await _send(st, f"technical:{order.id}:{outcome}", _technical_text(order, outcome, actual, quote),
                           None if historical else ERROR_EVERY_MS, durable=historical)
    if test and outcome in ("paid", "refunded", "chargeback", "disputed", "partial_review", "canceled"):
        words = {"paid": "подтверждено, баланс пополнен", "refunded": "касса подтвердила возврат",
                 "chargeback": "касса подтвердила чарджбек", "disputed": "открыт спор",
                 "partial_review": "частичный возврат, требуется сверка", "canceled": "касса отменила платёж"}
        return await _send(st, f"technical:{order.id}:{outcome}",
                           _group_order_text(order, words[outcome]))
    return False


async def announce(st, order_id: str, outcome: str, key: str | None = None) -> bool:
    """Итог `payments.apply` → сообщение в группу (paid, mismatch, disputed, chargeback, refunded). Остальное молчит.
    `key` — `id + status` Platega (у возвратов `refundId`); без него — заказ + итог. У спора к ключу добавляется
    момент, когда заказ перешёл в спор."""
    what = WHAT.get(outcome)
    if what is None:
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
        return await _send(st, key, _group_order_text(order, what))
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об оплате %s: %s (%s)", order_id[-8:], outcome, type(exc).__name__)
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
            if await _send(st, f"{order.id}:stuck", _group_order_text(order, what, now)):
                sent += 1
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомления о зависших заказах: %s", type(exc).__name__)
    return sent


async def recon_error(st, order: payments.Order, err: BaseException) -> bool:
    """Сверка заказа с Platega не удалась. Не чаще одного сообщения на заказ в час."""
    try:
        # текст ошибки — только у PlategaError (наши фиксированные строки); у остальных исключений — одно имя класса
        reason = provider_error(err)
        what = f"ошибка сверки с Platega: {clean(reason, st)}"
        return await _send(st, f"technical:{order.id}:provider_unavailable",
                           _group_order_text(order, what), ERROR_EVERY_MS)
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об ошибке сверки %s: %s", order.id[-8:], type(exc).__name__)
        return False


async def order_error(st, order: payments.Order, err: BaseException) -> bool:
    """Касса не создала платёж по новому заказу. Одно сообщение в час на одинаковый текст ошибки (не на заказ:
    когда касса лежит, на каждого покупателя поддержку не заваливаем). Не бросает."""
    try:
        reason = provider_error(err)
        reason = clean(reason, st)
        key = "create:" + hashlib.sha1(reason.encode()).hexdigest()[:12]
        if order.plan == payments.TEST_TOPUP_PLAN:
            return await _send(st, f"technical:{order.id}:create_failed",
                               _group_order_text(order, f"касса не создала платёж ({reason})"),
                               ERROR_EVERY_MS)
        return await _send(st, key, _group_order_text(order, f"касса не создала платёж: {reason}"),
                           ERROR_EVERY_MS)
    except Exception as exc:  # noqa: BLE001
        log.warning("уведомление об ошибке создания заказа %s: %s", order.id[-8:], type(exc).__name__)
        return False


async def notify_kassa_error(st, text: str) -> bool:
    """Ошибка диагностики кассы (пункт D): одно сообщение в час на одинаковый текст. Вызывается как
    `await pay_notify.notify_kassa_error(request.app.state, "…")`; не бросает."""
    try:
        text = clean(text, st)
        key = "kassa:" + hashlib.sha1(text.encode()).hexdigest()[:12]
        return await _send(st, key, f"Касса Platega: {text}\nВремя: {_when(now_ms())}", ERROR_EVERY_MS)
    except Exception:  # noqa: BLE001
        log.warning("уведомление об ошибке кассы", exc_info=True)
        return False

