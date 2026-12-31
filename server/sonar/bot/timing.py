"""Slow Telegram update diagnostics without logging payloads or changing behavior."""
from __future__ import annotations

import logging
from contextvars import ContextVar
from dataclasses import dataclass, field
from time import monotonic_ns

from aiogram.methods import (
    AnswerCallbackQuery, CopyMessage, DeleteMessage, EditMessageCaption,
    EditMessageMedia, EditMessageReplyMarkup, EditMessageText, GetMe,
    SendDocument, SendMessage, SendPhoto,
)
from aiogram.types import Update

log = logging.getLogger("sonar.bot.timing")
SLOW_NS = 1_000_000_000
# Fixed names only. Never log the method's repr, actual requests or event payload.
_GROUP = {
    AnswerCallbackQuery: "ack",
    EditMessageText: "edit", EditMessageCaption: "edit", EditMessageMedia: "edit",
    EditMessageReplyMarkup: "edit",
    SendMessage: "send", SendPhoto: "send", SendDocument: "send", CopyMessage: "send",
    DeleteMessage: "delete", GetMe: "get_me",
}


@dataclass
class _Calls:
    count: int = 0
    failed: int = 0
    sum_ns: int = 0
    max_ns: int = 0

    def add(self, elapsed: int, failed: bool) -> None:
        self.count += 1
        self.failed += int(failed)
        self.sum_ns += elapsed
        self.max_ns = max(self.max_ns, elapsed)


@dataclass
class _Sample:
    calls: dict[str, _Calls] = field(default_factory=dict)
    active: bool = True


_active: ContextVar[_Sample | None] = ContextVar("sonar_bot_timing", default=None)


def _kind(event) -> str:
    if isinstance(event, Update):
        if event.callback_query is not None:
            return "callback"
        if event.message is not None:
            return "message"
        if event.edited_message is not None:
            return "edited_message"
        if event.inline_query is not None:
            return "inline"
    return "other"


def _ms(ns: int) -> int:
    return ns // 1_000_000


async def trace_request(make_request, bot, method):
    """Aiogram client session middleware: track network awaits, never add retries."""
    sample = _active.get()
    if sample is None or not sample.active:
        return await make_request(bot, method)
    start = monotonic_ns()
    failed = True
    try:
        result = await make_request(bot, method)
        failed = False
        return result
    finally:
        if sample.active:
            group = _GROUP.get(type(method), "other")
            sample.calls.setdefault(group, _Calls()).add(monotonic_ns() - start, failed)


async def trace_update(handler, event, data):
    """Aiogram outer update middleware. A separate bounded sample per update."""
    sample = _Sample()
    token = _active.set(sample)
    start = monotonic_ns()
    failed = True
    try:
        result = await handler(event, data)
        failed = False
        return result
    finally:
        elapsed = monotonic_ns() - start
        # Spawned background notifications must not keep appending after this
        # update has returned. No global collection or user-keyed dictionary.
        sample.active = False
        _active.reset(token)
        if elapsed >= SLOW_NS:
            parts = []
            for group, calls in sorted(sample.calls.items()):
                parts.append(f"{group}:{calls.count}/{calls.failed}/{_ms(calls.sum_ns)}/{_ms(calls.max_ns)}")
            # Sum can exceed wall time for parallel requests; not CPU time.
            total = sum(c.sum_ns for c in sample.calls.values())
            log.info("slow bot update kind=%s elapsed_ms=%d failed=%d telegram_wait_sum_ms=%d "
                     "telegram=count/failed/sum_ms/max_ms %s",
                     _kind(event), _ms(elapsed), int(failed), _ms(total), " ".join(parts) or "-")
