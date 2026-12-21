"""Страница «Оплаты» в админке: список заказов, карточка, «Требует внимания», действия владельца.

Деньги здесь не двигаются отдельным путём: и «Сверить сейчас», и «Зачесть вручную», и «Закрыть как неудачный» идут через
`payments.apply` (он идемпотентен: повторное нажатие второй раз ничего не выдаёт). Почты покупателя в базе нет
(в Platega уходит вычисленный идентификатор), поэтому её не показываем. Каждое действие — в журнал `admin_audit`."""
from __future__ import annotations

import csv
import io
import re
import sqlite3
from datetime import datetime, timedelta

from .. import pay_notify, payments, topup_check
from ..db import kv_get, now_ms, tx
from ..events import tz
from ..platega import PlategaError
from . import prefs, users

PAGE = 100
ATTENTION_SHOWN = 50
REASON_MAX = 300

STATUS_NAMES = {
    "created": "Создан", "pending": "Ждёт оплаты", "paid": "Оплачен", "canceled": "Отменён", "refunded": "Возврат",
    "test_reviewed": "Сверено без зачисления", "partial_review": "Частичный возврат: сверить сумму", "chargeback": "Чарджбек", "disputed": "Спор", "failed": "Не ушёл в кассу", "mismatch": "Расхождение суммы",
}
METHOD_NAMES = {2: "СБП", 3: "ЕРИП", 11: "Карта", 12: "Международная карта", 13: "Крипта", 14: "SberPay"}
METHOD_ANY = "none"   # способ не выбран при создании — человек выбирал на форме кассы
# из каких статусов «Зачесть вручную» вообще может что-то выдать (остальные `apply` оставит как есть)
CREDITABLE = ("created", "pending", "canceled", "failed")
CLOSABLE = payments.OPEN
ATTENTION_STATUSES = ("mismatch", "disputed", "partial_review", "chargeback")
LIKE_ESCAPE = re.compile(r"([\\%_])")
LEDGER_NAMES = {"referral": "Начисление пригласившему", "referral_back": "Списание начисления", "spend": "Оплата Deep с баланса",
                "topup_test": "Пополнение через СБП", "topup_test_back": "Отмена пополнения",
                "spend_topup": "Оплата Deep внесенными рублями", "reset": "Списание бонусов", "admin_adjust": "Корректировка админом"}
DASH_PERIODS = ("7", "30", "90")   # период дашборда, дней
DASH_DEFAULT = 30
CSV_MAX = 50_000
CSV_HEADER = ("created_at", "order_id", "transaction_id", "user_number", "user_login", "plan", "months", "amount_rub",
              "method", "status", "paid_at")
ADJUST_MAX = 100_000   # одна ручная корректировка баланса, ₽
USER_ORDERS_SHOWN = 50
USER_LEDGER_SHOWN = 50


def _pay():
    """`api.pay` подключаем на месте: `api.deps` тянет `admin.web`, и на уровне модуля выйдет круг."""
    from ..api import pay
    return pay


class PayAdminError(Exception):
    """`code` — ключ сообщения в `MESSAGES` (web.py)."""

    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


# ---- список ----

def _day_ms(value: str, end: bool = False) -> int | None:
    try:
        d = datetime.strptime(value.strip(), "%Y-%m-%d").replace(tzinfo=tz())
    except ValueError:
        return None
    return int(d.timestamp() * 1000) + (86_400_000 if end else 0)


def _like(text: str) -> str:
    return "%" + LIKE_ESCAPE.sub(r"\\\1", text) + "%"


