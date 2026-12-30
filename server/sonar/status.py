"""Статус сервиса (SPEC §3.11): проверки раз в 5 минут, история в status_checks, сводка для /status."""
from __future__ import annotations

import asyncio
import os
import shutil
import sqlite3
import time
from dataclasses import dataclass
from urllib.parse import urlsplit

import aiohttp

from .db import now_ms

OK, PARTIAL, DOWN = "ok", "partial", "down"
SLOW_MS = 2000
TIMEOUT = aiohttp.ClientTimeout(total=5)
UA = {"User-Agent": "Sonar/0.1 (+https://try-sonar.ru)"}
MIN_FREE_BYTES = 100 * 1024 * 1024
# Диск контейнера: shutil.disk_usage видит весь диск хоста (сотни ГБ), а у нас лимит тарифа — считаем свои файлы.
DISK_QUOTA_MB = 2048            # тариф Velt (2026-11-22); другой — SONAR_DISK_QUOTA_MB в .env
DISK_SCAN_EVERY_S = 30 * 60     # обход папки — раз в полчаса: файлов в .venv тысячи, а vCPU — четверть
# Сервисы, которые проверяют сами устройства: с серверов Velt (Германия) Яндекс отвечает 451, а играет устройство со своего IP.
DEVICE_CHECKED = ("yandex",)
DEVICE_FRESH_MS = 20 * 60_000   # отчёт старше — устройство уже закрыли, не считаем


def _mb(n: float) -> str:
    return f"{n / 1024 ** 3:.1f} ГБ" if n >= 1024 ** 3 else f"{n / 1024 ** 2:.0f} МБ"


def dir_size(root) -> int:
    """Сколько байт занимают файлы под root (ссылки не идём, недоступное пропускаем)."""
    total, stack = 0, [str(root)]
    while stack:
        try:
            with os.scandir(stack.pop()) as it:
                for d in it:
                    try:
                        if d.is_dir(follow_symlinks=False):
                            stack.append(d.path)
                        elif d.is_file(follow_symlinks=False):
                            total += d.stat(follow_symlinks=False).st_size
                    except OSError:
                        continue
        except OSError:
            continue
    return total


# Платформы, которые Sonar ещё не подключил (решение владельца 2026-11-18; VK убран 2026-11-25): в статусе — видит ли их сервер.
# Лёгкий запрос без входа; в шапку статуса не идут (там только то, с чем Sonar работает сейчас).
# Apple Music: iTunes Search не проверяет разрешенный MusicKit-каталог Sonar.
# Проверяем каталог только при запросе пользователя /api/catalog, без фоновых проб.
EXTRA_PLATFORMS: dict[str, tuple[str, dict]] = {
    "youtube": ("https://music.youtube.com/", {}),
    "spotify": ("https://open.spotify.com/", {}),
}


class Throttled(Exception):
    def __init__(self, status: int):
        super().__init__(status)
        self.status = status


def _why(err: Exception) -> str:
    """Причина сбоя для владельца — коротко, без стека."""
    if isinstance(err, asyncio.TimeoutError):
        return f"не ответил за {int(TIMEOUT.total)} с"
    if isinstance(err, aiohttp.ClientConnectorError):
        return "нет соединения (DNS или сеть)"
    if isinstance(err, aiohttp.ClientError):
        return f"ошибка сети: {type(err).__name__}"
    return str(err)[:80] or type(err).__name__


@dataclass
class Item:
    key: str
    state: str
    ms: int | None = None
    note: str = ""
    target: str = ""  # что проверяли: хост и путь, без параметров (в них бывают ключи)


@dataclass(frozen=True)
class Change:
    """Смена ✅/⚠️/❌ у пункта — всё, что нужно для подробного сообщения в лог."""
    key: str
    old: str
    new: str
    now: Item                  # эта проверка как есть, до сглаживания
    recent: tuple[str, ...]    # состояния последних проверок, новые первыми
    bad_for_s: float | None    # сколько пункт уже не ✅ (для ✅ — сколько длился сбой); None — не знаем (сбой до запуска)
    last_issue: str            # что было не так в последней неудачной проверке


