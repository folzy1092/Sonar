from asyncio import run
from types import SimpleNamespace
from unittest.mock import AsyncMock

import asyncio
import pytest
from aiogram.exceptions import TelegramForbiddenError, TelegramRetryAfter
from aiogram.methods import SendMessage

from sonar import accounts, gift_campaigns, gift_campaign_worker as worker, subs
from sonar.accounts import AccountError, Accounts
from sonar.db import connect


# UTC millis: 11 January 2027, 00:00 Moscow (exclusive).
END = 1799614800000
START = END - 86400_000


def _campaign(con):
    cid = gift_campaigns.create_campaign(con, dict(title="Sonar New Year 2027", days=30,
        starts_at=START, ends_at=END, audience="all"), "owner", START)
    gift_campaigns.activate(con, cid, "owner", START)
    return cid


def _notice(con, uid):
    return con.execute("SELECT * FROM gift_campaign_notifications WHERE user_id=?", (uid,)).fetchone()


def _register(acc, monkeypatch, name, now=START + 1, tg=None):
    monkeypatch.setattr(accounts, "now_ms", lambda: now)
    return run(acc.register(name, "password9", tg_id=tg))


def test_registration_sync_grant_and_exclusive_deadline(acc, con, monkeypatch):
    _campaign(con)
    first = _register(acc, monkeypatch, "newone", END - 1, 123)
    assert first.created_at == END - 1
    assert subs.active(con, first.id, END - 1).ends_at == END - 1 + 30 * subs.DAY_MS
    assert _notice(con, first.id)["status"] == "pending"
    with pytest.raises(AccountError):
        run(acc.register("newone", "password9", tg_id=123))
    second = _register(acc, monkeypatch, "afterend", END, 456)
    assert subs.active(con, second.id, END) is None
    assert _notice(con, second.id) is None
    assert gift_campaigns.process_pending(con, END) == 0
    assert con.execute("SELECT COUNT(*) FROM gift_campaign_grants").fetchone()[0] == 1


def test_bot_post_registration_link_enqueues_once(acc, con, monkeypatch):
    _campaign(con)
    user = _register(acc, monkeypatch, "botregistered")
    assert _notice(con, user.id)["status"] == "skipped"
    user = acc.link_tg(user, 123, None)
    assert _notice(con, user.id)["status"] == "pending"
    bot = SimpleNamespace(send_message=AsyncMock())
    assert run(worker.deliver_pending(con, bot, now=START+1)) == "sent"
    assert _notice(con, user.id)["status"] == "sent"
    assert bot.send_message.call_args.kwargs["chat_id"] == 123
    assert "+30" in bot.send_message.call_args.kwargs["text"]
    acc.unlink_tg(user)
    acc.link_tg(user, 456, None)
    assert run(worker.deliver_pending(con, bot, now=START+1)) is None
    assert bot.send_message.await_count == 1


def test_late_link_does_not_send_old_notification(acc, con, monkeypatch):
    _campaign(con)
    user = _register(acc, monkeypatch, "oldlink")
    monkeypatch.setattr(accounts, "now_ms", lambda: START + worker.LINK_REGISTRATION_WINDOW_MS + 2)
    acc.link_tg(user, 123, None)
    assert _notice(con, user.id)["status"] == "skipped"


def test_rebinding_prevents_notification_to_old_destination(acc, con, monkeypatch):
    _campaign(con)
    original = _register(acc, monkeypatch, "original", tg=123)
    other = _register(acc, monkeypatch, "otheruser", now=END)
    acc.link_tg(other, 123, None)
    bot = SimpleNamespace(send_message=AsyncMock())
    assert run(worker.deliver_pending(con, bot, now=START+2)) == "skipped"
    assert _notice(con, original.id)["error"] == "recipient_changed"
    bot.send_message.assert_not_awaited()
    assert subs.active(con, original.id, START+2)


@pytest.mark.parametrize("failure,state", [(TimeoutError("uncertain"), "unknown"),
    (TelegramForbiddenError(SendMessage(chat_id=123, text="test"), "blocked"), "failed")])
def test_send_failure_isolated_and_not_retried(acc, con, monkeypatch, failure, state):
    _campaign(con)
    user = _register(acc, monkeypatch, "failurecase", tg=123)
    bot = SimpleNamespace(send_message=AsyncMock(side_effect=failure))
    assert run(worker.deliver_pending(con, bot, now=START+2)) == state
    assert _notice(con, user.id)["status"] == state
    assert subs.active(con, user.id, START+2)
    assert run(worker.deliver_pending(con, bot, now=START+100000)) is None
    assert bot.send_message.await_count == 1


