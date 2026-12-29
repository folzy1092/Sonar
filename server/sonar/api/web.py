"""Сайт: веб-сессии (API.md «Сайт: веб-сессии»). Вход и выход на try-sonar.ru, cookie `sonar_web`.

Здесь же зависимости `web_session` (кабинет сайта читает сессию из cookie) и `same_origin` (CSRF по Origin на всех
небезопасных методах роутера). Старые `/api/me/*` и `/api/auth/*` cookie не принимают — только Bearer.
"""
from __future__ import annotations

import logging

from fastapi import APIRouter, Depends, Request, Response
from fastapi.responses import JSONResponse

from .. import bans, pay_notify, payments, profile_look, public_profile, sessions, subs, web_login_codes, web_sessions
from ..accounts import AccountError
from ..admin import prefs
from ..db import now_ms
from ..platega import Payer, PlategaError
from .. import platega_live
from . import pay
from .auth import account_error, body, text_field
from .deps import _reject, banned_error, client_ip
from .errors import ApiError
from .integrations import _created_at

log = logging.getLogger(__name__)
SAFE_METHODS = ("GET", "HEAD", "OPTIONS")


def same_origin(request: Request) -> None:
    """CSRF: POST/PUT/PATCH/DELETE — только со страницы сайта (`Origin`, без него — `Referer`)."""
    if request.method in SAFE_METHODS:
        return
    h = request.headers
    if not web_sessions.origin_ok(request.app.state.settings.site_url, h.get("origin"), h.get("referer")):
        raise ApiError(403, "bad_origin", "Запрос не с сайта Sonar")


def _cookie_token(request: Request) -> str | None:
    return request.cookies.get(web_sessions.COOKIE) or None


def _current(request: Request) -> sessions.Session | None:
    """Веб-сессия из cookie; токен приложения (не `browser`) в cookie не годится."""
    token = _cookie_token(request)
    s = sessions.by_token(request.app.state.con, token) if token else None
    return s if s and s.platform == sessions.WEB_PLATFORM else None


async def web_session(request: Request) -> sessions.Session:
    """Зависимость FastAPI: веб-сессия по cookie `sonar_web`, иначе 401 (заблокирован — 403)."""
    con = request.app.state.con
    s = _current(request)
    if s is None:
        raise _reject(con, _cookie_token(request))
    sessions.seen(con, s)
    return s


router = APIRouter(prefix="/web", dependencies=[Depends(same_origin)])


def _signed_in(request: Request, user_id: str, token: str, extra: dict | None = None) -> JSONResponse:
    """Ответ «вошёл»: пользователь в теле, токен — только в cookie."""
    st = request.app.state
    user = st.accounts.by_id(user_id)
    response = JSONResponse({**(extra or {}), "user": sessions.user_json(st.con, user)})
    web_sessions.set_cookie(response, token)
    web_sessions.set_who(response, user.username)
    return response


@router.post("/login")
async def login(request: Request):
    st = request.app.state
    data = await body(request)
    login_, password = text_field(data, "login", 64), text_field(data, "password")
    try:
        user = await st.accounts.verify(login_, password, ip=client_ip(request))
    except AccountError as err:
        raise account_error(err) from None
    old = _current(request)
    if old is not None:        # прежний вход этого браузера закрываем, как в bot_login: сессии не копятся
        sessions.drop(st.con, old.id)
    token = web_sessions.create(st.con, user.id, request.headers.get("user-agent"))
    return _signed_in(request, user.id, token)


TG_SECRET_KEY = "secret_sha256"   # ключ в `for_json` запроса входа: sha256 секрета из cookie `sonar_tg_login`
CODE_INVALID = "Ссылка устарела — открой профиль в боте ещё раз"
CODE_MAX = 128


