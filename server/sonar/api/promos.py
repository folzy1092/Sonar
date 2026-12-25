"""Owner-configured discount campaigns, exclusively for the current web account."""
from __future__ import annotations

from uuid import UUID

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from .. import pay_notify, payments, promotions, subs
from ..admin import prefs
from ..db import now_ms, tx
from ..platega import Payer, PlategaError
from .. import platega_live
from ..sessions import Session
from . import pay
from .auth import body
from .deps import client_ip
from .errors import ApiError
from .web import same_origin, web_session

router = APIRouter(prefix="/web/pay/promo", dependencies=[Depends(same_origin)])


def _reject(code='promo_unavailable', status=400):
    messages = {'promo_price_changed': 'Цена изменилась. Рассчитай скидку еще раз.',
                'promo_pending': 'Для этого заказа уже запрошена оплата. Не оплачивай его повторно.',
                'promo_unavailable': 'Промокод недоступен для этой покупки.'}
    return ApiError(status, code, messages[code])


def _inputs(st, data, s):
    settings = st.settings
    method, plan, period = (data.get(k) for k in ('method', 'plan', 'period'))
    if (not settings.promotions_enabled or not prefs.pay_available(st) or type(method) is not int
            or method not in prefs.pay_methods(st.con, settings) or method not in settings.promo_method_minimums
            or not isinstance(plan, str) or plan not in subs.PLANS
            or not isinstance(period, str) or period not in payments.PERIODS):
        raise _reject()
    if method == payments.TEST_TOPUP_METHOD and settings.platega_sbp_buyer_fee_percent != '0':
        # The discounted checkout has its own reservation/settlement contract, not a quoted split invoice.
        raise ApiError(503, 'promo_fee_unavailable', 'Промокод с этим способом оплаты пока недоступен')
    user = st.con.execute('SELECT id, username, number, tg_id FROM users WHERE id=? AND banned=0',
                          (s.user_id,)).fetchone()
    username, code = data.get('username'), data.get('promo_code')
    if (not user or not isinstance(username, str) or username.strip().lstrip('@').casefold() != user['username'].casefold()
            or not isinstance(code, str) or not 1 <= len(code) <= 64):
        raise _reject()
    try:
        code = promotions.normalize_code(code)
    except promotions.PromoError:
        raise _reject() from None
    return user, code, plan, period, method


def _quote(st, user, code, plan, period, method):
    try:
        payments._check_not_lower(st.con, user['id'], plan, now_ms())
        return promotions.quote(st.con, code, user['id'], plan, period, method, payments.price(plan, period),
                                st.settings.promo_method_minimums[method])
    except promotions.PromoError as exc:
        raise _reject('promo_pending', 409) if exc.code == 'promo_pending' else _reject() from None
    except payments.PayError as exc:
        raise pay._pay_error(exc) from None


def _public(q):
    return {k: q[k] for k in ('list_amount','amount','discount','currency')}


def _back(st, order_id, lang):
    lang = lang if isinstance(lang, str) and pay.LANG_RE.fullmatch(lang) else 'ru'
    return f"{st.settings.site_url}{'' if lang == 'ru' else '/' + lang}/pay/?order={order_id}"


def _response(data, status=200):
    return JSONResponse(data, status_code=status, headers={'Cache-Control': 'private, no-store'})


async def _form(request, original):
    data = await body(request)
    # Revocation/logout while the request body was being received must take effect.
    s = await web_session(request)
    if (s.id, s.user_id) != (original.id, original.user_id):
        raise ApiError(401, 'session_changed', 'Войди еще раз')
    return data, s


@router.post('/quote')
async def quote(request: Request, s: Session = Depends(web_session)):
    data, s = await _form(request, s)
    st = request.app.state
    user, code, plan, period, method = _inputs(st, data, s)
    # The user may return to the page after the checkout response was lost, with a new in-memory attempt ID.
    row = st.con.execute("SELECT r.list_amount,r.amount,r.discount,r.request_id,r.checkout_url,p.status"
        " FROM promo_reservations r JOIN payments p ON p.id=r.order_id JOIN promo_campaigns c ON c.id=r.campaign_id"
        " WHERE r.user_id=? AND c.code=? AND p.plan=? AND p.months=? AND p.method=? AND r.state='reserved'"
        " AND r.expires_at>? LIMIT 1", (s.user_id,code,plan,payments.PERIODS[period][0],method,now_ms())).fetchone()
    if row:
        if row['status'] != 'pending' or not row['checkout_url']:
            raise _reject('promo_pending', 409)
        return _response({**{k: row[k] for k in ('list_amount','amount','discount','request_id')},'currency':'RUB'})
    return _response(_public(_quote(st, user, code, plan, period, method)))


