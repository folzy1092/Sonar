"""Server-owned, idempotent Deep gifts. No charge, discount, referral, or trial mutation.

A campaign can be activated only once. The eligibility window begins at the later of
activation and configured start and ends strictly *before* ends_at (UTC ms). An immediate
activation atomically awards the existing population (up to MAX_IMMEDIATE). Larger or
future launches have durable bounded backfill during the window; registration grants are
always synchronous in the registration transaction. Early stop/expiry stops new awards,
not published entitlements or already queued notifications.
"""
from __future__ import annotations

import re
import unicodedata

from . import subs
from .db import now_ms, tx

MAX_TIME = 253402300799999
MAX_IMMEDIATE = 500
AUDIENCES = ("all", "existing", "new")


def _now(now):
    return now_ms() if now is None else now


def _int(value, minimum, maximum):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError("invalid_fields")
    return value


def create_campaign(con, fields, actor, now=None) -> int:
    now = _now(now)
    if not isinstance(fields, dict):
        raise ValueError("invalid_fields")
    title = fields.get("title")
    if not isinstance(title, str):
        raise ValueError("invalid_fields")
    title = " ".join(title.split())
    if not 1 <= len(title) <= 120:
        raise ValueError("invalid_fields")
    title_key = " ".join(unicodedata.normalize("NFKC", title).casefold().split())
    code = fields.get("code") or None
    if code is not None:
        if not isinstance(code, str) or not re.fullmatch(r"[A-Za-z0-9_-]{2,40}", code):
            raise ValueError("invalid_fields")
        code = code.upper()
    days = _int(fields.get("days"), 1, 3660)
    start = _int(fields.get("starts_at"), 0, MAX_TIME)
    end = _int(fields.get("ends_at"), 1, MAX_TIME)
    audience = fields.get("audience")
    if start >= end or end <= now or audience not in AUDIENCES:
        raise ValueError("invalid_fields")
    with tx(con):
        if con.execute("SELECT 1 FROM gift_campaigns WHERE title_key=? OR code=?", (title_key, code)).fetchone():
            raise ValueError("campaign_exists")
        cur = con.execute("INSERT INTO gift_campaigns(title,title_key,code,days,starts_at,ends_at,audience,"
                          "created_at,created_by) VALUES(?,?,?,?,?,?,?,?,?)",
                          (title, title_key, code, days, start, end, audience, now, str(actor)))
        return cur.lastrowid


def _campaign(row, now):
    if row is None:
        return None
    out = dict(row)
    if out["status"] == "active":
        if now >= out["ends_at"]:
            out["status"] = "expired"
        elif now < out["starts_at"]:
            out["status"] = "scheduled"
    return out


_SELECT = ("SELECT c.*, (SELECT count(*) FROM gift_campaign_grants g WHERE g.campaign_id=c.id) "
           "AS grant_count FROM gift_campaigns c")


def list_campaigns(con, now=None):
    now = _now(now)
    return [_campaign(row, now) for row in con.execute(_SELECT + " ORDER BY c.id DESC")]


def get_campaign(con, campaign_id, now=None):
    return _campaign(con.execute(_SELECT + " WHERE c.id=?", (campaign_id,)).fetchone(), _now(now))


def history(con, campaign_id, limit=100, offset=0):
    limit = _int(limit, 1, 1000)
    offset = _int(offset, 0, 2**31 - 1)
    return [dict(row) for row in con.execute(
        "SELECT g.*, n.status AS notification_state FROM gift_campaign_grants g "
        "LEFT JOIN gift_campaign_notifications n ON n.grant_id=g.id WHERE g.campaign_id=? "
        "ORDER BY g.id DESC LIMIT ? OFFSET ?", (campaign_id, limit, offset))]


def _cutoff(row, now):
    return max(row["starts_at"], row["activated_at"] if row["activated_at"] is not None else now)


def _eligibility(row, now):
    """Immediate launch uses the durable snapshot, future launch its fixed time."""
    cutoff = _cutoff(row, now)
    immediate = row["activated_at"] is not None and row["activated_at"] >= row["starts_at"]
    if row["audience"] == "existing":
        if immediate:
            return "EXISTS (SELECT 1 FROM gift_campaign_launch_users l WHERE l.campaign_id=? AND l.user_id=u.id)", (row["id"],)
        return "u.created_at < ?", (cutoff,)
    if row["audience"] == "new":
        condition = "u.created_at >= ? AND u.created_at < ?"
        args = (cutoff, row["ends_at"])
        if immediate:
            condition += " AND NOT EXISTS (SELECT 1 FROM gift_campaign_launch_users l WHERE l.campaign_id=? AND l.user_id=u.id)"
            args += (row["id"],)
        return condition, args
    return "u.created_at < ?", (row["ends_at"],)


def preview(con, campaign_id, now=None):
    now = _now(now)
    row = get_campaign(con, campaign_id, now)
    if row is None:
        raise ValueError("campaign_missing")
    if row["status"] == "draft" and row["audience"] == "existing" and now >= row["starts_at"]:
        condition, args = "1", ()
    else:
        condition, args = _eligibility(row, now)
    count = con.execute("SELECT COUNT(*) FROM users u WHERE " + condition, args).fetchone()[0]
    return {"eligible_count": count, "already_granted_count": row["grant_count"]}