@router.post("/bot-login")
async def bot_login(request: Request):
    """Вход по одноразовому коду из бота («Профиль» → «Открыть кабинет»). Код сгорает при любом исходе проверки."""
    st = request.app.state
    data = await body(request)
    code = data.get("code")
    grant = web_login_codes.consume(st.con, code) if isinstance(code, str) and 0 < len(code) <= CODE_MAX else None
    if grant is None:
        raise ApiError(400, "code_invalid", CODE_INVALID)
    bans.expire(st.con)
    row = st.con.execute("SELECT tg_id, banned, ban_reason, ban_until, banned_at FROM users WHERE id = ?",
                         (grant.user_id,)).fetchone()
    if row is None or row["tg_id"] != grant.tg_id:       # аккаунта нет или Telegram с тех пор отвязали / сменили
        raise ApiError(400, "code_invalid", CODE_INVALID)
    if row["banned"]:
        # Код выдан тому, кто управляет привязанным Telegram, — о блокировке сказать можно, как после верного пароля.
        raise banned_error(bans.Ban(row["ban_reason"], row["ban_until"], row["banned_at"]))
    old = _current(request)
    if old is not None:        # в браузере уже чей-то вход (в том числе другого аккаунта) — закрываем и входим заново
        sessions.drop(st.con, old.id)
    token = web_sessions.create(st.con, grant.user_id, request.headers.get("user-agent"))
    # username — отдельным полем: сайт покажет «Ты вошёл как @ник»
    return _signed_in(request, grant.user_id, token, {"username": st.accounts.by_id(grant.user_id).username})


@router.post("/logout", status_code=204)
async def logout(request: Request):
    """Выход: сессия гасится, cookie стирается. Без сессии — тоже 204: выйти из уже вышедшего не ошибка."""
    s = _current(request)
    if s is not None:
        sessions.drop(request.app.state.con, s.id)
    response = Response(status_code=204)
    web_sessions.clear_cookie(response)
    return response


@router.get("/me")
async def me(request: Request, response: Response, s: sessions.Session = Depends(web_session)):
    st = request.app.state
    user = st.accounts.by_id(s.user_id)
    web_sessions.set_who(response, user.username)   # ник мог смениться — cookie для шапки перевыставляем
    return {"user": sessions.user_json(st.con, user), "device_id": s.device_id}


# ---- кабинет: рефералка (WEB_ACCOUNT Э12) ----

@router.get("/referral")
async def referral(request: Request, s: sessions.Session = Depends(web_session)):
    """Приглашения: код и ссылка на сайт, сколько приглашено, сколько из них платили, баланс (как в боте)."""
    st = request.app.state
    user = _account(request, s)
    code = user.referral_code
    if not code:        # у старых аккаунтов кода может не быть — выдаём тем же генератором, что при регистрации
        code = st.accounts._new_ref_code()
        st.con.execute("UPDATE users SET referral_code = ? WHERE id = ?", (code, user.id))
    marks = ",".join("?" * len(payments.PAID))
    paid = st.con.execute(
        f"SELECT COUNT(*) FROM users u WHERE u.referred_by = ? AND EXISTS "
        f"(SELECT 1 FROM payments p WHERE p.user_id = u.id AND p.plan != ? AND p.status IN ({marks}))",
        (user.id, payments.TEST_TOPUP_PLAN, *payments.PAID)).fetchone()[0]
    return {"code": code, "link": f"{st.settings.site_url.rstrip('/')}/?ref={code}",
            "invited": st.accounts.referral_count(user), "paid": paid, "balance": payments.balance(st.con, user.id)}


# ---- кабинет: вкладка «Профиль» ----

def _account(request: Request, s: sessions.Session):
    user = request.app.state.accounts.by_id(s.user_id)
    if user is None:
        raise ApiError(401, "unauthorized", "Нет или неверная сессия")
    return user


def _api_key(request: Request, user) -> dict | None:
    """Ключ API аккаунта (тот же, что в боте и приложениях) и когда выпущен; `None` — ключа нет."""
    key = request.app.state.accounts.token(user)
    if key is None:
        return None
    return {"key": key, "created_at": _created_at(request, user.id)}


def _seats(con, user_id: str) -> dict | None:
    """Места своей подписки: `{used, total}` — сколько отдано (действуют сейчас) и сколько раздаёт тариф. `None` — своей
    подписки нет или тариф мест не даёт (Ping)."""
    own = subs.active(con, user_id)
    total = subs.seats_of(own.plan) if own else 0
    return {"used": len(subs.valid_seats(con, user_id)), "total": total} if total > 0 else None


@router.get("/avatar")
async def own_avatar(request: Request, s: sessions.Session = Depends(web_session)):
    """Картинка вошедшего для шапки сайта. Ник из cookie/UI не служит авторизацией."""
    found = profile_look.image(request.app.state.con, s.user_id, "avatar")
    if found is None:
        raise ApiError(404, "not_found", "Картинки нет", headers={"Cache-Control": "private, no-store"})
    data, mime, _ = found
    return Response(data, media_type=mime,
                    headers={"Cache-Control": "private, no-store", "Vary": "Cookie", "X-Content-Type-Options": "nosniff"})


