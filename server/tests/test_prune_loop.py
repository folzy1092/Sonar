"""Плановая чистка в `__main__.prune_loop`: файлы обращений и коды журнала, цикл переживает сбой."""
import asyncio

import pytest

from sonar import __main__ as main_mod


def run_rounds(coro_factory, rounds_wait=0.05):
    async def go():
        task = asyncio.create_task(coro_factory())
        await asyncio.sleep(rounds_wait)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    asyncio.run(go())


def test_prune_loop_calls_both_prunes_every_round(con, monkeypatch):
    calls = []
    monkeypatch.setattr(main_mod.support_store, "prune", lambda c: calls.append("files") or 0)
    monkeypatch.setattr(main_mod.log_codes, "prune", lambda c: calls.append("codes") or 0)

    run_rounds(lambda: main_mod.prune_loop(con, every_s=0.01))

    assert calls[:2] == ["files", "codes"] and calls.count("files") >= 2 and calls.count("codes") >= 2


def test_prune_loop_survives_failure(con, monkeypatch):
    calls = []

    def boom(c):
        calls.append("files")
        raise RuntimeError("диск")
    monkeypatch.setattr(main_mod.support_store, "prune", boom)
    monkeypatch.setattr(main_mod.log_codes, "prune", lambda c: 0)

    run_rounds(lambda: main_mod.prune_loop(con, every_s=0.01))

    assert len(calls) >= 2, "после сбоя цикл идёт дальше"
