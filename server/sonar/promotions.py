"""Immutable discount campaigns for a specific paid Sonar checkout."""
from __future__ import annotations

import json
import re
import unicodedata

from . import subs
from .db import now_ms, tx

MAX_RUB = 10000
MAX_LIMIT = 1_000_000
MAX_TIME = 253402300799999
RESERVATION_MS = 48 * 3600_000
ARRAYS = ("plans", "periods", "methods", "users")


class PromoError(ValueError):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


def _unavailable():
    return PromoError("promo_unavailable")


def _int(value, minimum, maximum):
    if type(value) is not int or not minimum <= value <= maximum:
        raise PromoError("invalid_fields")
    return value


def normalize_code(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{2,40}", value.strip()):
        raise PromoError("invalid_fields")
    return value.strip().upper()


def _list(value, allowed=None):
    if not isinstance(value, list) or len(value) > 1000:
        raise PromoError("invalid_fields")
    for item in value:
        if allowed is not None:
            if type(item) not in (int, str) or item not in allowed:
                raise PromoError("invalid_fields")
        elif type(item) is not str or not item or len(item) > 128:
            raise PromoError("invalid_fields")
    if len(set(value)) != len(value):
        raise PromoError("invalid_fields")
    return value


def _audit(con, campaign_id, actor, action, detail, now=None):
    con.execute("INSERT INTO promo_history(campaign_id,ts,actor,action,detail) VALUES(?,?,?,?,?)",
                (campaign_id, now_ms() if now is None else now, actor, action,
                 json.dumps(detail, ensure_ascii=False)))


def create_campaign(con, fields: dict, actor: str) -> int:
    from . import payments

    if not isinstance(fields, dict):
        raise PromoError("invalid_fields")
    label = fields.get("label")
    kind = fields.get("kind")
    if not isinstance(label, str) or not 1 <= len(label.strip()) <= 120 or kind not in ("percent", "fixed"):
        raise PromoError("invalid_fields")
    code = normalize_code(fields.get("code"))
    value = _int(fields.get("value"), 1, 99 if kind == "percent" else MAX_RUB)
    min_total = _int(fields.get("min_total", 1), 1, MAX_RUB)
    min_payable = _int(fields.get("min_payable", 1), 1, MAX_RUB)
    total = _int(fields.get("total_limit"), 1, MAX_LIMIT)
    personal = _int(fields.get("per_user_limit"), 1, total)
    start = _int(fields.get("starts_at"), 0, MAX_TIME)
    end = _int(fields.get("ends_at"), 1, MAX_TIME)
    first = fields.get("first_paid", False)
    if start >= end or type(first) is not bool:
        raise PromoError("invalid_fields")
    plans = _list(fields.get("plans", []), subs.PLANS)
    periods = _list(fields.get("periods", []), payments.PERIODS)
    methods = _list(fields.get("methods", []), payments.METHODS)
    users = _list(fields.get("users", []))
    with tx(con):
        if any(not con.execute("SELECT 1 FROM users WHERE id=?", (u,)).fetchone() for u in users):
            raise PromoError("invalid_fields")
        if con.execute("SELECT 1 FROM promo_campaigns WHERE code=?", (code,)).fetchone():
            raise PromoError("duplicate_code")
        cur = con.execute(
            "INSERT INTO promo_campaigns(code,label,status,kind,value,min_total,min_payable,total_limit,"
            "per_user_limit,starts_at,ends_at,plans,periods,methods,users,first_paid)"
            " VALUES(?,?,'draft',?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (code, label.strip(), kind, value, min_total, min_payable, total, personal, start, end,
             *(json.dumps(a) for a in (plans, periods, methods, users)), int(first)))
        campaign_id = cur.lastrowid
        _audit(con, campaign_id, str(actor), "create", {"status": "draft"})
        return campaign_id


def _campaign(row):
    if row is None:
        return None
    d = dict(row)
    for k in ARRAYS:
        d[k] = json.loads(d[k])
    d["first_paid"] = bool(d["first_paid"])
    return d