def _where(url: str) -> str:
    u = urlsplit(url)
    return (u.netloc + u.path).rstrip("/")


async def _http(session: aiohttp.ClientSession, url: str, **params) -> int:
    t = time.monotonic()
    async with session.get(url, params=params or None, headers=UA, timeout=TIMEOUT) as r:
        await r.read()
        if r.status >= 500:
            raise RuntimeError(f"HTTP {r.status}")
        if r.status in (403, 429):
            raise Throttled(r.status)
        if r.status >= 400:
            raise RuntimeError(f"HTTP {r.status}")  # капча Cloudflare / лимит — «с перебоями», не «недоступен»
    return int((time.monotonic() - t) * 1000)


class Status:
    def __init__(self, con: sqlite3.Connection, data_dir, settings, bot=None):
        self.con, self.data_dir, self.settings, self.bot = con, data_dir, settings, bot
        self.last: dict[str, Item] = {}
        self.on_change = None  # async (Change) — смена ✅/⚠️/❌ (сообщение в лог)
        self.bad_since: dict[str, float] = {}   # когда пункт перестал быть ✅ (time.time())
        self.last_issue: dict[str, str] = {}    # причина последней неудачной проверки
        self.checked_at = 0.0
        self.sampled_at_ms: int | None = None  # UTC, тот же замер, что сохранен в status_checks
        self._disk: tuple[float, int] = (0.0, 0)  # (когда считали, байт занято)

    # ---- проверки ----

    def _main(self) -> Item:
        t = time.monotonic()
        self.con.execute("SELECT 1").fetchone()
        return Item("main", OK, int((time.monotonic() - t) * 1000), target="база SQLite")

    def _used(self) -> int:
        """Занято в контейнере: всё рядом с data/ (код, .venv, база) — раз в полчаса."""
        at, used = self._disk
        if not used or time.monotonic() - at > DISK_SCAN_EVERY_S:
            used = dir_size(os.path.dirname(os.path.abspath(self.data_dir)))
            self._disk = (time.monotonic(), used)
        return used

    async def _storage(self) -> Item:
        self.con.execute("INSERT INTO kv (key, value) VALUES ('status:probe', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                         (str(now_ms()),))
        quota = int(os.getenv("SONAR_DISK_QUOTA_MB") or DISK_QUOTA_MB) * 1024 ** 2
        used = await asyncio.to_thread(self._used)
        # Свободно — меньшее из «лимит тарифа минус наше» и того, что реально осталось на диске хоста.
        free = max(0, min(quota - used, shutil.disk_usage(self.data_dir).free))
        db = sum(os.path.getsize(p) for p in (f"{self.settings.db_path}{x}" for x in ("", "-wal"))
                 if os.path.exists(p)) if getattr(self.settings, "db_path", None) else 0
        note = f"занято {_mb(used)} из {_mb(quota)}, свободно {_mb(free)}" + (f" · база {_mb(db)}" if db else "")
        state = OK if free > MIN_FREE_BYTES else PARTIAL if free > MIN_FREE_BYTES // 4 else DOWN
        return Item("storage", state, note=note, target="диск контейнера")

    async def _remote(self, session, key, url, **params) -> Item:
        where = _where(url)
        try:
            ms = await _http(session, url, **params)
            return Item(key, OK if ms < SLOW_MS else PARTIAL, ms,
                        "" if ms < SLOW_MS else f"медленно: {ms / 1000:.1f} с (норма — до {SLOW_MS // 1000} с)", where)
        except Throttled as t:
            why = "капча Cloudflare или запрет для серверов" if t.status == 403 else "лимит запросов"
            return Item(key, PARTIAL, note=f"HTTP {t.status} — {why}", target=where)
        except Exception as err:  # noqa: BLE001 — любая ошибка сети = сервис недоступен
            return Item(key, DOWN, note=_why(err), target=where)

    async def _telegram(self) -> Item:
        if not self.bot:
            return Item("telegram", DOWN, note="бот не запущен")
        t = time.monotonic()
        try:
            await self.bot.get_me()
            return Item("telegram", OK, int((time.monotonic() - t) * 1000), target="api.telegram.org · getMe")
        except Exception as err:  # noqa: BLE001
            return Item("telegram", DOWN, note=_why(err), target="api.telegram.org · getMe")

    def from_devices(self, service: str, now: int | None = None) -> Item | None:
        """Состояние сервиса по свежим отчётам устройств (`POST /api/status/report`); отчётов нет — None («нет данных»).
        Один плохой отчёт (VPN, чужая сеть) всех не ронял: ✅ — хоть у кого-то работает и не у большинства сбой;
        ⚠️ — есть и плохие, и хорошие или плох единственный; ❌ — ни у кого и плохих отчётов двое и больше."""
        now = now or now_ms()
        rows = self.con.execute("SELECT ok, ms, note FROM client_checks WHERE service = ? AND at >= ?",
                                (service, now - DEVICE_FRESH_MS)).fetchall()
        if not rows:
            return None
        good = [r for r in rows if r["ok"]]
        bad = len(rows) - len(good)
        ms = sorted(r["ms"] for r in good if r["ms"] is not None)
        median = ms[len(ms) // 2] if ms else None
        if good and bad == 0:
            return Item(service, OK, median, target="проверка с устройств")
        notes = [r["note"] for r in rows if not r["ok"] and r["note"]]
        why = f"у устройств: ✅ {len(good)} · ❌ {bad}" + (f" · {notes[0]}" if notes else "")
        if good:
            return Item(service, OK if len(good) > bad else PARTIAL, median, "" if len(good) > bad else why, "проверка с устройств")
        return Item(service, DOWN if bad >= 2 else PARTIAL, None, why, "проверка с устройств")

    async def check(self) -> dict[str, Item]:
        items = [self._main(), await self._storage(),
                 Item("bot", OK, target="процесс бота") if self.bot else Item("bot", DOWN, note="бот не запущен")]
        async with aiohttp.ClientSession() as s:
            jobs = [
                self._remote(s, "soundcloud", "https://soundcloud.com/"),
                self._remote(s, "lrclib", "https://lrclib.net/api/search", q="sonar"),
                self._remote(s, "genius", "https://genius.com/api/search/multi", q="sonar"),
                self._remote(s, "site", self.settings.site_url),
                self._telegram(),
                *(self._remote(s, k, url, **q) for k, (url, q) in EXTRA_PLATFORMS.items()),
            ]
            if self.settings.public_url:
                jobs.append(self._remote(s, "proxy", f"{self.settings.public_url}/api/health"))
            items += await asyncio.gather(*jobs)
        items += [i for i in (self.from_devices(k) for k in DEVICE_CHECKED) if i is not None]
        # «Основной» в мс для всех: ответ сервера снаружи через туннель, если он жив; иначе — запрос к БД.
        proxy = next((i for i in items if i.key == "proxy"), None)
        if proxy and proxy.state == OK and proxy.ms is not None:
            items[0] = Item("main", items[0].state, proxy.ms, target=proxy.target)
        # Медиа = живы ли сервисы, из которых играет музыка. Яндекс — по отчётам устройств; данных нет — смотрим только SoundCloud.
        core = [i for i in items if i.key in ("soundcloud", "yandex")]
        if all(i.state == OK for i in core):
            media = OK
        elif all(i.state == DOWN for i in core):
            media = DOWN
        else:
            media = PARTIAL
        bad = [f"{x.key}: {x.note}" for x in core if x.state != OK and x.note]
        target = "SoundCloud + Яндекс (по устройствам)" if len(core) > 1 else "SoundCloud (Яндекс — нет данных с устройств)"
        items.append(Item("media", media, max((i.ms or 0) for i in core) or None, "; ".join(bad), target))
        ts = now_ms()
        self.con.executemany("INSERT INTO status_checks (ts, item, state, ms) VALUES (?,?,?,?)",
                             [(ts, i.key, i.state, i.ms) for i in items])
        self.con.execute("DELETE FROM status_checks WHERE ts < ?", (ts - 30 * 86400_000,))
        new = {i.key: self.smooth_at(i, ts) for i in items}
        changes = self._changes({i.key: i for i in items}, new, time.time())
        if self.on_change:
            for c in changes:
                try:
                    await self.on_change(c)
                except Exception:  # noqa: BLE001
                    pass
        self.last = new
        self.sampled_at_ms = ts
        self.checked_at = time.monotonic()
        return self.last

    def _recent(self, key: str, at: int) -> tuple[str, ...]:
        rows = self.con.execute("SELECT state FROM status_checks WHERE item = ? AND ts <= ? ORDER BY ts DESC LIMIT 3", (key, at)).fetchall()
        return tuple(r["state"] for r in rows)

    def smooth_at(self, item: Item, at: int) -> Item:
        """⚠️ — если упала 1–2 из последних 3, ❌ — если 3 подряд (SPEC §3.11)."""
        downs = sum(s == DOWN for s in self._recent(item.key, at))  # текущая проверка уже записана
        state = DOWN if downs >= 3 else PARTIAL if downs else item.state
        return Item(item.key, state, item.ms, item.note, item.target)

    def _changes(self, raw: dict[str, Item], new: dict[str, Item], now: float) -> list[Change]:
        """Что сменилось с прошлой проверки; заодно помнит причину сбоя и с какого момента он идёт."""
        issues = {k: i.note or ("недоступен" if i.state == DOWN else "с перебоями") for k, i in raw.items() if i.state != OK}
        self.last_issue = {**self.last_issue, **issues}
        out = []
        for k, i in new.items():
            old = self.last.get(k)
            if old is None or old.state == i.state:
                continue
            since = self.bad_since.get(k)
            out.append(Change(k, old.state, i.state, raw.get(k, i), self._recent(k, now_ms()),
                              now - since if since is not None else None, self.last_issue.get(k, "")))
            if old.state == OK:
                self.bad_since = {**self.bad_since, k: now}
            elif i.state == OK:
                self.bad_since = {x: t for x, t in self.bad_since.items() if x != k}
        return out

    async def current(self, max_age_s: int = 60) -> dict[str, Item]:
        if not self.last or time.monotonic() - self.checked_at > max_age_s:
            await self.check()
        return self.last

    def never_ok(self, at: int | None = None) -> set[str]:
        """Пункты, которые ещё ни разу не работали (сайт и туннель до запуска) — «не настроен»."""
        rows = self.con.execute("SELECT item, MAX(state = 'ok') AS ever FROM status_checks"
                                " WHERE ts <= ? GROUP BY item", (now_ms() if at is None else at,)).fetchall()
        return {r["item"] for r in rows if not r["ever"]}

    def uptime(self, at: int | None = None) -> float | None:
        at = now_ms() if at is None else at
        r = self.con.execute("SELECT COUNT(*) AS n, SUM(state = 'ok') AS ok FROM status_checks WHERE item = 'main'"
                             " AND ts > ? AND ts <= ?", (at - 30 * 86400_000, at)).fetchone()
        return None if not r["n"] else r["ok"] * 100 / r["n"]

    async def loop(self, every_s: int = 300) -> None:
        while True:
            try:
                await self.check()
            except Exception:  # noqa: BLE001 — проверка не должна ронять бота
                pass
            await asyncio.sleep(every_s)