def test_flood_wait_durable_and_global(acc, con, monkeypatch):
    _campaign(con)
    one = _register(acc, monkeypatch, "firstuser", tg=123)
    two = _register(acc, monkeypatch, "seconduser", tg=456)
    bot = SimpleNamespace(send_message=AsyncMock(side_effect=[TelegramRetryAfter(
        SendMessage(chat_id=123, text="test"), "rate", 10), None, None]))
    assert run(worker.deliver_pending(con, bot, now=START+2)) == "pending"
    assert _notice(con, one.id)["retry_at"] == START+10002
    assert run(worker.deliver_pending(con, bot, now=START+10001)) is None
    assert bot.send_message.await_count == 1
    assert run(worker.deliver_pending(con, bot, now=START+10002)) == "sent"
    assert run(worker.deliver_pending(con, bot, now=START+10003)) == "sent"
    assert _notice(con, one.id)["status"] == _notice(con, two.id)["status"] == "sent"


def test_claim_restart_is_not_replayed(tmp_path, monkeypatch):
    from cryptography.fernet import Fernet
    path = tmp_path / "gift.db"
    con = connect(path)
    _campaign(con)
    user = _register(Accounts(con, Fernet.generate_key().decode()), monkeypatch, "crashcase", tg=123)
    claim = worker._claim(con, START+2)
    assert claim is not None
    con.close()
    con = connect(path)
    bot = SimpleNamespace(send_message=AsyncMock())
    assert run(worker.deliver_pending(con, bot, now=START+2+worker.CLAIM_LEASE_MS-1)) is None
    assert _notice(con, user.id)["status"] == "claimed"
    assert run(worker.deliver_pending(con, bot, now=START+2+worker.CLAIM_LEASE_MS)) is None
    assert _notice(con, user.id)["status"] == "unknown"
    bot.send_message.assert_not_awaited()
    con.close()


def test_concurrent_worker_no_double_send(acc, con, monkeypatch):
    _campaign(con)
    user = _register(acc, monkeypatch, "parallelcase", tg=123)
    bot = SimpleNamespace(send_message=AsyncMock())

    async def parallel():
        return await asyncio.gather(worker.deliver_pending(con, bot, now=START+2),
                                    worker.deliver_pending(con, bot, now=START+2))

    assert run(parallel()) == ["sent", None]
    assert bot.send_message.await_count == 1
    assert _notice(con, user.id)["status"] == "sent"


def test_cancelled_notice_is_terminal(acc, con, monkeypatch):
    _campaign(con)
    user = _register(acc, monkeypatch, "cancelcase", tg=123)

    async def cancel():
        entered = asyncio.Event()
        async def send(**kwargs):
            entered.set()
            await asyncio.sleep(1000)
        bot = SimpleNamespace(send_message=AsyncMock(side_effect=send))
        task = asyncio.create_task(worker.deliver_pending(con, bot, now=START+2))
        await entered.wait()
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert _notice(con, user.id)["status"] == "unknown"
        assert await worker.deliver_pending(con, bot, now=START+3) is None
        assert bot.send_message.await_count == 1

    run(cancel())


def test_banned_account_keeps_grant_but_no_notice(acc, con, monkeypatch):
    _campaign(con)
    user = _register(acc, monkeypatch, "banneduser", tg=123)
    con.execute("UPDATE users SET banned=1 WHERE id=?", (user.id,))
    bot = SimpleNamespace(send_message=AsyncMock())
    assert run(worker.deliver_pending(con, bot, now=START+2)) == "skipped"
    assert _notice(con, user.id)["error"] == "recipient_banned"
    assert subs.active(con, user.id, START+2)
    bot.send_message.assert_not_awaited()


def test_loop_handles_transient_processing_failure(monkeypatch, con):
    calls = []
    async def deliver(*args):
        calls.append("notify")
    def process(*args, **kwargs):
        calls.append("process")
        if calls.count("process") == 1:
            raise RuntimeError("synthetic failure")
    async def tick(_):
        if calls.count("notify") == 2:
            raise asyncio.CancelledError()
    monkeypatch.setattr(worker.gift_campaigns, "process_pending", process)
    monkeypatch.setattr(worker, "deliver_pending", deliver)
    monkeypatch.setattr(worker.asyncio, "sleep", tick)
    with pytest.raises(asyncio.CancelledError):
        run(worker.campaign_loop(con, object()))
    assert calls == ["process", "notify", "process", "notify"]