def get_campaign(con, campaign_id):
    return _campaign(con.execute("SELECT * FROM promo_campaigns WHERE id=?", (campaign_id,)).fetchone())


def list_campaigns(con, query="", status=""):
    return [_campaign(r) for r in con.execute(
        "SELECT * FROM promo_campaigns WHERE (?='' OR status=?)"
        " AND (instr(upper(code),upper(?))>0 OR instr(lower(label),lower(?))>0) ORDER BY id DESC",
        (status, status, query, query))]


def history(con, campaign_id):
    return [dict(r) for r in con.execute(
        "SELECT ts,actor,action,detail FROM promo_history WHERE campaign_id=? ORDER BY id DESC", (campaign_id,))]


def set_status(con, campaign_id, status, actor):
    if status not in ("active", "paused", "archived"):
        raise PromoError("invalid_status")
    with tx(con):
        item = get_campaign(con, campaign_id)
        if item is None:
            raise PromoError("not_found")
        old = item["status"]
        if old == status:
            return
        if old == "archived":
            raise PromoError("invalid_status")
        con.execute("UPDATE promo_campaigns SET status=? WHERE id=?", (status, campaign_id))
        _audit(con, campaign_id, str(actor), status, {"previous": old})


def discount(campaign, list_amount, provider_min) -> int:
    """Net whole rubles. Never silently clamp a discount or accept unknown minimum."""
    if (type(list_amount) is not int or type(provider_min) is not int
            or not 1 <= list_amount <= MAX_RUB or not 1 <= provider_min <= MAX_RUB
            or list_amount < campaign["min_total"]):
        raise _unavailable()
    off = (list_amount * campaign["value"] // 100
           if campaign["kind"] == "percent" else campaign["value"])
    net = list_amount - off
    if off <= 0 or net < max(1, provider_min, campaign["min_payable"]):
        raise _unavailable()
    return net


def _already_paid(con, user_id):
    # A refund does not restore eligibility; neither does a balance-funded purchase.
    return con.execute(
        "SELECT 1 FROM payments WHERE user_id=? AND plan IN ('ping','echo','pod','fleet')"
        " AND (paid_at IS NOT NULL OR status IN ('paid','refunded','chargeback','disputed'))"
        " UNION ALL SELECT 1 FROM subscriptions WHERE user_id=? AND (amount>0 OR source='balance') LIMIT 1",
        (user_id, user_id)).fetchone() is not None


def quote(con, code, user_id, plan, period, method, list_amount, provider_min, now=None):
    from . import payments

    now = now_ms() if now is None else now
    try:
        normalized = normalize_code(code)
    except PromoError:
        raise _unavailable() from None
    c = _campaign(con.execute("SELECT * FROM promo_campaigns WHERE code=?", (normalized,)).fetchone())
    if (not c or c["status"] != "active" or not c["starts_at"] <= now < c["ends_at"]
            or not isinstance(user_id, str)
            or not con.execute("SELECT 1 FROM users WHERE id=?", (user_id,)).fetchone()
            or type(plan) is not str or plan not in subs.PLANS or type(period) is not str or period not in payments.PERIODS
            or type(method) is not int or method not in payments.METHODS
            or list_amount != payments.price(plan, period)
            or (c["plans"] and plan not in c["plans"])
            or (c["periods"] and period not in c["periods"])
            or (c["methods"] and method not in c["methods"])
            or (c["users"] and user_id not in c["users"])):
        raise _unavailable()
    total, personal, blocked = con.execute(
        "SELECT count(*), coalesce(sum(user_id=?),0),"
        " coalesce(sum(user_id=? AND state IN ('reserved','review')),0)"
        " FROM promo_reservations WHERE campaign_id=? AND consumes=1"
        " AND state!='released' AND (state!='reserved' OR expires_at>?)",
        (user_id, user_id, c["id"], now)).fetchone()
    if total >= c["total_limit"] or personal >= c["per_user_limit"] or blocked:
        raise _unavailable()
    if c["first_paid"]:
        if _already_paid(con, user_id) or con.execute(
                "SELECT 1 FROM promo_reservations r JOIN promo_campaigns c ON c.id=r.campaign_id"
                " WHERE r.user_id=? AND c.first_paid=1 AND r.consumes=1"
                " AND r.state IN ('reserved','review','used','refunded')"
                " AND (r.state!='reserved' OR r.expires_at>?)", (user_id, now)).fetchone():
            raise _unavailable()
    net = discount(c, list_amount, provider_min)
    return dict(campaign_id=c["id"], list_amount=list_amount, amount=net,
                discount=list_amount-net, currency="RUB", plan=plan, period=period,
                method=method, provider_min=provider_min)