def parse_filters(args) -> dict[str, str]:
    """Фильтры из адреса: только известные значения, остальное — пусто (страница не падает от мусора)."""
    status = args.get("s", "")
    method = args.get("method", "")
    valid_method = method == METHOD_ANY or (method.isdigit() and int(method) in METHOD_NAMES)
    return {"s": status if status in STATUS_NAMES else "", "method": method if valid_method else "",
            "d": args.get("d", "") if args.get("d", "") in DASH_PERIODS else "",
            "since": args.get("since", "").strip() if _day_ms(args.get("since", "")) is not None else "",
            "until": args.get("until", "").strip() if _day_ms(args.get("until", "")) is not None else "",
            "q": args.get("q", "").strip()[:80]}


_REVIEWED = payments.TEST_TOPUP_REVIEWED_SQL.replace("payments.id", "p.id")


def _where(f: dict[str, str]) -> tuple[str, list]:
    cond, args = [], []
    if f["s"] == payments.TEST_TOPUP_REVIEWED:
        cond.append(_REVIEWED)
    elif f["s"]:
        cond.append("p.status = ?")
        args.append(f["s"])
        if f["s"] == "mismatch":
            cond.append(f"NOT {_REVIEWED}")
    if f["method"] == METHOD_ANY:
        cond.append("p.method IS NULL")
    elif f["method"]:
        cond.append("p.method = ?")
        args.append(int(f["method"]))
    if f["since"]:
        cond.append("p.created_at >= ?")
        args.append(_day_ms(f["since"]))
    if f["until"]:
        cond.append("p.created_at < ?")
        args.append(_day_ms(f["until"], end=True))
    q = f["q"]
    if q:
        like = _like(q.lstrip("@#"))
        parts = ["p.id LIKE ? ESCAPE '\\'", "p.provider_id LIKE ? ESCAPE '\\'", "u.username LIKE ? ESCAPE '\\'",
                 "u.login LIKE ? ESCAPE '\\'", "p.user_id = ?"]
        args += [like, like, like, like, q]
        if q.startswith("#") and q[1:].isdigit():
            parts.append("u.number = ?")
            args.append(int(q[1:]))
        cond.append("(" + " OR ".join(parts) + ")")
    return ("WHERE " + " AND ".join(cond)) if cond else "", args


def listing(con: sqlite3.Connection, f: dict[str, str], page: int) -> tuple[list[dict], int]:
    """Заказы страницей по 100, новые сверху. → (строки, всего под фильтр)."""
    where, args = _where(f)
    join = "FROM payments p LEFT JOIN users u ON u.id = p.user_id"
    total = con.execute(f"SELECT COUNT(*) {join} {where}", args).fetchone()[0]
    rows = con.execute(
        f"SELECT p.*, {_REVIEWED} AS reviewed, u.login AS user_login, u.username AS user_username, u.number AS user_number {join} {where}"
        " ORDER BY p.created_at DESC, p.id LIMIT ? OFFSET ?", args + [PAGE, (max(page, 1) - 1) * PAGE]).fetchall()
    return [dict(r) | ({"status": payments.TEST_TOPUP_REVIEWED} if r["reviewed"] else {}) for r in rows], total


# ---- «Требует внимания» ----

def _stamp(raw: str | None) -> tuple[int | None, int | None]:
    """kv-метка «мс» или «мс:код» → (время, код ответа)."""
    if not raw:
        return None, None
    at, _, code = raw.partition(":")
    return (int(at) if at.isdigit() else None), (int(code) if code.isdigit() else None)


