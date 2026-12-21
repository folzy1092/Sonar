"""Сайт: вкладка «Покупки» кабинета (WEB_ACCOUNT Э5, API.md «Сайт: веб-сессии»).

Список оплат аккаунта по cookie `sonar_web`: заказы Platega (`payments`) и покупки с внутреннего баланса
(строки `subscriptions` с `source = 'balance'`) — одним потоком, новые первыми, страницами по курсору.
"""
from __future__ import annotations

import re

from fastapi import APIRouter, Depends, Request

from .. import payments, subs
from ..sessions import Session
from .errors import ApiError
from .web import same_origin, web_session

router = APIRouter(prefix="/web", dependencies=[Depends(same_origin)])

DEFAULT_LIMIT = 20
MAX_LIMIT = 50
# Брошенные формы (created, failed, canceled, mismatch) человеку не показываем — это не покупки.
SHOWN_ORDER_STATUSES = ("pending", "paid", "disputed", "refunded", "chargeback")
BALANCE_PREFIX = "b_"
_COST = re.compile(r"(\d+)\s*₽")
_CURSOR = re.compile(r"^(\d{1,15})(?::(.{1,64}))?$")


def _parse_limit(raw: str | None) -> int:
    if raw is None:
        return DEFAULT_LIMIT
    if not raw.isascii() or not raw.isdigit() or not 1 <= int(raw) <= MAX_LIMIT:
        raise ApiError(400, "bad_request", f"limit — число от 1 до {MAX_LIMIT}")
    return int(raw)


def _parse_cursor(raw: str | None) -> tuple[int, str | None] | None:
    """`before` — `"<created_at>:<id>"` (как отдаёт `next_before`) или просто `<created_at>` — строго раньше."""
    if raw is None:
        return None
    m = _CURSOR.match(raw)
    if m is None:
        raise ApiError(400, "bad_request", "before — значение next_before из прошлого ответа")
    return int(m.group(1)), m.group(2)


def _months_of(row) -> int:
    """Месяцы покупки с баланса: по длительности периода. Если период обнулили (снятие подписки), — по цене из заметки."""
    months = round((row["ends_at"] - row["started_at"]) / (subs.MONTH_DAYS * subs.DAY_MS))
    if months >= 1:
        return months
    cost = _cost_of(row)
    for key, (n, _) in payments.PERIODS.items():
        if cost and payments.price(row["plan"], key) == cost:
            return n
    return 1


def _cost_of(row) -> int:
    m = _COST.search(row["note"] or "")
    return int(m.group(1)) if m else 0


def _order_item(r) -> dict:
    return {"id": r["id"], "kind": "order", "plan": r["plan"], "months": r["months"], "amount": r["amount"],
            "currency": r["currency"], "method": payments.METHODS.get(r["method"], "other") if r["method"] is not None else None,
            "status": r["status"], "created_at": r["created_at"], "paid_at": r["paid_at"]}


def _balance_item(r) -> dict:
    # Деньгами это не считается (в строке подписки amount = 0), сумму берём из заметки — сколько списано с баланса.
    return {"id": BALANCE_PREFIX + str(r["id"]), "kind": "balance", "plan": r["plan"], "months": _months_of(r),
            "amount": _cost_of(r), "currency": "RUB", "method": "balance", "status": "paid",
            "created_at": r["created_at"], "paid_at": r["created_at"]}


def _after(cursor: tuple[int, str | None] | None, id_expr: str) -> tuple[str, list]:
    """Условие «строго после курсора» при порядке (created_at, id) по убыванию."""
    if cursor is None:
        return "", []
    at, item_id = cursor
    if item_id is None:
        return " AND created_at < ?", [at]
    return f" AND (created_at < ? OR (created_at = ? AND {id_expr} < ?))", [at, at, item_id]


@router.get("/purchases")
async def purchases(request: Request, before: str | None = None, limit: str | None = None,
                    s: Session = Depends(web_session)):
    """Покупки аккаунта: заказы оплаты и траты баланса, новые первыми.

    Курсор — `"<created_at>:<id>"`: при равных `created_at` порядок задаёт `id`, поэтому страницы не теряют и не
    дублируют строки. Из каждого источника берём `limit + 1` строк, сливаем и режем.
    """
    n = _parse_limit(limit)
    cursor = _parse_cursor(before)
    con = request.app.state.con

    marks = ",".join("?" * len(SHOWN_ORDER_STATUSES))
    cond, args = _after(cursor, "id")
    orders = con.execute(f"SELECT * FROM payments WHERE user_id = ? AND plan != ? AND status IN ({marks}){cond}"
                         " ORDER BY created_at DESC, id DESC LIMIT ?",
                         [s.user_id, payments.TEST_TOPUP_PLAN, *SHOWN_ORDER_STATUSES, *args, n + 1]).fetchall()
    cond, args = _after(cursor, f"('{BALANCE_PREFIX}' || id)")
    # порядок — по строке `b_<id>`, как в курсоре и в сортировке ниже (числом `b_10` шёл бы после `b_9`)
    spent = con.execute(f"SELECT * FROM subscriptions WHERE user_id = ? AND source = 'balance'{cond}"
                        f" ORDER BY created_at DESC, ('{BALANCE_PREFIX}' || id) DESC LIMIT ?",
                        [s.user_id, *args, n + 1]).fetchall()

    items = [_order_item(r) for r in orders] + [_balance_item(r) for r in spent]
    items.sort(key=lambda i: (i["created_at"], i["id"]), reverse=True)
    page, more = items[:n], len(items) > n
    next_before = f"{page[-1]['created_at']}:{page[-1]['id']}" if more else None
    return {"items": page, "next_before": next_before}