@router.post('/orders')
async def order(request: Request, s: Session = Depends(web_session)):
    data, s = await _form(request, s)
    if data.get('agree') is not True:
        raise ApiError(400, 'agree_required', 'Нужно согласие с условиями Sonar Deep')
    try:
        request_id = str(UUID(data['request_id']))
    except (KeyError, ValueError, TypeError, AttributeError):
        raise ApiError(400, 'bad_request', 'Нужен номер попытки оплаты') from None
    st = request.app.state
    user, code, plan, period, method = _inputs(st, data, s)
    expected = data.get('expected_amount')
    if type(expected) is not int:
        raise _reject('promo_price_changed', 409)
    await platega_live.refresh_checkout(st)
    # The provider probe may await; revalidate account and current settings before reserving.
    current = await web_session(request)
    if (current.id, current.user_id) != (s.id, s.user_id):
        raise ApiError(401, 'session_changed', 'Войди еще раз')
    user, code, plan, period, method = _inputs(st, data, current)
    with tx(st.con):
        prev = promotions.by_request(st.con, user['id'], request_id)
        if prev:
            if (prev['code'], prev['plan'], prev['period'], prev['method'], prev['amount']) == (code, plan, period, method, expected):
                existing = payments.get(st.con, prev['order_id'])
                if existing and existing.status == 'paid' and prev['state'] == 'used':
                    return _response({'order_id': existing.id, 'amount': existing.amount,
                                      'url': _back(st, existing.id, data.get('lang'))}, 201)
                if (existing and existing.status == 'pending' and prev['state'] == 'reserved'
                        and prev['expires_at'] > now_ms() and prev['checkout_url']
                        and platega_live.for_order(st, existing) is st.platega
                        and platega_live.checkout_ready(st)):
                    return _response({'order_id': existing.id, 'amount': existing.amount, 'url': prev['checkout_url']}, 201)
            raise _reject('promo_pending', 409)
        platega = pay._platega(request)
        q = _quote(st, user, code, plan, period, method)
        if expected != q['amount']:
            raise _reject('promo_price_changed', 409)
        try:
            # Same issuance limits as normal checkout; price is replaced inside this uncommitted transaction only.
            original = payments.create(st.con, user['id'], plan, period, method, prefs.pay_methods(st.con, st.settings))
            st.con.execute('UPDATE payments SET amount=? WHERE id=?', (q['amount'], original.id))
            promotions.reserve(st.con, original.id, request_id, q, user['id'])
        except promotions.PromoError as exc:
            raise _reject('promo_pending', 409) if exc.code == 'promo_pending' else _reject() from None
        except payments.PayError as exc:
            raise pay._pay_error(exc) from None
        o = payments.get(st.con, original.id)
        platega_live.bind(st, o, platega)
    back = _back(st, o.id, data.get('lang'))
    pay_notify.payment_logged(o, 'checkout', 'created')
    try:
        created = await platega.create(order_id=o.id, amount=o.amount, method=o.method,
                            return_url=back, failed_url=back,
                            description=f"Sonar Deep {subs.PLANS[o.plan][0]} · {o.months} мес. · @{user['username']}",
                            payer=Payer(user['id'],user['number'],user['username'],client_ip(request),user['tg_id']))
    except PlategaError as exc:
        # A timeout isn't a rejection. Keep the reservation until the explicit TTL; never create a second invoice on retry.
        pay_notify.payment_logged(o, 'checkout', 'create_failed')
        await pay_notify.order_error(st, o, exc)
        raise ApiError(502, 'provider_error', 'Касса не подтвердила создание заказа. Не плати повторно.') from None
    if not isinstance(created.transaction_id,str) or not created.transaction_id.strip():
        raise ApiError(502, 'provider_error', 'Касса не подтвердила номер заказа')
    with tx(st.con):
        latest = payments.get(st.con, o.id)
        if latest.provider_id == created.transaction_id and latest.status == 'paid':
            # Callback beat the create response. Return the local receipt, never another invoice.
            return _response({'order_id': latest.id, 'amount': latest.amount, 'url': back}, 201)
        if latest.provider_id is None and latest.status == 'created':
            attached = payments.attach(st.con, o.id, created.transaction_id)
        else:
            attached = latest.provider_id == created.transaction_id and latest.status == 'pending'
        link_ok = attached and promotions.attach_url(st.con, o.id, created.url)
    if not link_ok:
        # Never hand out an invoice we cannot return idempotently; keep provider linkage for reconciliation.
        raise _reject('promo_pending', 409)
    pay_notify.payment_logged(o, 'checkout', 'pending')
    return _response({'order_id':o.id,'amount':o.amount,'url':created.url}, 201)