def attention(con: sqlite3.Connection, now: int | None = None) -> dict:
    """`pending` дольше часа, расхождение суммы, спор, чарджбек + метки последней сверки и колбэка."""
    now = now or now_ms()
    marks = ",".join("?" * len(ATTENTION_STATUSES))
    cond = f"((p.status = 'pending' AND p.created_at < ?) OR p.status IN ({marks})) AND NOT {_REVIEWED}"
    args = [now - payments.HOUR_MS, *ATTENTION_STATUSES]
    base = f"FROM payments p LEFT JOIN users u ON u.id = p.user_id WHERE {cond}"
    total = con.execute(f"SELECT COUNT(*) {base}", args).fetchone()[0]
    rows = con.execute(f"SELECT p.*, u.login AS user_login, u.username AS user_username {base}"
                       " ORDER BY p.created_at DESC LIMIT ?", args + [ATTENTION_SHOWN]).fetchall()
    counts = {r[0]: r[1] for r in con.execute(
        "SELECT status, COUNT(*) FROM payments WHERE status IN ('mismatch', 'disputed', 'partial_review', 'chargeback')"
        f" AND NOT {payments.TEST_TOPUP_REVIEWED_SQL} GROUP BY status")}
    stuck = con.execute("SELECT COUNT(*) FROM payments WHERE status = 'pending' AND created_at < ?",
                        (now - payments.HOUR_MS,)).fetchone()[0]
    pay = _pay()
    cb_at, cb_code = _stamp(kv_get(con, pay.LAST_CALLBACK_KEY))
    return {"rows": [dict(r) for r in rows], "total": total, "stuck": stuck,
            "mismatch": counts.get("mismatch", 0), "disputed": counts.get("disputed", 0),
            "partial_review": counts.get("partial_review", 0), "chargeback": counts.get("chargeback", 0),
            "last_check": _stamp(kv_get(con, pay.LAST_CHECK_KEY))[0], "last_callback": cb_at, "last_callback_code": cb_code}


def reason_of(row: dict) -> str:
    if row["status"] == "pending":
        return "Ждёт оплаты дольше часа"
    if row["status"] == "partial_review":
        return "Сверить возврат пополнения с кассой: остаток не доступен к трате"
    if row.get("plan") == payments.TEST_TOPUP_PLAN:
        if row["status"] == "chargeback":
            return "Чарджбек: пополнение отменено"
        if row["status"] == "mismatch":
            return "Пополнение не зачислено. Подробности сверки в заказе"
    return {"mismatch": "Сумма не сошлась или аккаунт удалён: подписку не выдавали",
            "disputed": "Спор: деньги заморожены кассой", "chargeback": "Чарджбек: подписка снята"}.get(row["status"], "")


# ---- карточка ----

def card(con: sqlite3.Connection, order_id: str) -> dict | None:
    r = con.execute("SELECT p.*, u.login AS user_login, u.username AS user_username, u.number AS user_number,"
                    " u.display_name AS user_name FROM payments p LEFT JOIN users u ON u.id = p.user_id WHERE p.id = ?",
                    (order_id,)).fetchone()
    if r is None:
        return None
    o = dict(r)
    steps = [("Создан", o["created_at"]), ("Последняя сверка с кассой", o["checked_at"]), ("Оплачен", o["paid_at"]),
             ("Статус менялся", o["updated_at"])]
    timeline = [(name, at) for name, at in steps if at]
    timeline.sort(key=lambda s: s[1])
    ledger = [dict(x) for x in con.execute(
        "SELECT b.*, u.login AS user_login FROM balance_ledger b LEFT JOIN users u ON u.id = b.user_id"
        " WHERE b.payment_id = ? ORDER BY b.created_at", (order_id,))]
    journal = [dict(x) for x in con.execute(
        "SELECT at, admin, action, detail FROM admin_audit WHERE target = ? AND action LIKE 'pay\\_%' ESCAPE '\\'"
        " ORDER BY at DESC, id DESC LIMIT 50", (order_id,))]
    reviewed = o["plan"] == payments.TEST_TOPUP_PLAN and payments.test_topup_reviewed(con, order_id)
    return {"o": o, "timeline": timeline, "ledger": ledger, "journal": journal,
            "test_reviewed": reviewed,
            "topup_note": topup_check.reason(con, order_id) if o["plan"] == payments.TEST_TOPUP_PLAN and not reviewed else None,
            "can_credit": o["plan"] != payments.TEST_TOPUP_PLAN and o["status"] in CREDITABLE,
            "can_close": o["plan"] != payments.TEST_TOPUP_PLAN and o["status"] in CLOSABLE,
            "can_review_test": payments.can_close_test_topup(con, payments.Order.of(o)),
            "can_check": bool(o["provider_id"]) and not reviewed, "can_refund": o["status"] == "paid" and bool(o["provider_id"])}