@router.get("/profile")
async def profile(request: Request, s: sessions.Session = Depends(web_session)):
    """Данные вкладки «Профиль»: пользователь с настоящим адресом аватара, баннер, ключ API и места подписки."""
    st = request.app.state
    user = _account(request, s)
    user_json = sessions.user_json(st.con, user)
    user_json["avatar_url"] = public_profile.avatar_url(st.con, user.id, public_profile.avatar(st.con, user.id))
    banner = profile_look.image_url(user.username, "banner", profile_look.image(st.con, user.id, "banner"))
    return {"user": user_json, "banner_url": banner, "api_key": _api_key(request, user),
            "seats": _seats(st.con, user.id)}


_PRIVATE = {"Cache-Control": "no-store"}


def _test_topup_account(request: Request, s: sessions.Session):
    st = request.app.state
    user = _account(request, s)
    owner = st.settings.owner_tg_id
    if not (st.settings.test_topup_enabled and owner and user.tg_id == owner
            and getattr(st, "platega", None) is not None
            and payments.TEST_TOPUP_METHOD in prefs.pay_methods(st.con, st.settings)
            and prefs.pay_switch_on(st.con)):
        raise ApiError(404, "not_found", "Не найдено", headers=_PRIVATE)
    return user


@router.get("/profile/test-topup")
async def test_topup_status(request: Request, s: sessions.Session = Depends(web_session)):
    """Только владелец видит баланс и единственный проверочный заказ; запрос провайдера не чаще обычной сверки."""
    st = request.app.state
    user = _test_topup_account(request, s)
    payments.expire_unissued_quotes(st.con, now_ms())
    order, can_start = payments.current_test_topup(st.con, user.id)
    if order is not None and order.status == "pending" and order.provider_id:
        # Atomic even across web workers: claim a refresh before the outbound request.
        now = now_ms()
        claimed = st.con.execute(
            "UPDATE payments SET checked_at = ? WHERE id = ? AND status = 'pending'"
            " AND provider_id = ? AND COALESCE(checked_at, 0) < ?",
            (now, order.id, order.provider_id, now - pay.RECHECK_MS),
        ).rowcount
    else:
        claimed = 0
    if claimed:
        await pay.check_order(st, order)
        # За время ожидания кассы доступ мог измениться (отключение теста, выход из сессии, отвязка Telegram).
        current = _current(request)
        if current is None or current.id != s.id:
            raise ApiError(401, "unauthorized", "Нет или неверная сессия", headers=_PRIVATE)
        _test_topup_account(request, current)
        order, can_start = payments.current_test_topup(st.con, user.id)
    return JSONResponse({"enabled": True, "balance": payments.balance(st.con, user.id),
                         "order_id": order.id if order else None, "amount": order.amount if order else None,
                         "status": (payments.TEST_TOPUP_REVIEWED if can_start else order.status) if order else None,
                         "can_start": can_start},
                        headers=_PRIVATE)


