import asyncio
from types import SimpleNamespace

import pytest

from sonar.bot.h_base import GROUP_CACHE_MAX, STATUS_GROUP_GAP_S, allow_group_reply
from sonar.bot.h_support import _albums, ack


def test_group_cache_bounded_until_expiry():
    last = {}
    for chat in range(GROUP_CACHE_MAX):
        assert allow_group_reply(last, chat, 0)
    assert not allow_group_reply(last, -1, 1)
    assert not allow_group_reply(last, 0, 2)
    assert allow_group_reply(last, -1, STATUS_GROUP_GAP_S)
    assert last == {-1: STATUS_GROUP_GAP_S}


@pytest.mark.asyncio
async def test_cancelled_album_releases_counter():
    msg = SimpleNamespace(photo=True, media_group_id="test-cancel")
    task = asyncio.create_task(ack(None, msg))
    await asyncio.sleep(0)
    assert msg.media_group_id in _albums
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert msg.media_group_id not in _albums