# ---- действия владельца ----

def _order(con: sqlite3.Connection, order_id: str) -> payments.Order:
    order = payments.get(con, order_id)
    if order is None:
        raise PayAdminError("pay_no_order")
    return order


def _clean_reason(text: str, required: bool) -> str:
    reason = " ".join((text or "").split())
    if required and not reason:
        raise PayAdminError("pay_need_reason")
    if len(reason) > REASON_MAX:
        raise PayAdminError("pay_reason_long")
    return reason


async def reconcile(st, admin: str, order_id: str) -> str:
    """«Сверить сейчас»: `GET /transaction/{id}` и `payments.apply` — тот же `check_order`, что у сайта и фоновой сверки.
    → ключ сообщения (`pay_out_<исход>`). Если касса не ответила — PayAdminError('pay_no_answer')."""
    pay = _pay()
    order = _order(st.con, order_id)
    if order.plan == payments.TEST_TOPUP_PLAN and payments.test_topup_reviewed(st.con, order.id):
        return "pay_test_reviewed"
    if getattr(st, "platega", None) is None:
        raise PayAdminError("pay_off")
    if not order.provider_id:
        raise PayAdminError("pay_no_provider")
    before = kv_get(st.con, pay.LAST_CHECK_KEY)
    outcome = await pay.check_order(st, order)
    answered = kv_get(st.con, pay.LAST_CHECK_KEY) != before   # метку пишет check_order, когда касса ответила
    after = payments.get(st.con, order_id)
    issue = topup_check.reason_code(st.con, order_id) if order.plan == payments.TEST_TOPUP_PLAN else None
    if order.plan == payments.TEST_TOPUP_PLAN:
        # Глобальную метку мог обновить другой заказ или два ответа могли попасть в одну миллисекунду.
        answered = issue != "provider_unavailable"
    users.audit(st.con, admin, "pay_reconcile", order_id, outcome=outcome if answered else "no_answer",
                before=order.status, after=after.status if after else None)
    if not answered:
        raise PayAdminError("pay_no_answer")
    if order.plan == payments.TEST_TOPUP_PLAN:
        if issue and issue != "amount_mismatch":
            return "pay_topup_check"
        if after and after.status == "mismatch":
            return ("pay_test_reviewed" if payments.test_topup_reviewed(st.con, order.id)
                    else "pay_out_topup_mismatch")
        if outcome in ("paid", "refunded", "chargeback"):
            return "pay_out_topup_" + outcome
    return f"pay_out_{outcome}"


async def credit(st, admin: str, order_id: str, reason_text: str) -> str:
    """«Зачесть вручную»: владелец, причина обязательна. Идёт через `payments.apply` как `CONFIRMED` на сумму заказа
    (перепроверки у кассы тут нет — владелец берёт на себя). Заказ уже оплачен — ничего не выдаём второй раз."""
    reason = _clean_reason(reason_text, required=True)
    con = st.con
    with tx(con):
        order = _order(con, order_id)
        if order.status in payments.PAID:
            raise PayAdminError("pay_already")
        if order.plan == payments.TEST_TOPUP_PLAN or order.status not in CREDITABLE:
            raise PayAdminError("pay_not_creditable")
        if order.user_id is None:
            raise PayAdminError("pay_no_user")
        outcome = payments.apply(con, order_id, "CONFIRMED", order.expected, "RUB")
        if outcome != "paid":
            raise PayAdminError("pay_already" if outcome == "noop" else "pay_not_creditable")
        users.audit(con, admin, "pay_credit", order_id, reason=reason, before=order.status, amount=order.amount,
                    user=order.user_id, manual=True)
    await _pay()._notify(st, order_id, outcome)
    return "pay_credited"


