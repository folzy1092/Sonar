"""Reload only the merchant credential pair, without rebinding existing orders."""
from __future__ import annotations

import asyncio
import io
import logging
import os
import stat
import time
from pathlib import Path

from dotenv.parser import parse_stream

from . import payments
from .db import tx
from .platega import Platega, PlategaError

log = logging.getLogger(__name__)
KEYS = ("PLATEGA_MERCHANT_ID", "PLATEGA_SECRET")
MAX_BYTES = 1024 * 1024


def read_pair(path: Path):
    """One stable, bounded file snapshot; no interpolation, duplicates or partial pairs."""
    try:
        # Do not follow a symlink or block on a FIFO.
        initial = path.lstat()
        if not stat.S_ISREG(initial.st_mode):
            raise ValueError
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0))
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "rb") as stream:
        before = os.fstat(stream.fileno())
        if not stat.S_ISREG(before.st_mode) or before.st_size > MAX_BYTES:
            raise ValueError
        raw = stream.read(MAX_BYTES + 1)
        after = os.fstat(stream.fileno())
    current = path.lstat()
    def stamp(s):
        return s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns
    if len(raw) > MAX_BYTES or stamp(initial) != stamp(before) or stamp(before) != stamp(after) or stamp(after) != stamp(current):
        raise ValueError
    found = {}
    for item in parse_stream(io.StringIO(raw.decode("utf-8-sig"))):
        if item.error:
            raise ValueError
        if item.key not in KEYS:
            continue
        value = (item.value or "").strip()
        if (item.key in found or not value or len(value) > 1024
                or not all(33 <= ord(c) <= 126 for c in value) or "${" in value):
            raise ValueError
        found[item.key] = value
    if not found:
        return None
    if set(found) != set(KEYS):
        raise ValueError
    return tuple(found[k] for k in KEYS)


def _freeze_legacy(con):
    # A legacy order without a verified merchant cannot safely be attributed to a different cashier.
    con.execute("INSERT OR IGNORE INTO payment_merchant_bindings(order_id, merchant_id)"
                " SELECT p.id, COALESCE(q.quoted_merchant_id, '') FROM payments p"
                " LEFT JOIN payment_sbp_quotes q ON q.order_id=p.id")


class LiveCredentials:
    def __init__(self, st, path: Path):
        self.st, self.path = st, path
        self.clients = {}
        self.ready = False
        self.verified_file_pair = None
        self.seen_file_pair = False
        self.last_notice = None
        self.last_attempt = None
        self.retry_after = 0.0
        self.lock = asyncio.Lock()
        # On first installation we cannot infer which cashier issued unquoted historical orders.
        with tx(st.con):
            _freeze_legacy(st.con)
        if st.platega is not None:
            self.clients[st.platega.merchant_id] = st.platega

    def _activate(self, client):
        st = self.st
        with tx(st.con):
            _freeze_legacy(st.con)
        # Keep previous merchants in RAM for callbacks/poll/refunds. Never persist their secrets.
        self.clients[client.merchant_id] = client
        st.platega = client
        st.settings.platega_merchant_id = client.merchant_id
        st.settings.platega_secret = client.secret
        self.ready = True

    async def _notice(self, code, message):
        if self.last_notice == code:
            return
        self.last_notice = code
        (log.info if code == "active" else log.warning)(message)
        callback = getattr(self.st, "on_platega_reload", None)
        if callback is not None:
            try:
                await asyncio.wait_for(callback(code, message), 10)
            except Exception:
                log.warning("Не удалось отправить уведомление об обновлении ключей Platega")

    async def refresh(self):
        async with self.lock:
            st = self.st
            try:
                pair = await asyncio.to_thread(read_pair, self.path)
                if pair is None:
                    if not self.seen_file_pair:
                        self.ready = st.platega is not None
                        return  # panel-only credentials retain their normal startup semantics
                    raise ValueError
                self.seen_file_pair = True
            except (OSError, ValueError, UnicodeError):
                self.seen_file_pair = True  # a broken file must never silently fall back to stale panel keys
                self.ready = False
                await self._notice("invalid", "Platega: пара ключей в .env отсутствует или некорректна. Новые платежи приостановлены.")
                return
            current = st.platega
            unchanged = current is not None and pair == (current.merchant_id, current.secret)
            if unchanged and self.verified_file_pair == pair:
                was_blocked = not self.ready
                self.ready = True
                self.last_attempt = None
                if was_blocked:
                    await self._notice("active", "Platega: действующая пара ключей восстановлена.")
                return
            initial = self.verified_file_pair is None and unchanged and self.last_notice is None
            self.ready = False
            if self.last_attempt == pair and time.monotonic() < self.retry_after:
                return
            self.last_attempt, self.retry_after = pair, time.monotonic() + 30
            candidate = Platega(*pair, st.settings.platega_base_url)
            try:
                code = await candidate.balance_probe()
                # A simultaneous save must not install an obsolete or half-written pair.
                if await asyncio.to_thread(read_pair, self.path) != pair:
                    return
            except (PlategaError, OSError, ValueError, UnicodeError):
                await self._notice("unavailable", "Platega: не удалось проверить новые ключи. Новые платежи приостановлены.")
                return
            if code == 401:
                await self._notice("rejected", "Platega не приняла пару ключей (HTTP 401). Проверь оба значения "
                                   "в .env. Новые платежи приостановлены.")
                return
            if code != 200:
                await self._notice("unavailable", f"Не удалось проверить ключи Platega (HTTP {code}). "
                                   "Новые платежи приостановлены до повторной проверки.")
                return
            if not unchanged:
                self._activate(candidate)
            self.verified_file_pair = pair
            self.ready = True
            self.last_attempt = None
            if not initial:
                self.last_notice = None
                await self._notice("active", "Platega: новая пара ключей из .env проверена и применена без перезапуска.")

    async def run(self):
        while True:
            try:
                await self.refresh()
            except Exception as exc:
                self.ready = False
                log.error("Ошибка обновления ключей Platega: %s", type(exc).__name__)
                await self._notice("internal", "Platega: ошибка применения ключей. Новые платежи приостановлены.")
            await asyncio.sleep(5)


async def refresh_checkout(st):
    live = getattr(st, "platega_live", None)
    if live is not None:
        try:
            await live.refresh()
        except Exception as exc:
            live.ready = False
            log.error("Ошибка обновления ключей Platega: %s", type(exc).__name__)
            await live._notice("internal", "Platega: ошибка применения ключей. Новые платежи приостановлены.")


def checkout_ready(st):
    live = getattr(st, "platega_live", None)
    return live is None or live.ready


def bind(st, order, provider):
    live = getattr(st, "platega_live", None)
    if live is not None:
        st.con.execute("INSERT INTO payment_merchant_bindings(order_id, merchant_id) VALUES (?,?)",
                       (order.id, provider.merchant_id))


def for_order(st, order):
    """Do not substitute the active merchant for a bound old order."""
    current = getattr(st, "platega", None)
    live = getattr(st, "platega_live", None)
    if live is None:
        return current
    row = st.con.execute("SELECT merchant_id FROM payment_merchant_bindings WHERE order_id=?",
                         (order.id,)).fetchone()
    if row is not None:
        return live.clients.get(row[0])
    quote = payments.quote_for(st.con, order.id)
    if quote and quote["quoted_merchant_id"]:
        return live.clients.get(quote["quoted_merchant_id"])
    return None
