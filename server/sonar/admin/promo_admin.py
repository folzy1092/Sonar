"""Формы владельца. Политика кампаний и расчёт цены находятся только в promotions.py."""
from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import json

from .. import payments, promotions, promo_settlement, subs
from ..db import now_ms
from ..promotions import PromoError, get_campaign, list_campaigns, set_status

STATUSES = {"draft": "Черновик", "active": "Активен", "paused": "На паузе", "archived": "Архив"}
PERIODS = {p: f"{m} мес." for p, (m, _) in payments.PERIODS.items()}
NUMBERS = ("value", "min_total", "min_payable", "total_limit", "per_user_limit")
ARRAYS = ("plans", "periods", "methods", "users")
FIELDS = ("code", "label", "kind", *NUMBERS, "starts_at", "ends_at", *ARRAYS, "first_paid")


def _datetime(raw: str) -> int:
    try:
        value = datetime.strptime(raw, "%Y-%m-%dT%H:%M").replace(tzinfo=timezone.utc)
        return int(value.timestamp() * 1000)
    except (ValueError, OverflowError):
        raise PromoError("bad_dates") from None


def _date_field(value) -> str:
    if not value:
        return ""
    return datetime.fromtimestamp(value / 1000, timezone.utc).strftime("%Y-%m-%dT%H:%M")


def utc_display(value) -> str:
    return _date_field(value).replace("T", " ") or "—"


def form_of(source=None, *, raw=False, clone=False) -> dict:
    """Отображение черновика или копии: код никогда не копируется."""
    if source is None:
        return dict(code="", label="", kind="percent", value="", min_total=1, min_payable=1,
                    total_limit="", per_user_limit=1, starts_at="", ends_at="", plans="", periods="",
                    methods="", users="", first_paid=False)
    if raw:
        return {key: (source.get(key) == "1" if key == "first_paid" else str(source.get(key, ""))[:2000])
                for key in FIELDS}
    out = {k: source[k] for k in FIELDS}
    for key in ARRAYS:
        out[key] = ", ".join(map(str, out[key]))
    for key in ("starts_at", "ends_at"):
        out[key] = _date_field(out[key])
    if clone:
        out["code"] = ""
    return out


def _int(raw):
    raw = str(raw).strip()
    if not raw.isascii() or not raw.isdecimal() or len(raw) > 10:
        raise PromoError("bad_number")
    return int(raw)


def _array(raw):
    if len(raw) > 2000:
        raise PromoError("bad_rules")
    return [v.strip() for v in raw.split(",") if v.strip()]


def create(con, form: dict[str, str], actor: str) -> int:
    fields = {k: form.get(k, "").strip() for k in ("code", "label", "kind")}
    fields.update({k: _int(form.get(k, "")) for k in NUMBERS})
    for key in ("starts_at", "ends_at"):
        fields[key] = _datetime(form.get(key, ""))
    fields.update({k: _array(form.get(k, "")) for k in ARRAYS})
    fields["methods"] = [_int(v) for v in fields["methods"]]
    fields["first_paid"] = form.get("first_paid") == "1"
    # Дополнительные поля HTTP (status, actor, суммы) не принимаются.
    return promotions.create_campaign(con, fields, actor)


def simulate(c: dict, form: dict[str, str], floors: dict[int, int]) -> dict:
    """Только расчёт по правилам цены, без резервов и без фиктивной оплаты/проверки аккаунта."""
    plan, period, method = form.get("plan"), form.get("period"), _int(form.get("method", ""))
    if plan not in subs.PLANS or period not in payments.PERIODS or method not in payments.METHODS:
        raise PromoError("bad_rules")
    if any(c[key] and choice not in c[key] for key, choice in (("plans", plan), ("periods", period), ("methods", method))):
        raise PromoError("bad_rules")
    if method not in floors:
        raise PromoError("unknown_minimum")
    amount = payments.price(plan, period)
    final = promotions.discount(c, amount, floors[method])
    return dict(plan=subs.PLANS[plan][0], period=PERIODS[period], base=amount, discount=amount-final, final=final)


def usage(con, campaign_id: int) -> dict:
    """Только агрегаты: свободные слоты считаются так же, как при quote."""
    now = now_ms()
    result = dict(con.execute("SELECT state, COUNT(*) FROM promo_reservations WHERE campaign_id=? GROUP BY state",
                              (campaign_id,)).fetchall())
    result["counted"] = con.execute(
        "SELECT COUNT(*) FROM promo_reservations WHERE campaign_id=? AND consumes=1 AND state!='released'"
        " AND (state!='reserved' OR expires_at>?)", (campaign_id, now)).fetchone()[0]
    result["expired"] = con.execute(
        "SELECT COUNT(*) FROM promo_reservations WHERE campaign_id=? AND state='reserved' AND expires_at<=?",
        (campaign_id, now)).fetchone()[0]
    return result


def _selector(order_id: str) -> str:
    # Селектор не является полномочием. Доступ всегда проверяется по владельцу и ID кампании.
    return hashlib.sha256(order_id.encode()).hexdigest()[:32]