def close_failed(con: sqlite3.Connection, admin: str, order_id: str, reason_text: str) -> str:
    """«Закрыть как неудачный»: `payments.apply` со статусом CANCELED (работает только для created/pending). Если деньги
    всё же придут, позднее подтверждение кассы такой заказ по-прежнему зачтёт, потери платежа нет."""
    reason = _clean_reason(reason_text, required=False)
    with tx(con):
        order = _order(con, order_id)
        if order.status not in CLOSABLE:
            raise PayAdminError("pay_not_closable")
        outcome = payments.apply(con, order_id, "CANCELED", None, None)
        if outcome != "canceled":
            raise PayAdminError("pay_not_closable")
        users.audit(con, admin, "pay_close", order_id, reason=reason or None, before=order.status)
    return "pay_closed"


def close_test_mismatch(con: sqlite3.Connection, admin: str, order_id: str, reason_text: str) -> str:
    reason = _clean_reason(reason_text, required=False)
    if not reason:
        raise PayAdminError("pay_test_need_reason")
    with tx(con):
        order = _order(con, order_id)
        if not payments.can_close_test_topup(con, order):
            raise PayAdminError("pay_test_not_reviewable")
        users.audit(con, admin, payments.TEST_TOPUP_REVIEW_ACTION, order.id, reason=reason, before=order.status)
    return "pay_test_reviewed"


# ---- B4: «Платежи» в карточке пользователя ----

def user_block(con: sqlite3.Connection, user_id: str) -> dict:
    """Заказы пользователя, его баланс и история `balance_ledger` (новые сверху)."""
    orders = [dict(r) for r in con.execute(
        "SELECT id, plan, months, amount, method, status, created_at, paid_at FROM payments WHERE user_id = ?"
        " ORDER BY created_at DESC LIMIT ?", (user_id, USER_ORDERS_SHOWN))]
    orders_total = con.execute("SELECT COUNT(*) FROM payments WHERE user_id = ?", (user_id,)).fetchone()[0]
    ledger = [dict(r) for r in con.execute(
        "SELECT delta, reason, payment_id, created_at FROM balance_ledger WHERE user_id = ?"
        " ORDER BY created_at DESC, id DESC LIMIT ?", (user_id, USER_LEDGER_SHOWN))]
    return {"orders": orders, "orders_total": orders_total, "ledger": ledger,
            "balance": payments.balance(con, user_id)}


def _parse_delta(text: str) -> int:
    """«+500», «-200», «−200» (длинное тире с клавиатуры), «500» → целое число рублей; ноль и мусор — ошибка."""
    raw = (text or "").strip().replace("−", "-").replace(" ", "")
    if not re.fullmatch(r"[+-]?\d{1,7}", raw):
        raise PayAdminError("bal_bad_amount")
    delta = int(raw)
    if delta == 0 or abs(delta) > ADJUST_MAX:
        raise PayAdminError("bal_bad_amount")
    return delta


def adjust_balance(con: sqlite3.Connection, admin: str, user_id: str, amount_text: str, reason_text: str) -> str:
    """Ручная корректировка внутреннего баланса (только владелец, причина обязательна): строка в `balance_ledger` с причиной
    `admin_adjust` без заказа и запись в `admin_audit`. Списывать можно только доступные бонусы, не внесённые деньги.
    При долге после возврата разрешено пополнить бонусы даже на часть долга."""
    delta = _parse_delta(amount_text)
    reason = _clean_reason(reason_text, required=True)
    with tx(con):
        if con.execute("SELECT 1 FROM users WHERE id = ?", (user_id,)).fetchone() is None:
            raise PayAdminError("bal_no_user")
        bonus, paid = payments.wallet_parts(con, user_id)
        before = bonus + paid
        if delta < 0 and -delta > max(0, min(bonus, before)):
            raise PayAdminError("bal_negative")
        con.execute("INSERT INTO balance_ledger (user_id, delta, reason, created_at) VALUES (?,?,'admin_adjust',?)",
                    (user_id, delta, now_ms()))
        users.audit(con, admin, "balance_adjust", user_id, delta=delta, reason=reason, before=before, after=before + delta)
    return "bal_done"