_SELECT_RES = ("SELECT r.*, c.code, p.plan, p.months, p.method FROM promo_reservations r"
               " JOIN promo_campaigns c ON c.id=r.campaign_id JOIN payments p ON p.id=r.order_id")


def _reservation(row):
    if row is None:
        return None
    result = dict(row)
    result["period"] = str(result["months"]) + "m"
    return result


def reservation(con, order_id):
    return _reservation(con.execute(_SELECT_RES + " WHERE r.order_id=?", (order_id,)).fetchone())


def by_request(con, user_id, request_id):
    return _reservation(con.execute(_SELECT_RES + " WHERE r.user_id=? AND r.request_id=?",
                                    (user_id, request_id)).fetchone())


def attach_url(con, order_id, url, *, now=None):
    """Private, one-time checkout result; callers validate the provider response."""
    if not isinstance(url, str) or not url or len(url) > 4096:
        return False
    with tx(con):
        r = reservation(con, order_id)
        if r is None or r["state"] != "reserved":
            return False
        # Ответ кассы мог задержаться до истечения резерва. Сохраняем номер
        # заказа для последующей сверки, но оплачивать эту ссылку уже нельзя.
        now = now_ms() if now is None else now
        if now >= r["expires_at"]:
            set_reservation(con, order_id, "released", now)
            return False
        if r["checkout_url"] is not None:
            return r["checkout_url"] == url
        return con.execute("UPDATE promo_reservations SET checkout_url=? WHERE order_id=? AND checkout_url IS NULL",
                           (url, order_id)).rowcount == 1


def expire_reserved(con, now=None):
    now = now_ms() if now is None else now
    with tx(con):
        rows = con.execute("SELECT order_id FROM promo_reservations WHERE state='reserved' AND expires_at<=?",
                           (now,)).fetchall()
        for row in rows:
            set_reservation(con, row["order_id"], "released", now)
        return len(rows)


def reserve(con, order_id, request_id, quote_dict, user_id, now=None):
    """Call inside the same BEGIN IMMEDIATE that creates the order."""
    from . import payments

    now = now_ms() if now is None else now
    if not con.in_transaction:
        raise RuntimeError("reservation requires payment transaction")
    if not isinstance(request_id, str) or not 1 <= len(request_id) <= 128:
        raise _unavailable()
    expire_reserved(con, now)
    old = by_request(con, user_id, request_id)
    if old:
        if old["order_id"] == order_id and all(old.get(k) == quote_dict.get(k)
                                                for k in ("campaign_id", "amount", "list_amount", "discount")):
            return
        raise _unavailable()
    c = get_campaign(con, quote_dict.get("campaign_id"))
    if c is None:
        raise _unavailable()
    fresh = quote(con, c["code"], user_id, quote_dict["plan"], quote_dict["period"],
                  quote_dict["method"], quote_dict["list_amount"], quote_dict["provider_min"], now)
    if fresh != quote_dict:
        raise _unavailable()
    row = con.execute("SELECT * FROM payments WHERE id=?", (order_id,)).fetchone()
    if (row is None or row["user_id"] != user_id or row["plan"] != fresh["plan"]
            or row["months"] != payments.PERIODS[fresh["period"]][0] or row["method"] != fresh["method"]
            or row["amount"] != fresh["amount"] or row["currency"] != "RUB"
            or row["status"] != "created" or row["provider_id"] is not None):
        raise _unavailable()
    con.execute("INSERT INTO promo_reservations(order_id,request_id,user_id,campaign_id,list_amount,amount,"
                "discount,state,expires_at) VALUES(?,?,?,?,?,?,?,'reserved',?)",
                (order_id, request_id, user_id, c["id"], fresh["list_amount"], fresh["amount"],
                 fresh["discount"], now + RESERVATION_MS))
    _audit(con, c["id"], "payment", "reserved", {"order_id": order_id, "amount": fresh["amount"]}, now)