@router.post("/profile/test-topup")
async def start_test_topup(request: Request, s: sessions.Session = Depends(web_session)):
    """Владелец выбирает только номинал. Получатель и способ оплаты определяются сервером."""
    st = request.app.state
    user = _test_topup_account(request, s)
    data = await body(request) if (await request.body()).strip() else {}
    if set(data) - {"amount"}:
        raise ApiError(400, "bad_test_fields", "Для пополнения можно выбрать только сумму", headers=_PRIVATE)
    current = _current(request)
    if current is None or current.id != s.id:
        raise ApiError(401, "unauthorized", "Нет или неверная сессия", headers=_PRIVATE)
    user = _test_topup_account(request, current)
    await platega_live.refresh_checkout(st)
    current = _current(request)
    if current is None or current.id != s.id:
        raise ApiError(401, "unauthorized", "Нет или неверная сессия", headers=_PRIVATE)
    user = _test_topup_account(request, current)
    platega = pay._platega(request)
    try:
        order = payments.create_test_topup(st.con, user.id, data.get("amount", payments.TEST_TOPUP_RUB),
                                           sbp_fee=st.settings.platega_sbp_buyer_fee_percent)
    except payments.PayError as exc:
        log.warning("payment kind=test_topup stage=checkout outcome=%s", exc.code)
        raise ApiError(exc.status, exc.code, exc.message, headers=_PRIVATE) from None
    platega_live.bind(st, order, platega)
    pay_notify.payment_logged(order, "checkout", "created")
    back = st.settings.site_url.rstrip("/") + "/account/"
    try:
        created = await platega.create(
            order_id=order.id, amount=order.amount, method=order.method,
            description=f"Sonar · проверочное пополнение баланса {order.amount} ₽",
            return_url=back, failed_url=back, observe_receipt=True,
            payer=Payer(user.id, user.number, user.username, client_ip(request), user.tg_id))
    except PlategaError as err:
        payments.fail(st.con, order.id)
        pay_notify.payment_logged(order, "checkout", "create_failed")
        await pay_notify.order_error(st, order, err)
        raise ApiError(502, "provider_error", "Платёжный сервис не ответил", headers=_PRIVATE) from None
    if not payments.attach(st.con, order.id, created.transaction_id):
        await pay_notify.payment_event(st, order, "checkout", "attach_conflict")
        raise ApiError(409, "pay_test_attach_conflict", "Ссылка не выдана. Проверь существующий заказ.",
                       headers=_PRIVATE)
    await pay.verify_checkout_quote(st, order, created.transaction_id, platega)
    pay_notify.receipt_logged(order, "create", created.receipt)
    pay_notify.payment_logged(order, "checkout", "pending")
    return JSONResponse({"url": created.url, "amount": order.amount}, headers=_PRIVATE)


@router.post("/api-key")
async def new_api_key(request: Request, s: sessions.Session = Depends(web_session)):
    """Выпустить ключ API; если ключ уже был — заменить (старый перестаёт работать)."""
    user = _account(request, s)
    key = request.app.state.accounts.new_token(user)
    return {"key": key, "created_at": _created_at(request, user.id)}


@router.delete("/api-key", status_code=204)
async def drop_api_key(request: Request, s: sessions.Session = Depends(web_session)):
    request.app.state.accounts.revoke_token(_account(request, s))
    return Response(status_code=204)


# ---- Telegram: одноразовая ссылка из бота (тот же поток, что `POST /auth/telegram/start`, purpose = login) ----

@router.post("/telegram/start")
async def telegram_start(request: Request):
    """Начать вход. Секрет опроса — в cookie этого браузера (в ссылке бота его нет), в базе — только sha256."""
    st = request.app.state
    sessions.purge(st.con)
    secret, secret_hash = web_sessions.new_tg_secret()
    dev = web_sessions.new_device(request.headers.get("user-agent"))
    code, link = sessions.new_link(st.con, "device", {**dev.__dict__, TG_SECRET_KEY: secret_hash})
    bot_url = f"https://t.me/{st.bot_username}?start=link_{code}"
    response = JSONResponse({"request_id": code, "link": bot_url, "expires_at": link.expires_at})
    web_sessions.set_tg_cookie(response, secret, sessions.LINK_TTL_MS // 1000)
    return response


@router.post("/telegram/poll/{request_id}")
async def telegram_poll(request: Request, request_id: str):
    st = request.app.state
    link = sessions.get_link(st.con, request_id)
    # Чужие запросы (из приложений) здесь не выдают сессию: cookie получает только вход, начатый на сайте, и только
    # тем браузером, у которого есть секрет старта: id из ссылки t.me знает и тот, кому её подсунули.
    if link is None or link.kind != "device" or link.data.get("platform") != sessions.WEB_PLATFORM:
        raise ApiError(404, "not_found", "Запрос не найден")
    if not web_sessions.tg_secret_ok(request.cookies.get(web_sessions.TG_COOKIE), link.data.get(TG_SECRET_KEY)):
        raise ApiError(404, "not_found", "Запрос не найден")
    if link.status not in ("approved", "done"):
        return {"status": link.status}
    token = sessions.claim(st.con, link)   # повтор в пределах CLAIM_GRACE_S отдаёт ту же сессию
    if token is None:
        return {"status": "expired"}
    response = _signed_in(request, link.user_id, token, {"status": "approved"})
    web_sessions.clear_tg_cookie(response)
    return response