# ---- B5: CSV ----

def export_csv(con: sqlite3.Connection, f: dict[str, str], fmt_at) -> str:
    """Заказы под тот же фильтр, что и список (`_where`), без страниц, новые сверху. Без почты (её в базе нет) и без
    ключей. Разделитель — запятая, как в CSV журнала; ячейки с «=», «+», «-», «@» в начале прячутся апострофом."""
    where, args = _where(f)
    rows = con.execute(
        "SELECT p.id, p.provider_id, p.plan, p.months, p.amount, p.method, p.status, p.created_at, p.paid_at,"
        " u.login AS user_login, u.number AS user_number FROM payments p LEFT JOIN users u ON u.id = p.user_id"
        f" {where} ORDER BY p.created_at DESC, p.id LIMIT ?", args + [CSV_MAX]).fetchall()
    out = io.StringIO()
    w = csv.writer(out)
    w.writerow(CSV_HEADER)
    for r in rows:
        method = METHOD_NAMES.get(r["method"], r["method"]) if r["method"] is not None else "выбор на форме кассы"
        w.writerow([users.csv_cell(fmt_at(r["created_at"])), users.csv_cell(r["id"]), users.csv_cell(r["provider_id"]),
                    users.csv_cell(r["user_number"]), users.csv_cell(r["user_login"]), users.csv_cell(r["plan"]),
                    users.csv_cell(r["months"]), users.csv_cell(r["amount"]), users.csv_cell(method),
                    users.csv_cell(r["status"]), users.csv_cell(fmt_at(r["paid_at"]) if r["paid_at"] else "")])
    return out.getvalue()


# ---- B6: дашборд ----

def dash_days(f: dict[str, str]) -> int:
    return int(f.get("d") or DASH_DEFAULT)


def dashboard(con: sqlite3.Connection, days: int, now: int | None = None) -> dict:
    """Выручка по дням и способам, конверсия «создан → оплачен», средний чек, комиссия и «чистая» выручка за `days`
    последних дней (с местной полуночи, пояс админки). Всё — оценка: ставки кассы берутся из настроек, а не из отчёта кассы.

    Выручка — заказы «Оплачен» и «Спор» (деньги заморожены, но не возвращены), по дню оплаты; возвраты и чарджбеки в неё
    не входят. Конверсия — доля заказов, созданных за период, у которых когда-либо была оплата (`paid_at`)."""
    zone = tz()
    now = now or now_ms()
    today = datetime.fromtimestamp(now / 1000, zone).date()
    first = today - timedelta(days=days - 1)
    start = int(datetime(first.year, first.month, first.day, tzinfo=zone).timestamp() * 1000)
    paid = con.execute(
        "SELECT amount, method, COALESCE(paid_at, created_at) AS at FROM payments"
        " WHERE status IN ('paid', 'disputed') AND COALESCE(paid_at, created_at) >= ? AND plan != ?", (start, payments.TEST_TOPUP_PLAN)).fetchall()
    series = {(first + timedelta(days=i)).isoformat(): 0 for i in range(days)}
    by_method: dict[int | None, list[int]] = {}
    for r in paid:
        day = datetime.fromtimestamp(r["at"] / 1000, zone).date().isoformat()
        if day in series:
            series[day] += r["amount"]
        row = by_method.setdefault(r["method"], [0, 0])
        row[0] += 1
        row[1] += r["amount"]
    created, ever_paid = con.execute(
        "SELECT COUNT(*), COALESCE(SUM(paid_at IS NOT NULL), 0) FROM payments WHERE created_at >= ? AND plan != ?",
        (start, payments.TEST_TOPUP_PLAN)).fetchone()
    rates = prefs.pay_fee_rates(con)
    rows = []
    for method, (count, revenue) in sorted(by_method.items(), key=lambda kv: -kv[1][1]):
        rate = rates.get(method, 0.0)
        fee = round(revenue * rate / 100)
        rows.append({"method": method, "name": METHOD_NAMES.get(method, "Выбор на форме кассы" if method is None else str(method)),
                     "count": count, "revenue": revenue, "rate": rate, "fee": fee, "net": revenue - fee, "unset": rate == 0})
    revenue = sum(r["revenue"] for r in rows)
    count = sum(r["count"] for r in rows)
    fee = sum(r["fee"] for r in rows)
    return {"days": days, "since": first.isoformat(), "series": [{"day": d, "revenue": v} for d, v in series.items()],
            "revenue": revenue, "count": count, "avg": round(revenue / count) if count else 0,
            "created": created, "ever_paid": ever_paid,
            "conversion": round(ever_paid * 100 / created, 1) if created else None,
            "methods": rows, "fee": fee, "net": revenue - fee, "any_unset": any(r["unset"] for r in rows)}


