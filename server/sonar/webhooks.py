"""Вебхуки (docs/PACK_2.md §8, API.md «Вебхуки»): пользователь вписывает URL — сервер шлёт POST на событие.

События: `track.started` (смена трека в `PUT /player/state`), `track.liked` (новый лайк трека в `sync.push`), `test`.
Безопасность — сервер ходит на чужой адрес по просьбе пользователя, поэтому:
- только `https://`, без логина в адресе; IP в адресе и все адреса из DNS проверяются — loopback, частные, link-local,
  CGNAT, metadata (169.254.169.254), multicast и зарезервированные запрещены, IPv6-обёртки IPv4 разворачиваются;
- DNS разрешает свой резолвер (`SafeResolver`) прямо при соединении — подключаемся к тому, что проверили, подмена
  DNS между проверкой и соединением не проходит; редиректы не следуем (3xx — неудача);
- таймаут 5 с, ответ читаем не дальше 1 КБ, тело запроса — не больше 4 КБ;
- подпись `X-Sonar-Signature: sha256=<HMAC-SHA256 тела>`; секрет показывается один раз при создании, в базе — шифром
  Fernet (для HMAC он нужен целиком, хэш не годится);
- сам адрес (в нём ключ получателя, у Discord — токен) тоже шифром Fernet (`url_enc`), открытая колонка `url` пуста;
  в ответах API — только маска `https://хост/.../хвост` (`mask_url`);
- ответ не распаковываем (`Accept-Encoding: identity`, `auto_decompress=False`) — сжатая «бомба» не раздует память;
- хосты вида `127.1` / `0x7f.1` / `0177.0.0.1` (система поймёт их как IP) — отказ;
- не больше 3 вебхуков на человека; очередь в памяти: 3 повтора через 1 / 10 / 60 с, 20 неудач подряд — вебхук
  выключается (`enabled = 0`), клиент показывает плашку; на один вебхук — не больше 5 доставок в очереди, повтор
  `track.started` бросаем, если трек уже сменился;
- «Проверить» — раз в 10 с на вебхук и не чаще 6 раз в минуту на человека.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import ipaddress
import json
import logging
import secrets
import socket
import sqlite3
import time
from dataclasses import dataclass
from typing import Awaitable, Callable
from urllib.parse import urlsplit

import aiohttp
from aiohttp.abc import AbstractResolver, ResolveResult
from cryptography.fernet import InvalidToken

from . import shares
from .db import now_ms

log = logging.getLogger("sonar.webhooks")

EVENTS = ("track.started", "track.liked")
TEST = "test"
MAX_PER_USER = 3
URL_MAX = 500
BODY_MAX = 4096
TIMEOUT_S = 5
READ_MAX = 1024
RETRY_S = (1, 10, 60)
FAILS_OFF = 20
MAX_PENDING = 200
MAX_PENDING_PER_HOOK = 5
TEST_GAP_S = 10
TEST_PER_MIN = 6
ERROR_MAX = 200
SECRET_PREFIX = "whsec_"
UNREADABLE_MASK = "https://hidden/..."   # адрес не расшифровался (сменился ключ Fernet): наружу — заглушка
UNREADABLE_ERROR = "Адрес не прочитать — добавь вебхук заново"

_NAT64 = ipaddress.ip_network("64:ff9b::/96")
_CGNAT = ipaddress.ip_network("100.64.0.0/10")
_LOCAL_SUFFIXES = (".localhost", ".local", ".internal", ".lan", ".home.arpa")
_DISCORD_HOSTS = ("discord.com", "discordapp.com", "ptb.discord.com", "canary.discord.com")

# Ссылка трека в сервисе — по ref (у SoundCloud в ref число, ссылку берём из карточки клиента).
_SERVICE_URL = {"ym": "https://music.yandex.ru/track/{}", "yt": "https://music.youtube.com/watch?v={}",
                "sp": "https://open.spotify.com/track/{}"}


class WebhookError(ValueError):
    """Текст для 400: адрес не годится."""


class Blocked(OSError):
    """Адрес из DNS — внутренний: соединение не открываем."""


@dataclass(frozen=True)
class Result:
    status: int          # HTTP-код ответа, 0 — до ответа не дошло
    error: str | None    # None — успех (2xx)

    @property
    def ok(self) -> bool:
        return self.error is None


# ---- адреса ----

def ip_blocked(addr: str) -> bool:
    """Нельзя ли слать на этот IP. IPv6-обёртки IPv4 (mapped, 6to4, NAT64) разворачиваются и проверяются как IPv4."""
    try:
        ip = ipaddress.ip_address(addr.split("%", 1)[0])
    except ValueError:
        return True
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped:
            ip = ip.ipv4_mapped
        elif ip.sixtofour:
            ip = ip.sixtofour
        elif ip in _NAT64:
            ip = ipaddress.IPv4Address(int(ip) & 0xFFFFFFFF)
        elif ip.teredo:
            return True
    return (not ip.is_global or ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast
            or ip.is_reserved or ip.is_unspecified or ip in _CGNAT)


def _is_ip(host: str) -> bool:
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        return False


def _numeric_host(host: str) -> bool:
    """Хост, который `getaddrinfo` поймёт как IP, хотя это не строгая запись: `127.1`, `2130706433`, `0x7f.0.0.1`."""
    last = host.rsplit(".", 1)[-1].lower()
    return last.isdigit() or last.startswith("0x") or host.lower().startswith("0x")


def check_url(url) -> str:
    """Чистый адрес или WebhookError. DNS здесь не трогаем — его проверяет `SafeResolver` при каждой отправке."""
    if not isinstance(url, str):
        raise WebhookError("Нужен адрес — строка")
    url = url.strip()
    if not url or len(url) > URL_MAX:
        raise WebhookError(f"Адрес — до {URL_MAX} символов")
    if any(c.isspace() or ord(c) < 32 or ord(c) == 127 for c in url):
        raise WebhookError("В адресе пробелы или управляющие символы")
    parts = urlsplit(url)
    if parts.scheme.lower() != "https":
        raise WebhookError("Только https://")
    if parts.username is not None or parts.password is not None:
        raise WebhookError("Логин и пароль в адресе не нужны — для проверки есть подпись")
    host = (parts.hostname or "").rstrip(".")
    if not host:
        raise WebhookError("В адресе нет сервера")
    try:
        parts.port
    except ValueError:
        raise WebhookError("Неверный порт") from None
    if _is_ip(host):
        if ip_blocked(host):
            raise WebhookError("Внутренние адреса нельзя")
    elif _numeric_host(host):
        raise WebhookError("Странная запись IP — напиши адрес обычным видом")
    elif host == "localhost" or host.endswith(_LOCAL_SUFFIXES) or "." not in host:
        raise WebhookError("Внутренние адреса нельзя")
    return url


def is_discord(url: str) -> bool:
    p = urlsplit(url)
    return (p.hostname or "").lower() in _DISCORD_HOSTS and p.path.startswith("/api/webhooks/")


Lookup = Callable[[str, int, int], Awaitable[list[str]]]


async def system_lookup(host: str, port: int, family: int) -> list[str]:
    infos = await asyncio.get_running_loop().getaddrinfo(host, port, family=family, type=socket.SOCK_STREAM)
    return [info[4][0] for info in infos]


class SafeResolver(AbstractResolver):
    """DNS для aiohttp: хоть один внутренний адрес в ответе — отказ целиком (иначе соединится с ним при переборе)."""

    def __init__(self, lookup: Lookup = system_lookup):
        self.lookup = lookup
        self.blocked = False

    async def resolve(self, host: str, port: int = 0, family: int = socket.AF_INET) -> list[ResolveResult]:
        addrs = await self.lookup(host, port, family)
        if not addrs:
            raise OSError(f"{host}: нет адресов")
        if any(ip_blocked(a) for a in addrs):
            self.blocked = True
            raise Blocked(f"{host}: внутренний адрес")
        return [ResolveResult(hostname=host, host=a, port=port,
                              family=socket.AF_INET6 if ":" in a else socket.AF_INET,
                              proto=0, flags=socket.AI_NUMERICHOST) for a in addrs]

    async def close(self) -> None:
        return None


def _short(text: str) -> str:
    return " ".join(text.split())[:ERROR_MAX]


async def send(url: str, body: bytes, headers: dict[str, str], *, lookup: Lookup = system_lookup,
               timeout: float = TIMEOUT_S) -> Result:
    """Один POST. Не бросает: всё, что пошло не так, — в `Result.error`."""
    try:
        check_url(url)
    except WebhookError as err:
        return Result(0, str(err))
    resolver = SafeResolver(lookup)
    connector = aiohttp.TCPConnector(resolver=resolver, use_dns_cache=False, force_close=True)
    try:
        async with aiohttp.ClientSession(connector=connector, trust_env=False, auto_decompress=False,
                                         timeout=aiohttp.ClientTimeout(total=timeout)) as http:
            async with http.post(url, data=body, headers=headers, allow_redirects=False) as resp:
                await resp.content.read(READ_MAX)  # больше 1 КБ не читаем — ответ нам не нужен
                if 200 <= resp.status < 300:
                    return Result(resp.status, None)
                if 300 <= resp.status < 400:
                    return Result(resp.status, "Редирект — по редиректам не ходим")
                return Result(resp.status, f"Ответ {resp.status}")
    except asyncio.TimeoutError:
        return Result(0, f"Не ответил за {timeout:g} с")
    except Exception as err:  # noqa: BLE001 — любая сетевая ошибка = неудачная доставка
        if resolver.blocked:
            return Result(0, "Адрес ведёт во внутреннюю сеть")
        return Result(0, _short(f"Не соединился: {type(err).__name__}"))


# ---- тело ----

def _track_url(ref: str, card: dict) -> str | None:
    service, _, ident = ref.partition(":")
    if service in _SERVICE_URL and shares.ID_RE[service].fullmatch(ident):
        return _SERVICE_URL[service].format(ident)
    u = card.get("url")
    return u if isinstance(u, str) and u.startswith("https://") and len(u) <= URL_MAX else None


def track_json(card) -> dict | None:
    """Карточка трека клиента → поле `track` тела. Нет ref или названия — None."""
    if not isinstance(card, dict) or not isinstance(card.get("ref"), str) or len(card["ref"]) > 200:
        return None
    title = shares._clip(card.get("title"))
    if not title:
        return None
    ref = card["ref"]
    d = card.get("duration_ms")
    cover = card.get("cover_url")
    return {"ref": ref, "title": title, "artist": shares._clip(card.get("artist")),
            "cover_url": cover if isinstance(cover, str) and cover.startswith("https://") and len(cover) <= URL_MAX else None,
            "duration_ms": round(d) if isinstance(d, (int, float)) and not isinstance(d, bool) and 0 < d < 86_400_000 else None,
            "url": _track_url(ref, card)}


_DISCORD_FOOTER = {"track.started": "Sonar · сейчас играет", "track.liked": "Sonar · в Любимых"}


def _discord(event: str, username: str, track: dict | None) -> dict:
    if event == TEST or track is None:
        return {"username": "Sonar", "content": f"Sonar: вебхук работает (@{username})"}
    embed: dict = {"title": track["title"][:256], "footer": {"text": f"{_DISCORD_FOOTER.get(event, 'Sonar')} · @{username}"}}
    if track["artist"]:
        embed["description"] = track["artist"]
    if track["url"]:
        embed["url"] = track["url"]
    if track["cover_url"]:
        embed["thumbnail"] = {"url": track["cover_url"]}
    return {"username": "Sonar", "embeds": [embed]}


def body(event: str, username: str, track: dict | None, *, discord: bool = False, at: int | None = None) -> bytes:
    """Тело POST ≤ 4 КБ. Не влезло — сначала теряет обложку и ссылку."""
    def build(t: dict | None) -> bytes:
        data = _discord(event, username, t) if discord else \
            {"event": event, "at": at or now_ms(), "user": {"username": username}, **({"track": t} if t else {})}
        return json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()

    raw = build(track)
    if len(raw) > BODY_MAX and track:
        raw = build({**track, "cover_url": None, "url": None})
    if len(raw) > BODY_MAX:
        raw = build(None)
    return raw


def sign(secret: str, raw: bytes) -> str:
    return "sha256=" + hmac.new(secret.encode(), raw, hashlib.sha256).hexdigest()


def headers(event: str, secret: str, raw: bytes) -> dict[str, str]:
    return {"Content-Type": "application/json", "User-Agent": "Sonar-Webhook/1", "Accept-Encoding": "identity",
            "X-Sonar-Event": event, "X-Sonar-Signature": sign(secret, raw)}


# ---- хранение ----

def _events(raw) -> list[str]:
    if not isinstance(raw, list) or not raw or not all(isinstance(e, str) for e in raw):
        raise WebhookError("Выбери хотя бы одно событие")
    bad = [e for e in raw if e not in EVENTS]
    if bad:
        raise WebhookError(f"Неизвестное событие: {bad[0][:40]}")
    return [e for e in EVENTS if e in raw]


def mask_url(url: str) -> str:
    """Адрес для ответов API: схема, хост и последние 4 символа пути (`https://discord.com/.../abcd`). В адресе Discord
    и Home Assistant — ключ получателя, целиком его наружу не отдаём. Три точки ASCII, не «…»: клиенты разбирают
    маску как адрес (`new URL`), а «…» превратилось бы в `%E2%80%A6`."""
    p = urlsplit(url)
    rest = p.path + (f"?{p.query}" if p.query else "")
    tail = rest[-4:] if len(rest) >= 16 else ""
    return f"https://{p.netloc}/..." + (f"/{tail}" if tail else "")


def public(r: sqlite3.Row, url: str | None) -> dict:
    """Вебхук для клиента — без секрета и с замаскированным адресом (`url` — открытый, из `Webhooks._url`; None — адрес
    не расшифровать: заглушка и `discord: False`, список не падает)."""
    return {"id": r["id"], "url": mask_url(url) if url else UNREADABLE_MASK, "events": r["events"].split(",") if r["events"] else [],
            "enabled": bool(r["enabled"]), "fails": r["fails"], "last_status": r["last_status"],
            "last_error": r["last_error"], "last_at": r["last_at"], "created_at": r["created_at"],
            "discord": bool(url) and is_discord(url)}


class LimitReached(Exception):
    pass


class TooSoon(Exception):
    """«Проверить» нажали слишком часто."""


class Webhooks:
    """Хранение и доставка. `send` и `sleep` подменяются в тестах."""

    def __init__(self, con: sqlite3.Connection, fernet, *, lookup: Lookup = system_lookup,
                 sleep: Callable[[float], Awaitable[None]] = asyncio.sleep, encrypt_old: bool = True):
        self.con = con
        self.fernet = fernet
        self.lookup = lookup
        self.sleep = sleep
        self.pending: set[asyncio.Task] = set()
        self.per_hook: dict[str, int] = {}          # доставок в очереди на вебхук
        self.started_seq: dict[str, int] = {}       # номер последнего track.started на вебхук
        self.tests: dict[str, list[float]] = {}     # время «Проверить» по пользователю
        self.hook_tests: dict[str, float] = {}      # последнее «Проверить» по вебхуку
        if encrypt_old:   # ключ временный (не из настроек) — открытые адреса не трогаем: после рестарта их не прочесть
            self.encrypt_old_urls()

    def encrypt_old_urls(self) -> int:
        """Миграция: адреса, записанные открытыми (колонка `url`), — в `url_enc`, открытую колонку очищаем. Идемпотентно:
        строки без открытого адреса не трогаем. → сколько строк перешифровано."""
        rows = self.con.execute("SELECT id, url FROM webhooks WHERE url != '' AND url_enc IS NULL").fetchall()
        for r in rows:
            self.con.execute("UPDATE webhooks SET url_enc = ?, url = '' WHERE id = ?",
                             (self.fernet.encrypt(r["url"].encode()).decode(), r["id"]))
        # url_enc уже есть, а открытый адрес остался (прерванная миграция) — просто очищаем
        self.con.execute("UPDATE webhooks SET url = '' WHERE url != '' AND url_enc IS NOT NULL")
        return len(rows)

    def _url(self, r: sqlite3.Row) -> str | None:
        """Полный адрес — только для отправки и разбора; наружу он не идёт. Ещё не зашифрованный (открытая колонка) — как
        есть; не расшифровался (другой ключ Fernet) или пуст — None."""
        if r["url_enc"] is None:
            return r["url"] or None
        try:
            return self.fernet.decrypt(r["url_enc"].encode()).decode()
        except InvalidToken:
            return None

    # -- список --

    def list(self, user_id: str) -> list[dict]:
        rows = self.con.execute("SELECT * FROM webhooks WHERE user_id = ? ORDER BY created_at", (user_id,))
        return [public(r, self._url(r)) for r in rows]

    def create(self, user_id: str, url, events) -> tuple[dict, str]:
        """→ (вебхук, секрет). Секрет отдаётся только здесь."""
        clean = check_url(url)
        evs = _events(events)
        n = self.con.execute("SELECT COUNT(*) FROM webhooks WHERE user_id = ?", (user_id,)).fetchone()[0]
        if n >= MAX_PER_USER:
            raise LimitReached()
        secret = SECRET_PREFIX + secrets.token_urlsafe(24)
        hook_id = secrets.token_hex(8)
        self.con.execute("INSERT INTO webhooks (id, user_id, url, url_enc, secret_enc, events, enabled, fails, created_at)"
                         " VALUES (?,?,'',?,?,?,1,0,?)",
                         (hook_id, user_id, self.fernet.encrypt(clean.encode()).decode(),
                          self.fernet.encrypt(secret.encode()).decode(), ",".join(evs), now_ms()))
        return self.get(user_id, hook_id), secret

    def get(self, user_id: str, hook_id: str) -> dict | None:
        r = self.con.execute("SELECT * FROM webhooks WHERE id = ? AND user_id = ?", (hook_id, user_id)).fetchone()
        return public(r, self._url(r)) if r else None

    def delete(self, user_id: str, hook_id: str) -> bool:
        return self.con.execute("DELETE FROM webhooks WHERE id = ? AND user_id = ?", (hook_id, user_id)).rowcount == 1

    def _secret(self, r: sqlite3.Row) -> str | None:
        try:
            return self.fernet.decrypt(r["secret_enc"].encode()).decode()
        except InvalidToken:
            return None

    def _username(self, user_id: str) -> str:
        r = self.con.execute("SELECT username FROM users WHERE id = ?", (user_id,)).fetchone()
        return r["username"] if r else ""

    def _record(self, hook_id: str, res: Result, *, delivery_done: bool) -> None:
        """Итог: успех — счётчик неудач с нуля; неудача после всех повторов — +1, на 20-й вебхук выключается."""
        now = now_ms()
        if res.ok:
            self.con.execute("UPDATE webhooks SET fails = 0, last_status = ?, last_error = NULL, last_at = ? WHERE id = ?",
                             (res.status, now, hook_id))
        elif delivery_done:
            self.con.execute("UPDATE webhooks SET fails = fails + 1, enabled = CASE WHEN fails + 1 >= ? THEN 0 ELSE enabled END,"
                             " last_status = ?, last_error = ?, last_at = ? WHERE id = ?",
                             (FAILS_OFF, res.status, res.error, now, hook_id))

    async def _send(self, r: sqlite3.Row, event: str, track: dict | None) -> Result | None:
        """None — адрес или секрет не расшифровать: пропускаем с записью в журнал."""
        url, secret = self._url(r), self._secret(r)
        if not url or secret is None:
            log.warning("вебхуки: %s не расшифровать (другой ключ Fernet?), %s пропущен", r["id"], event)
            return None
        raw = body(event, self._username(r["user_id"]), track, discord=is_discord(url))
        return await send(url, raw, headers(event, secret, raw), lookup=self.lookup)

    # -- доставка --

    def _stale(self, hook_id: str, event: str, seq: int | None) -> bool:
        return event == "track.started" and seq is not None and self.started_seq.get(hook_id, seq) != seq

    async def deliver(self, hook_id: str, event: str, track: dict | None, seq: int | None = None) -> Result:
        """Попытка и до трёх повторов (1 / 10 / 60 с). Удалили или выключили между попытками — перестаём; для
        `track.started` перестаём и когда уже заиграл следующий трек (`seq` устарел) — старое «сейчас играет» не нужно."""
        res = Result(0, "Не отправлено")
        for attempt in range(len(RETRY_S) + 1):
            if attempt and self._stale(hook_id, event, seq):
                return res
            r = self.con.execute("SELECT * FROM webhooks WHERE id = ? AND enabled = 1", (hook_id,)).fetchone()
            if r is None:
                return res
            sent = await self._send(r, event, track)
            if sent is None:
                return res   # не читается — повторы и счётчик неудач не нужны
            res = sent
            if res.ok:
                self._record(hook_id, res, delivery_done=True)
                return res
            if attempt < len(RETRY_S):
                await self.sleep(RETRY_S[attempt])
        self._record(hook_id, res, delivery_done=True)
        return res

    def _test_allowed(self, user_id: str, hook_id: str) -> bool:
        now = time.monotonic()
        recent = [t for t in self.tests.get(user_id, []) if now - t < 60]
        if len(recent) >= TEST_PER_MIN or now - self.hook_tests.get(hook_id, -TEST_GAP_S) < TEST_GAP_S:
            self.tests[user_id] = recent
            return False
        self.tests[user_id] = recent + [now]
        self.hook_tests[hook_id] = now
        return True

    async def test(self, user_id: str, hook_id: str) -> Result | None:
        """«Проверить»: одна попытка сразу, без повторов. Удача включает выключенный вебхук обратно. Слишком часто —
        `TooSoon` (иначе кнопкой можно долбить чужой адрес)."""
        r = self.con.execute("SELECT * FROM webhooks WHERE id = ? AND user_id = ?", (hook_id, user_id)).fetchone()
        if r is None:
            return None
        if not self._test_allowed(user_id, hook_id):
            raise TooSoon()
        res = await self._send(r, TEST, None) or Result(0, UNREADABLE_ERROR)
        now = now_ms()
        if res.ok:
            self.con.execute("UPDATE webhooks SET enabled = 1, fails = 0, last_status = ?, last_error = NULL, last_at = ?"
                             " WHERE id = ?", (res.status, now, hook_id))
        else:
            self.con.execute("UPDATE webhooks SET last_status = ?, last_error = ?, last_at = ? WHERE id = ?",
                             (res.status, res.error, now, hook_id))
        return res

    def emit(self, user_id: str, event: str, card) -> int:
        """Событие из обработчика запроса: доставка — фоном, ответ клиенту не ждёт. → сколько вебхуков позвали."""
        try:
            track = track_json(card)
            if track is None:
                return 0
            loop = asyncio.get_running_loop()
            ids = [r["id"] for r in self.con.execute(
                "SELECT id, events FROM webhooks WHERE user_id = ? AND enabled = 1", (user_id,))
                if event in r["events"].split(",")]
            started = 0
            for hook_id in ids:
                if len(self.pending) >= MAX_PENDING:
                    log.warning("вебхуки: очередь полна (%d), событие %s пропущено", len(self.pending), event)
                    break
                if self.per_hook.get(hook_id, 0) >= MAX_PENDING_PER_HOOK:
                    continue   # этот адрес и так не успевает — копить события на него не будем
                seq = None
                if event == "track.started":
                    seq = self.started_seq.get(hook_id, 0) + 1
                    self.started_seq[hook_id] = seq
                self.per_hook[hook_id] = self.per_hook.get(hook_id, 0) + 1
                task = loop.create_task(self._safe(hook_id, event, track, seq))
                self.pending.add(task)
                task.add_done_callback(self.pending.discard)
                started += 1
            return started
        except Exception:  # noqa: BLE001 — вебхук не должен ронять синк и плеер
            log.exception("вебхуки: не поставил %s в очередь", event)
            return 0

    async def _safe(self, hook_id: str, event: str, track: dict, seq: int | None) -> None:
        try:
            await self.deliver(hook_id, event, track, seq)
        except Exception:  # noqa: BLE001
            log.exception("вебхуки: доставка %s упала", hook_id)
        finally:
            left = self.per_hook.get(hook_id, 1) - 1
            if left > 0:
                self.per_hook[hook_id] = left
            else:
                self.per_hook.pop(hook_id, None)


async def resolve_check(url: str, lookup: Lookup = system_lookup) -> None:
    """Проверка при создании: сервер находится в DNS и не ведёт внутрь. При отправке DNS проверяется заново."""
    parts = urlsplit(url)
    host = (parts.hostname or "").rstrip(".")
    if _is_ip(host):
        return
    try:
        addrs = await asyncio.wait_for(lookup(host, parts.port or 443, socket.AF_UNSPEC), TIMEOUT_S)
    except (OSError, asyncio.TimeoutError):
        raise WebhookError("Сервер не найден — проверь адрес") from None
    if not addrs:
        raise WebhookError("Сервер не найден — проверь адрес")
    if any(ip_blocked(a) for a in addrs):
        raise WebhookError("Адрес ведёт во внутреннюю сеть")
