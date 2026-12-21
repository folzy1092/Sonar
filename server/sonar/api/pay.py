"""Оплата и подписка (API.md «Оплата и Sonar Deep»): заказ с сайта, вебхук Platega, своя подписка, места, баланс.

Оплата живёт только при `PAYMENTS_ENABLED=1` и ключах Platega (`app.state.platega`); без них заказ — 503 `payments_off`,
а `GET /me/subscription`, места и баланс работают (подписку может выдать и админка).
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
from decimal import Decimal, InvalidOperation

from fastapi import APIRouter, BackgroundTasks, Depends, Request
from fastapi.responses import JSONResponse

from .. import friends, pay_notify, payments, subs, topup_check
from ..admin import prefs
from ..db import kv_set, now_ms
from ..friends import FriendError
from ..payments import PayError
from ..platega import Payer, PlategaError
from ..sessions import Session
from .auth import body
from .deps import client_ip, session
from .errors import ApiError

log = logging.getLogger(__name__)
router = APIRouter()

RECHECK_MS = 10_000
LANG_RE = re.compile(r"^[a-z]{2}$")
LAST_CHECK_KEY = "pay:last_check"          # kv: когда Platega последний раз ответила на сверку, мс
LAST_CALLBACK_KEY = "pay:last_callback"    # kv: «мс:код ответа» последнего колбэка
PROBE_HEADER = "x-sonar-probe"             # проверка «Касса» в админке стучится в свой колбэк: метку она не трогает
UNSIGNED_SKIP = ("DISPUTED", "PARTIALLY_REFUNDED")   # из тела колбэка принимаем только с заголовками кассы
NOTIFY = ("paid", "refunded", "chargeback", "disputed", "mismatch")


def _platega(request: Request):
    """Клиент кассы для нового заказа. Нет его (нет флага или ключей в .env) или оплату выключили в админке — `503
    payments_off`. Колбэк и сверка уже созданных заказов этой проверки не проходят: деньги не теряются."""
    st = request.app.state
    p = getattr(st, "platega", None)
    if p is None or not prefs.pay_switch_on(st.con):
        raise ApiError(503, "payments_off", "Оплата пока не подключена")
    return p


def _pay_error(err: PayError) -> ApiError:
    return ApiError(err.status, err.code, err.message)


def _user_by_name(con, username) -> dict:
    if not isinstance(username, str) or not username.strip():
        raise ApiError(400, "bad_request", "username — строка")
    try:
        r = friends.user_by_name(con, username)
    except FriendError:
        raise ApiError(404, "user_not_found", "Такого @username в Sonar нет") from None
    number, tg_id = con.execute("SELECT number, tg_id FROM users WHERE id = ?", (r["id"],)).fetchone()
    return {"id": r["id"], "username": r["username"], "display_name": r["display_name"], "number": number,
            "tg_id": tg_id}


async def _notify(st, order_id: str, outcome: str, key: str | None = None) -> None:
    """В группу поддержки (`pay_notify`, один раз на `key` = `id + status`, у возвратов `refundId`); владельцу в бота —
    оплата, возврат, спор, неверная сумма; оплатившему — ссылка в группу подписчиков. Ни то ни другое на заказ не влияет."""
    order = payments.get(st.con, order_id)
    if order is not None and order.plan == payments.TEST_TOPUP_PLAN:
        return  # владельцу результат виден в профиле; не слать подписочные уведомления
    if outcome != "mismatch":  # ошибка сверки уже отправлена общим обработчиком
        await pay_notify.announce(st, order_id, outcome, key)
    hook = getattr(st, "on_payment", None)
    if hook is None or outcome not in NOTIFY:
        return
    try:
        await hook(order_id, outcome)
    except Exception as exc:  # noqa: BLE001
        log.warning("оплата %s: уведомление не ушло (%s)", order_id[-8:], type(exc).__name__)


async def _notify_sub(st, user_id: str, kind: str, by: str | None = None) -> None:
    """Получателю в бота — Deep выдана с баланса или местом от друга. Идёт фоном после ответа: Telegram не держит запрос."""
    hook = getattr(st, "on_sub_granted", None)
    if hook is None:
        return
    try:
        await hook(user_id, kind, by)
    except Exception:  # noqa: BLE001
        log.exception("выдача Deep (%s) для %s: уведомление не ушло", kind, user_id)


# ---- заказ с сайта ----

def _order_fields(fields: dict) -> str:
    plan, period, method = (fields.get(k) for k in ("plan", "period", "method"))
    plan = plan if type(plan) is str and plan in subs.PLANS else "-"
    period = period if type(period) is str and period in payments.PERIODS else "-"
    method = method if type(method) is int and method in payments.METHODS else "-"
    return f"plan={plan} period={period} method={method}"


@router.post("/pay/orders", status_code=201)
async def create_order(request: Request):
    """Любой отказ — одна строка WARNING в журнал (только известные тариф, срок и способ); в Telegram — только
    отказ кассы (`pay_notify.order_error`), ошибки покупателя туда не идут."""
    fields: dict = {}
    try:
        return await _create_order(request, fields)
    except ApiError as err:
        log.warning("заказ не создан: %s %s %s", err.status, err.code, _order_fields(fields))
        raise
    except Exception as err:
        # трейсбэк печатает сам сервер («Exception in ASGI application»), здесь — только поля заказа
        log.error("заказ не создан: 500 unexpected %s: %s", _order_fields(fields), type(err).__name__)
        raise


async def _create_order(request: Request, fields: dict):
    platega = _platega(request)
    st = request.app.state
    data = await body(request)
    fields.update({k: data.get(k) for k in ("plan", "period", "method")})
    if data.get("agree") is not True:
        raise ApiError(400, "agree_required", "Нужно согласие с условиями Sonar Deep")
    plan, period, method = data.get("plan"), data.get("period"), data.get("method")
    if not isinstance(plan, str) or not isinstance(period, str):
        raise ApiError(400, "bad_plan", "plan и period — строки")
    if not isinstance(method, int) or isinstance(method, bool):
        raise ApiError(400, "bad_method", "Выбери способ оплаты")
    lang = data.get("lang") if isinstance(data.get("lang"), str) and LANG_RE.match(data["lang"]) else "ru"
    user = _user_by_name(st.con, data.get("username"))
    allowed = prefs.pay_methods(st.con, st.settings)     # PLATEGA_METHODS минус отключённые в админке
    if not allowed:
        raise ApiError(503, "payments_off", "Оплата пока не подключена")
    try:
        order = payments.create(st.con, user["id"], plan, period, method, allowed)
    except PayError as err:
        raise _pay_error(err) from None
    pay_notify.payment_logged(order, "checkout", "created")
    back = f"{st.settings.site_url}{'' if lang == 'ru' else '/' + lang}/pay/?order={order.id}"
    name = subs.PLANS[order.plan][0]
    try:
        created = await platega.create(
            order_id=order.id, amount=order.amount, method=order.method, return_url=back, failed_url=back,
            description=f"Sonar Deep {name} · {order.months} мес. · @{user['username']}",
            payer=Payer(user["id"], user["number"], user["username"], client_ip(request), user["tg_id"]))
    except PlategaError as err:
        payments.fail(st.con, order.id)
        pay_notify.payment_logged(order, "checkout", "create_failed")
        # traceback повторяет исходный ответ кассы до очистки, включая цепочку исключений.
        log.error("касса не создала платёж: заказ %s %s: %s", order.id[-8:], _order_fields(fields),
                  pay_notify.provider_error(err))
        await pay_notify.order_error(st, order, err)
        raise ApiError(502, "provider_error", "Платёжный сервис не ответил — попробуй ещё раз через минуту") from None
    payments.attach(st.con, order.id, created.transaction_id)
    pay_notify.payment_logged(order, "checkout", "pending")
    return {"order_id": order.id, "url": created.url, "amount": order.amount}


def _order_json(con, order: payments.Order) -> dict:
    username = con.execute("SELECT username FROM users WHERE id = ?", (order.user_id,)).fetchone()
    deep = subs.effective(con, order.user_id) if order.status == "paid" and order.user_id else None
    return {"id": order.id, "status": order.status, "plan": order.plan, "period": payments.period_of(order.months),
            "amount": order.amount, "username": username[0] if username else None,
            "deep_until": deep.ends_at if deep else None}


async def check_order(st, order: payments.Order) -> str:
    """Вебхук мог потеряться: сверяем заказ с Platega сами (сайт после возврата с формы и фоновая сверка)."""
    if order.plan == payments.TEST_TOPUP_PLAN and payments.test_topup_reviewed(st.con, order.id):
        return "noop"
    payments.touch(st.con, order.id)
    try:
        tx = await st.platega.status(order.provider_id)
    except PlategaError as err:
        if order.plan == payments.TEST_TOPUP_PLAN:
            await _topup_problem(st, order, "poll", "provider_unavailable")
            return "noop"
        pay_notify.payment_logged(order, "poll", "provider_unavailable")
        await pay_notify.recon_error(st, order, err)
        return "noop"
    kv_set(st.con, LAST_CHECK_KEY, str(now_ms()))   # Platega ответила (пусть и «такого нет»): метка для «Оплат» в админке
    if order.plan == payments.TEST_TOPUP_PLAN:
        problem = topup_check.identity(order, tx)
        if problem:
            await _topup_problem(st, order, "poll", problem)
            return "noop"
        return await _check_topup(st, order, tx, tx["status"].upper(), "poll")
    if not tx or tx.get("payload") not in (None, order.id):
        await pay_notify.payment_event(st, order, "poll", "identity_mismatch")
        return "noop"
    return await _check_subscription(st, order, tx, str(tx.get("status", "")).upper(), "poll")


async def _check_subscription(st, order, tx, status, stage, *, signed=None, verified_event=True):
    """Сумму для выдачи Deep берём только из GET. Обе точки входа сверяют один и тот же счёт."""
    callback = stage == "callback"
    problem = None
    if order.buyer_fee_kopecks:
        problem = topup_check.identity(order, tx)
        if problem:
            if verified_event:
                await pay_notify.payment_event(st, order, stage, "identity_mismatch", reason=problem)
            else:
                pay_notify.payment_logged(order, stage, "identity_mismatch", reason=problem)
            return "noop"
        if status == "CONFIRMED":
            if str(tx.get("refundStatus", "")).lower() == "succeeded":
                status = "PARTIALLY_REFUNDED"
            else:
                problem = topup_check.issue(order, tx, signed)
                if problem in topup_check.INCOMPLETE:
                    await pay_notify.payment_event(st, order, stage, problem, data=tx)
                    if callback:
                        raise ApiError(503, "provider_unavailable", "Заказ пока не подтверждён кассой")
                    return "noop"
    details = topup_check.details(tx)
    outcome = payments.apply(st.con, order.id, status, details.get("amount"), details.get("currency"),
                             from_callback=callback, verified_provider=True,
                             confirmation_conflict=problem == "callback_conflict")
    report = _report_outcome(st.con, outcome, status, order)
    if verified_event:
        await pay_notify.payment_event(st, order, stage, report, data=tx, reason=problem)
    else:
        pay_notify.payment_logged(order, stage, report, data=tx, reason=problem)
    refund_id = (signed or {}).get("refundId") or tx.get("refundId")
    await _notify(st, order.id, outcome, str(refund_id or f"{order.provider_id}:{status}"))
    return outcome


RECONCILE_EVERY_S = 300


async def reconcile_loop(st, every_s: float = RECONCILE_EVERY_S) -> None:
    """Раз в 5 минут — заказы, по которым Platega так и не прислала итог (вебхук потерялся, человек закрыл вкладку
    до возврата на сайт): спросить статус самим. Без оплаты (нет ключей) — спит."""
    while True:
        await asyncio.sleep(every_s)
        if getattr(st, "platega", None) is not None:
            for order in payments.stale_pending(st.con):
                try:
                    await check_order(st, order)
                except Exception as err:  # noqa: BLE001
                    log.error("сверка заказа %s: %s", order.id[-8:], type(err).__name__)
                    await pay_notify.recon_error(st, order, err)
            await pay_notify.stuck_orders(st)    # pending дольше часа — по одному сообщению на заказ
        try:
            await pay_notify.retry_pending(st)
        except Exception as err:  # noqa: BLE001 — очередь не должна останавливать платёжную сверку
            log.warning("очередь уведомлений об оплате: %s", type(err).__name__)


@router.get("/pay/orders/{order_id}")
async def get_order(request: Request, order_id: str):
    st = request.app.state
    order = payments.get(st.con, order_id)
    if order is None or order.plan == payments.TEST_TOPUP_PLAN:
        raise ApiError(404, "not_found", "Заказ не найден")
    stale = now_ms() - (order.checked_at or 0) > RECHECK_MS
    if order.status == "pending" and order.provider_id and stale and getattr(st, "platega", None) is not None:
        await check_order(st, order)
        order = payments.get(st.con, order_id)
    return JSONResponse(_order_json(st.con, order), headers={"Cache-Control": "no-store"})


# ---- вебхук Platega ----

async def _hook_json(request: Request) -> dict:
    """Тело вебхука. Пустой POST (так Platega проверяет адрес при сохранении в кабинете), не JSON и не объект —
    `{}`: обработчик отвечает 200 и ничего не делает."""
    try:
        raw = await request.body()
        data = json.loads(raw, parse_float=Decimal) if raw.strip() else {}
    except (ValueError, InvalidOperation):
        return {}
    return data if isinstance(data, dict) else {}


def _verified_status(data: dict, tx: dict) -> str | None:
    """Какой статус применить к заказу. Статусу из тела не верим: за правду берём ответ `GET /transaction/{id}`.
    `None` — Platega ещё не догнала вебхук или не подтверждает его слов, пусть повторит; заказ не трогаем (не повторит —
    подберёт фоновая сверка); `""` — событие ничего не меняет (отклонённый возврат).

    В ответе `GET` по доке бывают только PENDING · CANCELED · CONFIRMED · CHARGEBACKED, а в вебхуке ещё DISPUTED
    и PARTIALLY_REFUNDED: пока `GET` показывает CONFIRMED, спор только отмечаем (деньги заморожены у Platega,
    подписку он не трогает), а частичный возврат принимаем, если `GET` сам видит успешный возврат (`refundStatus`)."""
    hooked = str(data.get("status", "")).upper()
    real = str(tx.get("status", "")).upper()
    if str(data.get("refundStatus", "")).lower() == "declined":
        return ""
    if hooked == real:
        return real
    if real == "CONFIRMED" and hooked == "DISPUTED":
        return "DISPUTED"
    if real == "CONFIRMED" and hooked == "PARTIALLY_REFUNDED" and str(tx.get("refundStatus", "")).lower() == "succeeded":
        return "PARTIALLY_REFUNDED"
    if hooked == "CONFIRMED" and real in ("PENDING", "CANCELED"):
        return None   # колбэк говорит «оплачено», а касса не подтверждает: отмену по такому колбэку не применяем
    if hooked in ("CHARGEBACKED", "PARTIALLY_REFUNDED") and real in ("PENDING", "CONFIRMED"):
        return None
    return real


@router.post("/pay/platega/callback")
async def platega_callback(request: Request):
    """Обёртка: помнит время и код ответа последнего колбэка (метка для «Оплат» в админке), логика — ниже."""
    code = 500
    try:
        resp = await _platega_callback(request)
        code = 200
        return resp
    except ApiError as err:
        code = err.status
        raise
    finally:
        if PROBE_HEADER not in request.headers:
            kv_set(request.app.state.con, LAST_CALLBACK_KEY, f"{now_ms()}:{code}")


async def _topup_problem(st, order, stage, problem, data=None):
    if payments.test_topup_reviewed(st.con, order.id):
        return
    topup_check.remember(st.con, order.id, problem, data)
    await pay_notify.payment_event(st, order, stage, problem, data=data)


async def _check_topup(st, order, tx, status, stage, signed=None):
    """Один путь из вебхука, ручной и фоновой сверки. Только после проверки id и payload."""
    order = payments.get(st.con, order.id)
    if not order or payments.test_topup_reviewed(st.con, order.id):
        return "noop"
    if order.provider_id != tx["id"]:
        await _topup_problem(st, order, stage, "transaction_mismatch")
        return "noop"
    if status == "CONFIRMED" and str(tx.get("refundStatus", "")).lower() == "succeeded":
        status = "PARTIALLY_REFUNDED"
    problem = topup_check.issue(order, tx, signed) if status == "CONFIRMED" else None
    if problem in topup_check.INCOMPLETE:
        # Недостаток доказательств допускает повторный GET, а не второй счёт.
        await _topup_problem(st, order, stage, problem, tx)
        if stage == "callback":
            raise ApiError(503, "provider_unavailable", "Пополнение пока не подтверждено кассой")
        return "noop"
    details = topup_check.details(tx)
    outcome = payments.apply(st.con, order.id, status, details.get("amount"), details.get("currency"),
                             verified_provider=True, confirmation_conflict=problem == "callback_conflict")
    report = _report_outcome(st.con, outcome, status, order)
    if report == "mismatch":
        # Старая блокировка остаётся даже при последующем правильном ответе.
        if not problem:
            if topup_check.reason_code(st.con, order.id) != "callback_conflict":
                topup_check.remember(st.con, order.id, "review_required", tx)
            pay_notify.payment_logged(order, stage, "review_required", data=tx)
            return outcome
        topup_check.remember(st.con, order.id, problem, tx)
    elif report in ("provider_failed", "provider_status_unknown"):
        await _topup_problem(st, order, stage, report, tx)
        return outcome
    elif order.status != "mismatch" or outcome != "noop":
        topup_check.remember(st.con, order.id, None)
    await pay_notify.payment_event(st, order, stage, report, data=tx, reason=problem)
    return outcome


def _report_outcome(con, outcome: str, status: str, order: payments.Order) -> str:
    if outcome != "noop":
        return outcome
    if status.upper() == "CONFIRMED" and order.status == "mismatch":
        if order.plan == payments.TEST_TOPUP_PLAN and payments.test_topup_reviewed(con, order.id):
            return "noop"
        # Повтор из колбэка/ручной сверки может доставить неуспешное уведомление, не меняя зачисление.
        return "mismatch"
    if status.upper() == "FAILED":
        return "provider_failed"
    if status.upper() not in ("PENDING", "CONFIRMED", "CANCELED", "EXPIRED", "REFUNDED",
                              "CHARGEBACKED", "DISPUTED", "PARTIALLY_REFUNDED", "UNVERIFIED_METHOD"):
        return "provider_status_unknown"
    return outcome


async def _platega_callback(request: Request):
    """Platega шлёт статус (CONFIRMED · CANCELED · CHARGEBACKED · PARTIALLY_REFUNDED · DISPUTED); `200` — принято,
    иначе повторит до 3 раз. Пустой POST (проверка адреса в кабинете) и любой запрос без заказа — `200` без действий.
    Заголовки `X-MerchantId` / `X-Secret` — не условие приёма: статус из тела не берём, каждый раз спрашиваем
    `GET /transaction/{id}` своими ключами и применяем через `payments.apply`. Исключение — `DISPUTED` и
    `PARTIALLY_REFUNDED`: в `GET` их нет, поэтому принимаем их только с верными заголовками кассы. Повтор (тот же
    `id + status`, у возвратов `refundId`) ничего не удваивает: заказ уже в нужном состоянии."""
    st = request.app.state
    data = await _hook_json(request)
    tid, payload = data.get("id"), data.get("payload")
    if not isinstance(tid, str) or not tid.strip():
        return {"ok": True}
    platega = getattr(st, "platega", None)
    order = payments.by_provider(st.con, tid)
    if order is None and isinstance(payload, str) and payload:
        order = payments.get(st.con, payload)
    if order is None or (order.provider_id and tid != order.provider_id):
        log.warning("payment stage=callback outcome=order_not_found")
        return {"ok": True}
    test_topup = order.plan == payments.TEST_TOPUP_PLAN
    if test_topup and payments.test_topup_reviewed(st.con, order.id):
        return {"ok": True}
    if platega is None:
        pay_notify.payment_logged(order, "callback", "provider_unavailable")
        raise ApiError(503, "payments_off", "Оплата пока не подключена")
    hooked = str(data.get("status", "")).upper()
    authentic = platega.authentic(request.headers)
    stored_id = order.provider_id == tid
    if hooked in UNSIGNED_SKIP and not authentic:
        # спор и частичный возврат касса в `GET` не показывает (там их нет), поэтому без заголовков кассы им не верим
        pay_notify.payment_logged(order, "callback", "callback_auth")
        return {"ok": True}
    if ("x-merchantid" in request.headers or "x-secret" in request.headers) and not authentic:
        pay_notify.payment_logged(order, "callback", "callback_auth")
    try:
        tx = await platega.status(order.provider_id or tid)
    except PlategaError:
        if test_topup and authentic:
            await _topup_problem(st, order, "callback", "provider_unavailable")
        elif authentic:
            await pay_notify.payment_event(st, order, "callback", "provider_unavailable")
        else:
            pay_notify.payment_logged(order, "callback", "provider_unavailable")
        raise ApiError(503, "provider_unavailable", "Не удалось сверить оплату — повтори позже") from None
    # Один payload из входящего вебхука сам по себе не подтверждает связь с заказом.
    verified_id = bool(tx and tx.get("id") == tid)
    if test_topup:
        problem = topup_check.identity(order, tx)
        if problem:
            if authentic or (stored_id and verified_id):
                await _topup_problem(st, order, "callback", problem)
            else:
                pay_notify.payment_logged(order, "callback", "identity_mismatch")
            if not tx or tx.get("payload") not in (None, "", order.id):
                return {"ok": True}
            raise ApiError(503, "provider_unavailable", "Пополнение пока не подтверждено кассой")
    elif not tx or tx.get("payload") not in (None, "", order.id):
        if authentic or (stored_id and verified_id):
            await pay_notify.payment_event(st, order, "callback", "identity_mismatch")
        else:
            pay_notify.payment_logged(order, "callback", "identity_mismatch")
        return {"ok": True}
    status = _verified_status(data, tx)
    # GET не обязан содержать refundStatus. Подлинный callback + подтверждение исходного заказа
    # достаточны, чтобы ЗАМОРОЗИТЬ спорный остаток (не чтобы зачислить его или списать 10 ₽).
    if (test_topup and hooked == "PARTIALLY_REFUNDED" and authentic
            and str(tx.get("status", "")).upper() == "CONFIRMED" and str(data.get("refundStatus", "")).lower() == "succeeded"):
        status = "PARTIALLY_REFUNDED"
    if status is None:
        # у Platega статус ещё не обновился — пусть повторит; не повторит — подберёт фоновая сверка
        if test_topup and authentic:
            await _topup_problem(st, order, "callback", "status_unverified", tx)
        elif authentic:
            await pay_notify.payment_event(st, order, "callback", "status_unverified", data=tx)
        else:
            pay_notify.payment_logged(order, "callback", "status_unverified", data=tx)
        raise ApiError(503, "provider_unavailable", "Статус ещё не подтверждён — повтори позже")
    if not status:
        if authentic or str(tx.get("refundStatus", "")).lower() == "declined":
            await pay_notify.payment_event(st, order, "callback", "refund_declined", data=tx)
        else:
            pay_notify.payment_logged(order, "callback", "refund_declined", data=tx)
        return {"ok": True}
    if test_topup:
        await _check_topup(st, order, tx, status, "callback", data if authentic else None)
        return {"ok": True}
    verified_event = authentic or (verified_id and (stored_id or tx.get("payload") == order.id))
    await _check_subscription(st, order, tx, status, "callback", signed=data if authentic else None,
                              verified_event=verified_event)
    return {"ok": True}


# ---- своя подписка: GET /me/subscription, места, баланс ----

def _member(con, user_id: str) -> dict | None:
    r = con.execute("SELECT id, username, display_name FROM users WHERE id = ?", (user_id,)).fetchone()
    return friends.member(con, r) if r else None


SEAT_CANDIDATES_MAX = 100


def _seat_candidates(con, owner_id: str, now: int) -> list[dict]:
    """Кому можно отдать место: друзья без Deep (своего или места) и без строки в `sub_seats` (иначе `already` /
    `seat_taken`), не в блокировке; по нику, не больше SEAT_CANDIDATES_MAX."""
    ids = [i for i in friends.friend_ids(con, owner_id) if not friends.either_blocked(con, owner_id, i)]
    skip = subs.deep_ids(con, ids, now)
    if ids:
        q = ",".join("?" * len(ids))
        skip |= {r[0] for r in con.execute(f"SELECT member_id FROM sub_seats WHERE member_id IN ({q})", ids)}
    rows = []
    for i in ids:
        if i not in skip:
            r = con.execute("SELECT id, username, display_name FROM users WHERE id = ?", (i,)).fetchone()
            if r:
                rows.append(r)
    rows.sort(key=lambda r: r["username"])
    return [friends.member(con, r) for r in rows[:SEAT_CANDIDATES_MAX]]


def subscription_json(request: Request, user_id: str) -> dict:
    con = request.app.state.con
    now = now_ms()
    deep = subs.effective(con, user_id, now)
    own = subs.active(con, user_id, now)
    seats = None
    if own is not None:
        valid = subs.valid_seats(con, user_id, now)
        members = [(m, _member(con, m)) for m in subs.seat_members(con, user_id)]
        total = subs.seats_of(own.plan)
        seats = {"total": total,
                 "members": [{**info, "active": m in valid} for m, info in members if info],
                 "candidates": _seat_candidates(con, user_id, now) if len(members) < total else []}
    return {"deep": deep is not None, "plan": deep.plan if deep else None, "ends_at": deep.ends_at if deep else None,
            "via": deep.via if deep else None, "owner": _member(con, deep.owner_id) if deep and deep.owner_id else None,
            "seats": seats, "balance": payments.balance(con, user_id),
            "payments_enabled": prefs.pay_available(request.app.state)}


@router.get("/me/subscription")
async def my_subscription(request: Request, s: Session = Depends(session)):
    return subscription_json(request, s.user_id)


SEAT_ERRORS = {
    "no_subscription": (403, "Места раздаёт тот, у кого своя подписка Echo, Pod или Fleet"),
    "self": (400, "Себе место не нужно — подписка и так твоя"),
    "not_friends": (403, "Место можно отдать только другу"),
    "already": (409, "У этого человека уже есть твоё место"),
    "seat_taken": (409, "У этого человека уже есть место в чужой подписке"),
    "no_free_seats": (409, "Свободных мест нет — освободи одно или возьми тариф больше"),
}


@router.post("/me/subscription/seats")
async def add_seat(request: Request, tasks: BackgroundTasks, s: Session = Depends(session)):
    con = request.app.state.con
    member = _user_by_name(con, (await body(request)).get("username"))
    try:
        subs.add_seat(con, s.user_id, member["id"])
    except subs.SubError as err:
        status, message = SEAT_ERRORS.get(err.code, (400, "Не получилось"))
        raise ApiError(status, err.code, message) from None
    owner = con.execute("SELECT username FROM users WHERE id = ?", (s.user_id,)).fetchone()
    tasks.add_task(_notify_sub, request.app.state, member["id"], "seat", owner["username"] if owner else None)
    return subscription_json(request, s.user_id)


@router.delete("/me/subscription/seats/{username}")
async def remove_seat(request: Request, username: str, s: Session = Depends(session)):
    """Владелец забирает место; свой же ник — уйти с чужого места."""
    con = request.app.state.con
    other = _user_by_name(con, username)
    if other["id"] == s.user_id:
        row = con.execute("SELECT owner_id FROM sub_seats WHERE member_id = ?", (s.user_id,)).fetchone()
        done = row is not None and subs.remove_seat(con, row[0], s.user_id)
    else:
        done = subs.remove_seat(con, s.user_id, other["id"])
    if not done:
        raise ApiError(404, "not_found", "Такого места нет")
    return subscription_json(request, s.user_id)


@router.post("/me/subscription/balance")
async def pay_with_balance(request: Request, tasks: BackgroundTasks, s: Session = Depends(session)):
    """Оплатить Deep с внутреннего баланса целиком (доступные бонусы и внесенные рубли)."""
    data = await body(request)
    plan, period = data.get("plan"), data.get("period")
    if not isinstance(plan, str) or not isinstance(period, str):
        raise ApiError(400, "bad_plan", "plan и period — строки")
    try:
        payments.pay_from_balance(request.app.state.con, s.user_id, plan, period)
    except PayError as err:
        raise _pay_error(err) from None
    tasks.add_task(_notify_sub, request.app.state, s.user_id, "balance")
    return subscription_json(request, s.user_id)
