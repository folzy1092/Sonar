"""Discounted orders require the bank's own complete receipt; never use caller-supplied amounts."""
from decimal import Decimal, InvalidOperation

from . import promotions


def _money(amount):
    if isinstance(amount, bool) or not isinstance(amount, (int, str, Decimal)):
        return None
    try:
        val = Decimal(str(amount))
        return val if val.is_finite() and val > 0 else None
    except (ValueError, InvalidOperation):
        return None


def apply(con, o, r, requested, receipt, now, authentic_event, apply_regular):
    from . import payments
    if r['state'] == 'review_closed':
        return 'noop'
    # The receipt is supplied ONLY by authenticated server->provider status(), never by webhook body/manual action.
    if not isinstance(receipt, dict) or not o.provider_id or receipt.get('id') != o.provider_id or receipt.get('payload') != o.id:
        return 'noop'
    actual = str(receipt.get('status') or '').upper()
    status = (requested or '').upper()
    refund = str(receipt.get('refundStatus') or '').lower()
    if actual != status:
        if actual == 'CONFIRMED' and status == 'DISPUTED' and authentic_event:
            pass
        elif actual == 'CONFIRMED' and status == 'PARTIALLY_REFUNDED' and refund == 'succeeded' and authentic_event:
            pass
        else:
            return 'noop'
    if status == 'CONFIRMED' and refund == 'succeeded':
        # Poll can discover a lost refund event. Never grant a newly seen already-refunded receipt.
        status = 'PARTIALLY_REFUNDED'
    def review():
        if r['state'] == 'reserved' and now >= r['expires_at']:
            promotions.set_reservation(con, o.id, 'released', now)
        promotions.set_reservation(con, o.id, 'review', now)
        payments._set(con, o.id, 'mismatch', now)
        return 'mismatch'
    if status == 'CONFIRMED':
        if r['state'] == 'used' and o.status == 'disputed':
            # GET still says CONFIRMED during disputes. Replayed initial notification is indistinguishable from release.
            # Keep existing rights as in the disputed ordinary flow; leave resolution to the owner.
            return 'noop'
        if r['state'] in ('used','refunded','review') or o.status in ('paid','refunded','chargeback','mismatch'):
            return 'noop'
        if o.status != 'pending' or not o.user_id or r['state'] != 'reserved' or r['expires_at'] <= now:
            return review()
        details = receipt.get('paymentDetails')
        # Incomplete receipt is retryable, and must not consume the reservation.
        if not isinstance(details, dict) or details.get('amount') is None or not details.get('currency'):
            return 'noop'
        if (_money(details['amount']) != r['amount'] or r['amount'] != o.amount or details['currency'] != 'RUB'
                or o.currency != 'RUB' or o.user_id != r['user_id']):
            return review()
        if not promotions.set_reservation(con, o.id, 'used', now):
            return review()
        outcome = apply_regular(con, o.id, 'CONFIRMED', o.amount, 'RUB', now)
        if outcome != 'paid':
            raise RuntimeError('promo settlement conflict')  # transaction rolls back both records
        return outcome
    if status in ('CANCELED','EXPIRED','FAILED') and r['state'] in ('reserved','released'):
        if r['state'] == 'reserved':
            promotions.set_reservation(con, o.id, 'released', now)
        return apply_regular(con, o.id, 'CANCELED', None, None, now)
    if status in ('CHARGEBACKED','REFUNDED','PARTIALLY_REFUNDED'):
        if r['state'] == 'used':
            outcome = apply_regular(con, o.id, status, None, None, now)
            if outcome in ('refunded','chargeback'):
                promotions.set_reservation(con, o.id, 'refunded', now)
            return outcome
        if r['state'] in ('reserved', 'released'):
            return review()
    if status == 'DISPUTED' and authentic_event:
        if r['state'] == 'used':
            return apply_regular(con, o.id, status, None, None, now)
        # Во время спора GET может по-прежнему показывать CONFIRMED.
        # Если выдачи ещё не было, повторная сверка не должна её запускать.
        if r['state'] in ('reserved', 'released'):
            return review()
    return 'noop'


def valid_reference(value):
    import re
    return isinstance(value, str) and re.fullmatch(r'[A-Za-z0-9_-]{1,128}', value) is not None


def bind_verified(con, order_id, provider_id, receipt):
    """Recover a lost create response, without accepting a bank reference from the browser alone."""
    from . import payments
    from .db import now_ms, tx
    if (not valid_reference(provider_id) or not isinstance(receipt, dict) or receipt.get('id') != provider_id
            or receipt.get('payload') != order_id):
        return False
    with tx(con):
        o = payments.get(con, order_id)
        r = promotions.reservation(con, order_id)
        if o is None or r is None or r['state'] == 'review_closed':
            return False
        if o.provider_id is not None:
            return o.provider_id == provider_id
        details = receipt.get('paymentDetails')
        if (o.status != 'created' or not isinstance(details, dict) or _money(details.get('amount')) != o.amount
                or details.get('currency') != o.currency or payments.by_provider(con, provider_id) is not None):
            return False
        now = now_ms()
        return bool(con.execute("UPDATE payments SET provider_id=?,status='pending',updated_at=?,checked_at=?"
                                 " WHERE id=? AND status='created' AND provider_id IS NULL",
                                 (provider_id, now, now, order_id)).rowcount)


async def reconcile_unknown(st, order_id, provider_id):
    """Owner-initiated read-only provider lookup for a known local order; no provider write and no manual credit."""
    from . import pay_notify, payments
    from .api import pay
    from .platega import PlategaError
    from . import platega_live
    r = promotions.reservation(st.con, order_id)
    o = payments.get(st.con, order_id)
    if (not r or not o or r['state'] == 'review_closed' or o.provider_id is not None
            or o.status != 'created' or not valid_reference(provider_id) or not getattr(st, 'platega', None)):
        return 'noop'
    provider = platega_live.for_order(st, o)
    if provider is None:
        return "noop"
    try:
        receipt = await provider.status(provider_id)
    except PlategaError:
        return 'noop'
    if not pay._merchant_matches(provider, receipt) or not bind_verified(st.con, order_id, provider_id, receipt):
        return 'noop'
    status = str(receipt.get('status') or '').upper()
    outcome = payments.apply(st.con, order_id, status, None, None, verified_provider=True, promo_receipt=receipt)
    await pay_notify.payment_event(st, o, 'poll', pay._report_outcome(st.con, outcome, status, o), data=receipt)
    await pay._notify(st, order_id, outcome)
    return payments.get(st.con, order_id).status


def due_after_checkout(con, now):
    """Separate bounded sweep for post-settlement refunds or late funds. Never creates a bank invoice."""
    from . import payments
    day = 86_400_000
    rows = con.execute(
        "SELECT p.* FROM payments p JOIN promo_reservations r ON r.order_id=p.id"
        " WHERE p.provider_id IS NOT NULL AND COALESCE(p.checked_at,0)<? AND ("
        " (r.state='used' AND p.status IN ('paid','disputed') AND"
        "  (p.paid_at>? OR EXISTS(SELECT 1 FROM subscriptions s WHERE s.id=p.sub_id AND s.ends_at>?))) OR"
        " (r.state='released' AND r.expires_at>? AND p.status IN ('created','pending','canceled')))"
        " ORDER BY COALESCE(p.checked_at,0),p.id LIMIT 8", (now-day, now-180*day, now, now-30*day)).fetchall()
    return [payments.Order.of(r) for r in rows]