def review_rows(con, campaign_id: int) -> list[dict]:
    return [dict(row, selector=_selector(row["order_id"]), short_id=row["order_id"][-8:])
            for row in promotions.needs_review(con, campaign_id)]


def _review_target(con, campaign_id: int, selector: str) -> dict:
    row = next((r for r in review_rows(con, campaign_id) if r["selector"] == selector), None)
    if row is None:
        raise PromoError("review_unavailable")
    return row


def _reason(form: dict[str, str]) -> str:
    if form.get("confirm") != "1":
        raise PromoError("no_confirm")
    reason = " ".join(form.get("reason", "").split())
    if not reason or len(reason) > 200:
        raise PromoError("review_reason")
    return reason


def _link_audit(con, campaign_id, order_id, actor, action, reason, outcome=None):
    # Не копируем введенный идентификатор кассы, ответ кассы, ссылку или любые секреты в историю.
    detail = dict(order_id=order_id, reason=reason)
    if outcome is not None:
        detail["outcome"] = outcome
    con.execute("INSERT INTO promo_history(campaign_id,ts,actor,action,detail) VALUES (?,?,?,?,?)",
                (campaign_id, now_ms(), actor, action, json.dumps(detail, ensure_ascii=False)))


async def review_action(st, campaign_id, selector, action, form, actor) -> str:
    reason = _reason(form)
    row = _review_target(st.con, campaign_id, selector)
    order_id = row["order_id"]
    if action == "close":
        if not promotions.close_review(st.con, order_id, actor, reason):
            raise PromoError("review_unavailable")
        return "promo_review_closed"
    if action != "link" or row["has_provider"] or row["order_status"] != "created":
        raise PromoError("review_unavailable")
    provider_id = form.get("provider_id", "").strip()
    if not promo_settlement.valid_reference(provider_id):
        raise PromoError("review_provider")
    _link_audit(st.con, campaign_id, order_id, actor, "link_check", reason)
    outcome = await promo_settlement.reconcile_unknown(st, order_id, provider_id)
    if outcome not in ("pending", "paid", "mismatch", "noop", "canceled", "disputed", "refunded", "chargeback", "partial_review"):
        outcome = "unknown"
    _link_audit(st.con, campaign_id, order_id, actor, "link_result", reason, outcome)
    return "promo_link_" + outcome


def history(con, campaign_id: int) -> list[dict]:
    actions = {"create": "Создан черновик", "active": "Активирован", "paused": "Приостановлен",
               "archived": "Архивирован", "reserved": "Заказ зарезервирован", "used": "Код использован",
               "released": "Резерв освобожден", "review": "Заказ требует сверки", "refunded": "Возврат",
               "review_closed": "Сверка закрыта без выдачи", "link_check": "Запрошена сверка привязки",
               "link_result": "Результат сверки привязки"}
    result = []
    for h in promotions.history(con, campaign_id):
        detail = json.loads(h["detail"])
        details = []
        if "previous" in detail:
            details.append("Раньше: " + STATUSES.get(detail["previous"], actions.get(detail["previous"], "—")))
        if "order_id" in detail:
            details.append("Заказ …" + str(detail["order_id"])[-8:])
        if "amount" in detail:
            details.append(f"Сумма: {detail['amount']} ₽")
        if "reason" in detail:
            details.append("Причина: " + str(detail["reason"]))
        if "outcome" in detail:
            details.append("Результат: " + {"pending": "Ожидает оплаты", "paid": "Подтверждена оплата",
                           "mismatch": "Требует сверки", "noop": "Не изменено", "canceled": "Отменен",
                           "disputed": "Спор", "refunded": "Возврат", "chargeback": "Чарджбек",
                           "partial_review": "Требует сверки возврата"}.get(detail["outcome"], "Проверь состояние"))
        result.append(dict(h, action=actions.get(h["action"], h["action"]), detail=" · ".join(details)))
    return result


def message(exc: PromoError) -> str:
    return {
        "bad_number": "Введи целые положительные числа в денежных полях и лимитах.",
        "duplicate_code": "Такой код уже существует. Выбери новый код.",
        "invalid_fields": "Некорректные условия. Проверь код, дату, выбранные тарифы, лимиты и внутренние ID аккаунтов.",
        "invalid_status": "Такое изменение статуса недопустимо. Архивированную кампанию нельзя вернуть.",
        "promo_unavailable": "Скидка не проходит ограничения минимальной цены или округления.",
        "bad_dates": "Укажи корректные дату и время по UTC.",
        "bad_rules": "Условия или выбранный тариф, срок и способ оплаты не подходят.",
        "no_confirm": "Подтверди изменение статуса кампании.",
        "review_unavailable": "Эта сверка уже завершена или не относится к кампании. Обнови страницу.",
        "review_reason": "Укажи краткую причину сверки, не более 200 символов.",
        "review_provider": "Некорректный идентификатор операции кассы.",
        "unknown_minimum": "Для этого способа оплаты не задан минимальный чек кассы. Промокод недоступен.",
    }.get(exc.code, "Условия не приняты. Проверь код, сроки, лимиты и статус кампании.")
