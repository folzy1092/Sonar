"""Bounded gift campaign processing and durable Telegram notification delivery.

The grant itself is committed independently of Telegram. A claimed message is
never retried after an ambiguous failure (Telegram has no send-message
idempotency key); only an explicit flood-wait response can safely be retried.
"""
from __future__ import annotations

import asyncio
import logging
import sqlite3

from aiogram.exceptions import (TelegramBadRequest, TelegramForbiddenError,
                                TelegramNotFound, TelegramRetryAfter, TelegramUnauthorizedError)

from . import gift_campaigns
from .db import now_ms, tx

log = logging.getLogger("sonar.gift_campaign_worker")
GRANT_BATCH = 100
TICK_SECONDS = 1.0
NOTICE_SECONDS = 10.0
CLAIM_LEASE_MS = 60_000
MAX_ATTEMPTS = 5
LINK_REGISTRATION_WINDOW_MS = 15 * 60_000
COOLDOWN_KEY = "gift_campaigns:telegram_retry_at"


def enqueue_registration_link_locked(con: sqlite3.Connection, user_id: str, tg_id: int, now: int) -> None:
    """The bot links Telegram just after creating the account, not inside register().

    Promote only an initially unlinked notification from recent registration;
    never retarget a pending/claimed/sent notice from an older linked identity.
    Called synchronously in Accounts.link_tg's transaction.
    """
    con.execute("UPDATE gift_campaign_notifications SET telegram_id=?, status='pending', retry_at=0,"
                " finished_at=NULL, error=NULL WHERE user_id=? AND status='skipped' AND telegram_id IS NULL"
                " AND created_at BETWEEN ? AND ?"
                " AND EXISTS (SELECT 1 FROM users u WHERE u.id=? AND u.tg_id=? AND u.banned=0"
                " AND u.created_at=gift_campaign_notifications.created_at)",
                (tg_id, user_id, now - LINK_REGISTRATION_WINDOW_MS, now, user_id, tg_id))


def _claim(con: sqlite3.Connection, now: int) -> sqlite3.Row | None:
    with tx(con):
        # A previous process may have sent just before losing its claim. Record
        # ambiguity instead of attempting a possibly duplicate send after reboot.
        con.execute("UPDATE gift_campaign_notifications SET status='unknown', finished_at=?, error='claim_expired'"
                    " WHERE status='claimed' AND claimed_at<=?", (now, now - CLAIM_LEASE_MS))
        cooldown = con.execute("SELECT value FROM kv WHERE key=?", (COOLDOWN_KEY,)).fetchone()
        if cooldown is not None and int(cooldown[0]) > now:
            return None
        row = con.execute("SELECT id FROM gift_campaign_notifications WHERE status='pending' AND retry_at<=?"
                          " ORDER BY retry_at, id LIMIT 1", (now,)).fetchone()
        if row is None:
            return None
        return con.execute("UPDATE gift_campaign_notifications SET status='claimed', claimed_at=?, attempts=attempts+1"
                           " WHERE id=? AND status='pending' RETURNING *", (now, row[0])).fetchone()


def _finish(con: sqlite3.Connection, row: sqlite3.Row, state: str, reason: str | None, now: int,
            retry_at: int = 0) -> None:
    with tx(con):
        con.execute("UPDATE gift_campaign_notifications SET status=?, finished_at=?, error=?, retry_at=?,"
                    " claimed_at=NULL WHERE id=? AND status='claimed' AND claimed_at=? AND attempts=?",
                    (state, None if state == "pending" else now, reason, retry_at, row["id"],
                     row["claimed_at"], row["attempts"]))
        if retry_at:
            # Back off globally, including newly queued grants, across restart.
            con.execute("INSERT INTO kv(key,value) VALUES (?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value"
                        " WHERE CAST(kv.value AS INTEGER)<CAST(excluded.value AS INTEGER)", (COOLDOWN_KEY, str(retry_at)))


async def deliver_pending(con: sqlite3.Connection, bot, *, now: int | None = None) -> str | None:
    """Process at most one notice. Never contact an old linked Telegram identity."""
    fixed_now = now
    now = now_ms() if now is None else now
    row = _claim(con, now)
    if row is None:
        return None

    def timestamp() -> int:
        return now_ms() if fixed_now is None else fixed_now

    async def send() -> str | None:
        linked = con.execute("SELECT banned FROM users WHERE id=? AND tg_id=?",
                             (row["user_id"], row["telegram_id"])).fetchone()
        if linked is None:
            return "recipient_changed"
        if linked["banned"]:
            return "recipient_banned"
        recipient = con.execute("SELECT c.title, g.days FROM gift_campaign_grants g"
                                " JOIN gift_campaigns c ON c.id=g.campaign_id"
                                " JOIN users u ON u.id=g.user_id"
                                " JOIN subscriptions s ON s.id=g.subscription_id AND s.user_id=u.id"
                                " WHERE g.id=? AND u.id=? AND u.tg_id=? AND u.banned=0 AND s.ends_at>?",
                                (row["grant_id"], row["user_id"], row["telegram_id"], timestamp())).fetchone()
        if recipient is None:
            return "gift_no_longer_valid"
        # No await between the current linkage check and invoking Telegram.
        await bot.send_message(chat_id=row["telegram_id"],
                               text=f"Подарок от Sonar: {recipient['title']}!\n"
                                    f"Подписка Sonar Deep: +{recipient['days']} дн.\n"
                                    "Срок подписки уже обновлен в твоем аккаунте.", parse_mode=None)
        return None

    try:
        skipped_reason = await asyncio.wait_for(send(), NOTICE_SECONDS)
    except asyncio.CancelledError:
        _finish(con, row, "unknown", "cancelled", timestamp())
        raise
    except TelegramRetryAfter as exc:
        end = timestamp()
        delay = max(1000, int(exc.retry_after * 1000))
        state = "pending" if row["attempts"] < MAX_ATTEMPTS else "failed"
        _finish(con, row, state, "telegram_rate_limit", end, end + delay)
        return state
    except (TelegramBadRequest, TelegramForbiddenError, TelegramNotFound, TelegramUnauthorizedError) as exc:
        # Definitive rejection by Telegram. Do not retry permanently invalid chats.
        _finish(con, row, "failed", type(exc).__name__, timestamp())
        return "failed"
    except Exception as exc:  # no exception payloads (may contain tokens/IDs)
        _finish(con, row, "unknown", type(exc).__name__, timestamp())
        return "unknown"
    state = "skipped" if skipped_reason else "sent"
    _finish(con, row, state, skipped_reason, timestamp())
    return state


async def campaign_loop(con: sqlite3.Connection, bot, *, every_s: float = TICK_SECONDS) -> None:
    """Starts on boot; grants are bounded and notification errors are isolated."""
    while True:
        try:
            gift_campaigns.process_pending(con, limit=GRANT_BATCH)
        except Exception as exc:
            log.error("gift campaign processing failed: %s", type(exc).__name__)
        try:
            await deliver_pending(con, bot)
        except Exception as exc:
            log.error("gift campaign notification processing failed: %s", type(exc).__name__)
        await asyncio.sleep(every_s)