def _grant_locked(con, row, user, now):
    uid = user["id"]
    if con.execute("SELECT 1 FROM gift_campaign_grants WHERE campaign_id=? AND user_id=?",
                   (row["id"], uid)).fetchone():
        return False
    current = subs.active(con, uid, now)
    last = con.execute("SELECT plan,ends_at FROM subscriptions WHERE user_id=? "
                       "ORDER BY ends_at DESC,id DESC LIMIT 1", (uid,)).fetchone()
    prior = last is not None
    # An existing own tariff is extended at the tail; without one, future queued tariff
    # is extended if present, otherwise the personal Ping gift. Never upgrade-shift paid
    # periods or mutate a friend's seat; even an existing seat receives a personal gift.
    plan = current.plan if current else (last["plan"] if last and last["ends_at"] > now else "ping")
    start = max(now, last["ends_at"] if last else now)
    end = start + row["days"] * subs.DAY_MS
    sub = con.execute("INSERT INTO subscriptions(user_id,plan,kind,source,started_at,ends_at,amount,note,created_at) "
                      "VALUES(?,?,?,'gift_campaign',?,?,0,?,?)",
                      (uid, plan, "renew" if prior else "new", start, end,
                       "gift_campaign:" + str(row["id"]), now)).lastrowid
    grant = con.execute("INSERT INTO gift_campaign_grants(campaign_id,user_id,subscription_id,plan,days,"
                        "granted_at,starts_at,ends_at) VALUES(?,?,?,?,?,?,?,?)",
                        (row["id"], uid, sub, plan, row["days"], now, start, end)).lastrowid
    tg_id = user["tg_id"]
    con.execute("INSERT INTO gift_campaign_notifications(campaign_id,user_id,grant_id,telegram_id,status,"
                "created_at,finished_at) VALUES(?,?,?,?,?,?,?)",
                (row["id"], uid, grant, tg_id, "pending" if tg_id else "skipped", now, None if tg_id else now))
    return True


def _fill_locked(con, row, now, limit):
    condition, args = _eligibility(row, now)
    users = con.execute("SELECT u.id,u.tg_id FROM users u WHERE " + condition +
                        " AND NOT EXISTS (SELECT 1 FROM gift_campaign_grants g WHERE g.campaign_id=? AND g.user_id=u.id)"
                        " ORDER BY u.id LIMIT ?", (*args, row["id"], limit + 1)).fetchall()
    for user in users[:limit]:
        _grant_locked(con, row, user, now)
    if len(users) <= limit:
        con.execute("UPDATE gift_campaigns SET backfill_complete=1 WHERE id=?", (row["id"],))
    return min(limit, len(users))


def activate(con, campaign_id, actor, now=None):
    with tx(con):
        now = _now(now)
        row = con.execute("SELECT * FROM gift_campaigns WHERE id=?", (campaign_id,)).fetchone()
        if row is None:
            raise ValueError("campaign_missing")
        if row["status"] == "active":
            return 0
        if row["status"] != "draft" or now >= row["ends_at"]:
            raise ValueError("campaign_not_draft")
        con.execute("UPDATE gift_campaigns SET status='active',activated_at=?,activated_by=? WHERE id=?",
                    (now, str(actor), campaign_id))
        row = con.execute("SELECT * FROM gift_campaigns WHERE id=?", (campaign_id,)).fetchone()
        # Immediate existing/new audiences distinguish users that already existed in
        # precisely this write transaction, even if a registration shares the same ms.
        if now >= row["starts_at"] and row["audience"] in ("existing", "new"):
            con.execute("INSERT INTO gift_campaign_launch_users(campaign_id,user_id) SELECT ?,id FROM users", (campaign_id,))
        if row["audience"] == "new":
            con.execute("UPDATE gift_campaigns SET backfill_complete=1 WHERE id=?", (campaign_id,))
            return 0
        if now >= row["starts_at"]:
            return _fill_locked(con, row, now, MAX_IMMEDIATE)
        return 0


def stop(con, campaign_id, actor, now=None):
    with tx(con):
        now = _now(now)
        row = con.execute("SELECT * FROM gift_campaigns WHERE id=?", (campaign_id,)).fetchone()
        if row is None:
            raise ValueError("campaign_missing")
        if row["status"] == "stopped":
            return 0
        if row["status"] != "active" or now >= row["ends_at"]:
            raise ValueError("campaign_not_active")
        return con.execute("UPDATE gift_campaigns SET status='stopped',stopped_at=?,stopped_by=? WHERE id=?",
                           (now, str(actor), campaign_id)).rowcount


def grant_for_registration_locked(con, uid, now=None):
    if not con.in_transaction:
        raise RuntimeError("registration transaction required")
    now = _now(now)
    user = con.execute("SELECT id,tg_id,created_at FROM users WHERE id=?", (uid,)).fetchone()
    if user is None:
        return 0
    con.execute("UPDATE gift_campaigns SET status='expired' WHERE status='active' AND ends_at<=?", (now,))
    rows = con.execute("SELECT * FROM gift_campaigns WHERE status='active' AND audience IN ('all','new') "
                       "AND starts_at<=? AND activated_at<=? AND ends_at>? ORDER BY id", (now, now, now)).fetchall()
    count = 0
    for row in rows:
        if user["created_at"] < _cutoff(row, now):
            continue
        if row["audience"] == "new" and con.execute(
                "SELECT 1 FROM gift_campaign_launch_users WHERE campaign_id=? AND user_id=?", (row["id"],uid)).fetchone():
            continue
        count += _grant_locked(con, row, user, now)
    return count


def process_pending(con, now=None, limit=100):
    limit = _int(limit, 1, 1000)
    with tx(con):
        now = _now(now)
        con.execute("UPDATE gift_campaigns SET status='expired' WHERE status='active' AND ends_at<=?", (now,))
        rows = con.execute("SELECT * FROM gift_campaigns WHERE status='active' AND backfill_complete=0 "
                           "AND starts_at<=? AND activated_at<=? AND ends_at>? ORDER BY id", (now, now, now)).fetchall()
        done = 0
        for row in rows:
            done += _fill_locked(con, row, now, limit - done)
            if done >= limit:
                break
        return done