# ---- F: возврат ----

async def refund(st, admin: str, order_id: str, reason_text: str) -> str:
    """Полный возврат (только владелец, причина обязательна): `GET cancel-supported`, потом `POST cancel`.

    Подписку здесь НЕ откатываем. Касса подтверждает возврат колбэком `CHARGEBACKED`; он (или «Сверить сейчас») идёт через
    `payments.apply` → `_revoke`, который срабатывает один раз (дальше заказ уже не «оплачен»). Откатить сразу значило бы
    снять подписку, а вдруг возврат уйдёт на ручную проверку или будет отклонён. Заказ до колбэка остаётся «Оплачен».
    Частичный возврат не делаем."""
    reason = _clean_reason(reason_text, required=True)
    order = _order(st.con, order_id)
    if order.status != "paid":
        raise PayAdminError("pay_not_refundable")
    if not order.provider_id:
        raise PayAdminError("pay_no_provider")
    platega = getattr(st, "platega", None)
    if platega is None:
        raise PayAdminError("pay_off")
    pay_notify.payment_logged(order, "admin_refund", "requested")
    try:
        sup = await platega.cancel_supported(order.provider_id)
    except PlategaError:
        await pay_notify.payment_event(st, order, "admin_refund", "refund_check_unavailable")
        raise PayAdminError("pay_no_answer") from None
    if not isinstance(sup, dict) or sup.get("supported") is not True:
        why = str(sup.get("blockReason") or "")[:60] if isinstance(sup, dict) else "unknown_payment"
        users.audit(st.con, admin, "pay_refund_refused", order_id, reason=reason, block_reason=why or None)
        await pay_notify.payment_event(st, order, "admin_refund", "refund_blocked")
        raise PayAdminError("pay_refund_blocked")
    try:
        res = await platega.cancel(order.provider_id)
    except PlategaError:
        # ответа нет: возврат мог и уйти. Не повторяем сами: «Сверить сейчас» покажет, что у кассы.
        users.audit(st.con, admin, "pay_refund", order_id, reason=reason, outcome="no_answer", amount=order.amount)
        await pay_notify.payment_event(st, order, "admin_refund", "refund_result_unknown")
        raise PayAdminError("pay_refund_unknown") from None
    accepted = res.get("accepted") is True
    users.audit(st.con, admin, "pay_refund", order_id, reason=reason, outcome="accepted" if accepted else "running",
                amount=order.amount, refund_id=str(res.get("refundOperationId") or "")[:64] or None,
                manual=res.get("manualControlRequired") is True)
    pay_notify.payment_logged(order, "admin_refund", "accepted" if accepted else "running")
    return "pay_refund_sent" if accepted else "pay_refund_running"
