import asyncio
import logging

import pytest
from aiogram.methods import AnswerCallbackQuery, EditMessageText, GetMe, SendMessage
from aiogram.types import CallbackQuery, Update, User

from sonar.bot import timing


def callback():
    return Update(update_id=1, callback_query=CallbackQuery(
        id="TOKEN_SENTINEL", from_user=User(id=1, is_bot=False, first_name="DM_SENTINEL"),
        chat_instance="PATH_SENTINEL", data="SECRET_SENTINEL",
    ))


def test_slow_update_separates_ack_edit_and_nontelegram_wait(monkeypatch, caplog):
    now = 0

    def tick():
        return now

    monkeypatch.setattr(timing, "monotonic_ns", tick)
    caplog.set_level(logging.INFO, logger="sonar.bot.timing")

    async def request(bot, method):
        nonlocal now
        now += 900_000_000 if isinstance(method, AnswerCallbackQuery) else 1_200_000_000
        return "ok"

    async def handler(event, data):
        nonlocal now
        await timing.trace_request(request, None, AnswerCallbackQuery(callback_query_id="TOKEN_SENTINEL"))
        now += 300_000_000
        assert await timing.trace_request(request, None, EditMessageText(text="DM_SENTINEL")) == "ok"
        return 42

    assert asyncio.run(timing.trace_update(handler, callback(), {})) == 42
    assert "kind=callback elapsed_ms=2400 failed=0 telegram_wait_sum_ms=2100" in caplog.text
    assert "ack:1/0/900/900" in caplog.text and "edit:1/0/1200/1200" in caplog.text
    assert "SENTINEL" not in caplog.text


def test_slow_failure_propagates_and_fast_update_stays_quiet(monkeypatch, caplog):
    now = 0
    monkeypatch.setattr(timing, "monotonic_ns", lambda: now)
    caplog.set_level(logging.INFO, logger="sonar.bot.timing")

    async def request(bot, method):
        nonlocal now
        now += 2_000_000_000
        raise RuntimeError("TOKEN_SENTINEL")

    async def handler(event, data):
        await timing.trace_request(request, None, GetMe())

    with pytest.raises(RuntimeError, match="TOKEN_SENTINEL"):
        asyncio.run(timing.trace_update(handler, callback(), {}))
    assert "failed=1" in caplog.text and "get_me:1/1/2000/2000" in caplog.text
    assert "SENTINEL" not in caplog.text
    caplog.clear()

    async def fast(event, data):
        return "done"

    assert asyncio.run(timing.trace_update(fast, callback(), {})) == "done"
    assert not caplog.records


def test_parallel_updates_and_late_child_do_not_share_samples(monkeypatch, caplog):
    monkeypatch.setattr(timing, "SLOW_NS", 0)
    caplog.set_level(logging.INFO, logger="sonar.bot.timing")

    async def trial():
        pending = asyncio.Event()
        async def late_request(bot, method):
            await pending.wait()
            return None

        async def quick_request(bot, method):
            return None

        async def first(event, data):
            task = asyncio.create_task(timing.trace_request(late_request, None, SendMessage(chat_id=1, text="DM_SENTINEL")))
            await asyncio.sleep(0)
            await timing.trace_request(quick_request, None, AnswerCallbackQuery(callback_query_id="TOKEN_SENTINEL"))
            return task

        async def second(event, data):
            await timing.trace_request(quick_request, None, GetMe())

        late, _ = await asyncio.gather(timing.trace_update(first, callback(), {}),
                                      timing.trace_update(second, callback(), {}))
        pending.set()
        await late
        # Background work without a current update is not reported either.
        await timing.trace_request(quick_request, None, SendMessage(chat_id=1, text="SECRET_SENTINEL"))

    asyncio.run(trial())
    assert len(caplog.records) == 2
    messages = [r.getMessage() for r in caplog.records]
    assert sum("ack:" in m and "get_me:" not in m for m in messages) == 1
    assert sum("get_me:" in m and "ack:" not in m for m in messages) == 1
    assert all("send:" not in m for m in messages) and "SENTINEL" not in caplog.text