def set_reservation(con, order_id, state, now=None):
    """Released liability never automatically wins a subsequent slot or grant."""
    now = now_ms() if now is None else now
    with tx(con):
        r = reservation(con, order_id)
        if r is None:
            return False
        previous = r["state"]
        if previous == state:
            return True
        allowed = {"reserved": {"used", "released", "review"},
                   "used": {"refunded"}, "released": {"review"}, "review": {"released"}}
        if state not in allowed.get(previous, set()):
            return False
        if state == "used" and now >= r["expires_at"]:
            return False
        consumes = 0 if state == "released" else r["consumes"]
        con.execute("UPDATE promo_reservations SET state=?, consumes=?, checkout_url=NULL WHERE order_id=?",
                    (state, consumes, order_id))
        _audit(con, r["campaign_id"], "payment", state, {"order_id": order_id, "previous": previous}, now)
        return True


# Owner closure acknowledges exceptional orders; it grants no access and never triggers money movement.
# The shared eligibility predicate deliberately excludes records with any proof of a past grant.
_REVIEW_TARGET = (
    "p.sub_id IS NULL AND p.paid_at IS NULL"
    " AND p.status NOT IN ('paid','refunded','chargeback','disputed')"
    " AND (r.state='review' OR (r.state IN ('reserved','released') AND p.status='created' AND p.provider_id IS NULL))"
)


def needs_review(con, campaign_id):
    rows = con.execute(
        "SELECT r.order_id, r.state, p.status AS order_status, r.amount, p.created_at,"
        " p.provider_id IS NOT NULL AS has_provider FROM promo_reservations r"
        " JOIN payments p ON p.id=r.order_id WHERE r.campaign_id=? AND " + _REVIEW_TARGET +
        " ORDER BY p.created_at DESC,r.order_id LIMIT 100", (campaign_id,))
    return [dict(row, has_provider=bool(row["has_provider"])) for row in rows]


def close_review(con, order_id, actor, reason, now=None):
    """Terminal acknowledgement only, with an explicit reason and no change to payment ledger."""
    now = now_ms() if now is None else now
    if not isinstance(reason, str):
        raise PromoError("invalid_fields")
    # Keep one human-readable plain-text line. Bound both input and recorded value.
    if len(reason) > 200:
        raise PromoError("invalid_fields")
    reason = " ".join("".join(c if not unicodedata.category(c).startswith("C") else " "
                              for c in reason).split())
    if not reason:
        raise PromoError("invalid_fields")
    with tx(con):
        row = con.execute(
            "SELECT r.campaign_id,r.state FROM promo_reservations r JOIN payments p ON p.id=r.order_id"
            " WHERE r.order_id=? AND " + _REVIEW_TARGET, (order_id,)).fetchone()
        if row is None:
            return False
        con.execute("UPDATE promo_reservations SET state='review_closed',consumes=0,checkout_url=NULL"
                    " WHERE order_id=?", (order_id,))
        _audit(con, row["campaign_id"], str(actor), "review_closed",
               {"order_id": order_id, "previous": row["state"], "reason": reason}, now)
        return True
