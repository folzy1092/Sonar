"""Текст песни для страницы трека сайта (PACK_3 §4, API.md «Текст для страницы трека»): `GET /api/public/lyrics`.

Сайт сам спрашивает lrclib (синхронный текст — караоке); не нашлось — спрашивает сервер. Порядок здесь:
свой текст из админки «для всех» (`lyrics_overrides`, scope `all`) → Genius (поиск + страница песни). Подбор Genius —
порт ПК `windows/src-tauri/src/lyrics/genius.rs` (**правила менять в обоих местах**): песня берётся, только если её
исполнитель совпадает с нашим (или с фитом из названия), а название похоже (≥ 0.8).

Бережём Genius: найденное и промахи — в `public_lyrics_cache` (промах — сутки), в Genius не больше одного поиска за раз
на весь сервер, Cloudflare «я не робот» — строка `diag` в журнал и пауза 30 минут (все отвечают «нет текста»).
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
import sqlite3
import time
from collections.abc import Awaitable, Callable
from html.parser import HTMLParser

from . import lyrics
from .db import tx

log = logging.getLogger("sonar.public_lyrics")

USER_AGENT = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
              "Chrome/124.0 Safari/537.36")
GENIUS = "https://genius.com/"
SEARCH_URL = "https://genius.com/api/search/multi"
MIN_TITLE = 0.8
PER_PAGE = 5
FETCH_TIMEOUT_S = 12
BODY_MAX = 3 * 1024 * 1024          # страница песни Genius ~1 МБ
PLAIN_MAX = 64 * 1024
FIELD_MAX = 200                      # исполнитель и название в запросе
HIT_TTL_MS = 30 * 86_400_000
MISS_TTL_MS = 86_400_000
PRUNE_EVERY_S = 3600
CF_PAUSE_S = 30 * 60
# очередь к замку + весь поиск в Genius укладываются в срок сайта (SERVER_LYRICS_TIMEOUT_MS = 20 с)
LOCK_WAIT_S = 6
SEARCH_BUDGET_S = 12
CACHE_MAX_ROWS = 3000               # предел кэша: тексты ~3 КБ, диск Velt — 2 ГБ

# (url, query) → (HTTP-код, тело, Cloudflare требует проверку)
Fetch = Callable[[str, dict], Awaitable[tuple[int, str, bool]]]


class GeniusError(Exception):
    """Genius не ответил толком — не кэшируем как «нет текста»."""


class CloudflareBlock(GeniusError):
    """Cloudflare перед Genius просит «я не робот»."""


# ---- разбор названий: как ПК lyrics/mod.rs и lyrics/genius.rs ----

SECTION = re.compile(r"^\[[^\]]*\]$")
ALL_BRACKETS = re.compile(r"\s*[(\[][^)\]]*[)\]]|\s+(?i:feat|ft)\.?\s.*$")
FEAT_TAIL = re.compile(r"(?i)\s+(?:\+|&|x|w/|with)\s+.*$")
# «A, B», «A & B», «A x B», «A feat. B», «A и B» — первый исполнитель (mod.rs ARTIST_SPLIT)
FIRST_SPLIT = re.compile(r"(?i)\s*,\s*|\s+(?:&|feat\.?|ft\.?|x\+?|\+|×|и|and|with|w/)\s+")
# все имена исполнителей из строки Genius (genius.rs ARTIST_SPLIT)
NAMES_SPLIT = re.compile(r"(?i)\s*(?:[,&+()]|\b(?:feat|ft)\b\.?|\b(?:x|and|with|и)\b)\s*")
TITLE_NOISE = re.compile(r"(?i)\s*[(\[][^)\]]*(?:prod|feat|ft\.|official|video|audio|lyric|remaster)[^)\]]*[)\]]"
                         r"|\s+(?:feat|ft)\.?\s.*$")
ANY_BRACKETS = re.compile(r"\s*[(\[][^)\]]*[)\]]")
FEAT_CREDIT = re.compile(r"(?i)\b(?:feat|ft)\b\.?\s+([^()\[\],&+]+)")
FEAT_SPLIT = re.compile(r"(?i)\s+(?:\+|&|w/|feat\.?|ft\.?)\s*")
FEAT_HEAD = re.compile(r"(?i)^(?:\+|&|w/|feat\.?|ft\.?)\s*(\S+)\s+")
EMOTICON = re.compile(r"^(?:[:;=8][-'^]?[()\[\]DdPpOo3|/*]+|<3+|x[Dd]+|\^[_.-]?\^|T_T)$")
JOINERS = ("+", "&", "w/")


def norm(s: str) -> str:
    """Для сравнения: нижний регистр, без знаков, ё → е."""
    return "".join(c for c in s.lower().replace("ё", "е") if c.isalnum())


def similarity(a: str, b: str) -> float:
    """Похожесть 0..1 как difflib.ratio: 2·LCS / сумма длин."""
    if not a and not b:
        return 1.0
    prev = [0] * (len(b) + 1)
    for x in a:
        cur = [0] * (len(b) + 1)
        for j, y in enumerate(b):
            cur[j + 1] = prev[j] + 1 if x == y else max(prev[j + 1], cur[j])
        prev = cur
    return 2.0 * prev[len(b)] / (len(a) + len(b))


def first_artist(artist: str) -> str:
    return FIRST_SPLIT.split(artist)[0].strip()


def artist_names(text: str) -> set[str]:
    return {n for n in (norm(p) for p in NAMES_SPLIT.split(text) if p) if n}


def _pictograph(c: str) -> bool:
    u = ord(c)
    return 0x1F000 <= u <= 0x1FAFF or 0x2190 <= u <= 0x2BFF or 0x2600 <= u <= 0x27BF or u in (0xFE0F, 0x200D)


def keyword_title(title: str) -> tuple[str, str, list[str]]:
    """Название без мусора SoundCloud: (ключевые слова, ядро без фитов, фиты).
    «+ elox1m PAGER =( #2016» → («elox1m PAGER», «PAGER», [«elox1m»])."""
    feats = [m.group(1).strip() for m in FEAT_CREDIT.finditer(title) if m.group(1).strip()]
    text = "".join(" " if _pictograph(c) else c for c in ANY_BRACKETS.sub(" ", title))
    text = TITLE_NOISE.sub(" ", text)
    words = [w for w in text.split()
             if not w.startswith(("#", "@")) and not EMOTICON.match(w)
             and (any(c.isalnum() for c in w) or w in JOINERS)]
    text = " ".join(words)
    core = text
    head = FEAT_HEAD.match(text)
    if head:
        feats.append(head.group(1))
        core = text[head.end():]
    parts = FEAT_SPLIT.split(core)
    if len(parts) > 1 and parts[0].strip():
        feats.extend(p.strip() for p in parts[1:] if p.strip())
        core = parts[0]
    core = core.strip("+& \t\n\r")
    keywords = " ".join(w for w in words if w not in JOINERS)
    return keywords, core, feats


def genius_queries(first: str, clean: str, keywords: str, core: str) -> list[str]:
    """Запросы по порядку: как есть, по ядру, по ключевым словам, только название, только исполнитель."""
    qs = [f"{first} {clean}", f"{first} {core}", f"{first} {keywords}"]
    if sum(c.isalpha() for c in core) >= 3:
        qs.append(core)
    qs.append(first)
    seen: set[str] = set()
    out = []
    for q in (" ".join(q.split()) for q in qs):
        if q and q.lower() not in seen:
            seen.add(q.lower())
            out.append(q)
    return out


def pick(hits: list, variants: list[str], allowed: set[str]) -> str | None:
    """Адрес лучшей песни из выдачи: исполнитель из `allowed`, название похоже на один из вариантов."""
    best: tuple[str, float] | None = None
    for hit in hits:
        if not isinstance(hit, dict) or hit.get("type") != "song" or not isinstance(hit.get("result"), dict):
            continue
        song = hit["result"]
        url = song.get("url")
        # страницу потом качает сервер — только genius.com, никаких адресов из ответа на сторону
        if not isinstance(url, str) or not url.startswith(GENIUS):
            continue
        primary = song.get("primary_artist") if isinstance(song.get("primary_artist"), dict) else {}
        names = artist_names(str(song.get("artist_names") or "")) | artist_names(str(primary.get("name") or ""))
        if names.isdisjoint(allowed):
            continue   # чужой исполнитель — не берём, даже если название то же
        found = norm(ALL_BRACKETS.sub("", str(song.get("title") or "")))
        score = max((similarity(norm(v), found) for v in variants), default=0.0)
        if best is None or score > best[1]:
            best = (url, score)
    return best[0] if best and best[1] >= MIN_TITLE else None


class _LyricsHTML(HTMLParser):
    """Текст из блоков `data-lyrics-container="true"`; вставки `data-exclude-from-selection` пропускаются."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.parts: list[str] = []
        self.depth = 0
        self.skip = 0

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if self.depth:
            if tag == "div":
                self.depth += 1
                if self.skip or a.get("data-exclude-from-selection") == "true":
                    self.skip += 1
            elif tag == "br" and not self.skip:
                self.parts.append("\n")
        elif tag == "div" and a.get("data-lyrics-container") == "true":
            self.depth = 1
            self.parts.append("\n")

    def handle_endtag(self, tag):
        if self.depth and tag == "div":
            self.skip = max(self.skip - 1, 0)
            self.depth -= 1

    def handle_data(self, data):
        if self.depth and not self.skip:
            self.parts.append(data)


def lyrics_from_html(page: str) -> str:
    p = _LyricsHTML()
    p.feed(page)
    p.close()
    return "".join(p.parts)


def strip_sections(text: str) -> str:
    """Заголовки частей («[Припев]») → пустая строка между куплетами."""
    return "\n".join("" if SECTION.match(line.strip()) else line for line in text.split("\n"))


def plain_of(text: str) -> str:
    """Текст для показа: без заголовков частей, без пустых строк по краям и лишних подряд."""
    out: list[str] = []
    for line in strip_sections(text).split("\n"):
        line = line.strip()
        if line or (out and out[-1]):
            out.append(line)
    while out and not out[-1]:
        out.pop()
    return "\n".join(out)[:PLAIN_MAX]


# ---- Genius ----

def _checked(status: int, body: str, cf: bool) -> str:
    if 200 <= status < 300:
        return body
    if cf or "challenge-platform" in body:
        raise CloudflareBlock("Genius: Cloudflare требует проверку")
    raise GeniusError(f"Genius: HTTP {status}")


async def _hits(fetch: Fetch, query: str, pages: int) -> list:
    hits: list = []
    for page in range(1, pages + 1):
        status, body, cf = await fetch(SEARCH_URL, {"q": query, "per_page": str(PER_PAGE), "page": str(page)})
        if status == 422:
            break   # запрос не понравился — следующий
        try:
            data = json.loads(_checked(status, body, cf))
            found = [h for s in data["response"]["sections"] for h in (s.get("hits") or [])]
        except (ValueError, KeyError, TypeError, AttributeError):
            raise GeniusError("Genius: непонятный ответ поиска") from None
        hits.extend(found)
        if len(found) < PER_PAGE:
            break
    return hits


async def genius_text(fetch: Fetch, artist: str, title: str) -> str | None:
    """Текст песни с Genius или None. Сеть, Cloudflare — исключения (не путать с «нет текста»)."""
    clean = ALL_BRACKETS.sub("", title).strip() or title
    first = first_artist(artist)
    keywords, core, feats = keyword_title(title)
    allowed = {norm(f) for f in feats} | {norm(first)}
    allowed.discard("")
    if not allowed:
        return None
    variants: list[str] = []
    for v in (clean, FEAT_TAIL.sub("", clean, count=1), keywords, core):
        if v and v not in variants:
            variants.append(v)
    for i, q in enumerate(genius_queries(first, clean, keywords, core)):
        url = pick(await _hits(fetch, q, 1 if i == 0 else 2), variants, allowed)
        if url:
            page = _checked(*await fetch(url, {}))
            # разбор страницы ~1 МБ на 25 % vCPU — до полсекунды: не держим event loop
            text = plain_of(await asyncio.to_thread(lyrics_from_html, page))
            return text or None
    return None


async def http_fetch(url: str, query: dict) -> tuple[int, str, bool]:
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=FETCH_TIMEOUT_S),
                                         headers={"User-Agent": USER_AGENT}) as s:
            async with s.get(url, params=query or None, max_redirects=3) as r:
                if r.url.host != "genius.com":   # переадресация увела с genius.com — не читаем
                    raise GeniusError("Genius: переадресация на чужой адрес")
                body = bytearray()
                async for chunk in r.content.iter_chunked(64 * 1024):
                    body += chunk
                    if len(body) > BODY_MAX:
                        raise GeniusError("Genius: слишком большой ответ")
                cf = r.headers.get("cf-mitigated", "").lower() == "challenge"
                return r.status, body.decode("utf-8", errors="replace"), cf
    except (aiohttp.ClientError, TimeoutError):
        raise GeniusError("Genius не ответил") from None


# ---- свой текст, кэш, очередь ----

def own_text(con: sqlite3.Connection, ref: str) -> str | None:
    """Свой текст из админки «для всех»: синхронный — без таймкодов и меток."""
    r = con.execute("SELECT text FROM lyrics_overrides WHERE ref = ? AND scope = 'all'", (ref,)).fetchone()
    if r is None:
        return None
    text = "\n".join(line for _, line in lyrics.parse(r["text"]).lines)
    return plain_of(text) or None


def cache_key(artist: str, title: str) -> str:
    return f"{norm(first_artist(artist))}|{norm(title)}"


class PublicLyrics:
    """Один на приложение (`app.state.public_lyrics`): общий замок на Genius и пауза после Cloudflare."""

    def __init__(self, fetch: Fetch = http_fetch, clock: Callable[[], float] = time.time):
        self.fetch = fetch
        self.clock = clock
        self.lock = asyncio.Lock()
        self.paused_until = 0.0
        self.pruned_at = 0.0

    def _cached(self, con: sqlite3.Connection, key: str) -> tuple[bool, str | None]:
        r = con.execute("SELECT plain, at FROM public_lyrics_cache WHERE key = ?", (key,)).fetchone()
        if r is None:
            return False, None
        ttl = HIT_TTL_MS if r["plain"] is not None else MISS_TTL_MS
        if r["at"] + ttl <= self.clock() * 1000:
            return False, None
        return True, r["plain"]

    def _remember(self, con: sqlite3.Connection, key: str, plain: str | None) -> None:
        now = int(self.clock() * 1000)
        with tx(con):
            con.execute("INSERT INTO public_lyrics_cache (key, plain, at) VALUES (?, ?, ?)"
                        " ON CONFLICT(key) DO UPDATE SET plain = excluded.plain, at = excluded.at", (key, plain, now))
            if self.clock() - self.pruned_at >= PRUNE_EVERY_S:
                self.pruned_at = self.clock()
                con.execute("DELETE FROM public_lyrics_cache WHERE at < ? OR (plain IS NULL AND at < ?)",
                            (now - HIT_TTL_MS, now - MISS_TTL_MS))
                con.execute("DELETE FROM public_lyrics_cache WHERE key IN (SELECT key FROM public_lyrics_cache"
                            " ORDER BY at DESC LIMIT -1 OFFSET ?)", (CACHE_MAX_ROWS,))

    async def find(self, con: sqlite3.Connection, ref: str | None, artist: str, title: str,
                   may_search: Callable[[], bool] = lambda: True) -> dict | None:
        """{source, plain} или None — текста нет (или Genius сейчас не спросить). `may_search` — лимит на походы
        в Genius (промахи кэша) от одного адреса: зовётся, только когда кэш не помог."""
        if ref:
            own = own_text(con, ref)
            if own:
                return {"source": "sonar", "plain": own}
        key = cache_key(artist, title)
        if key.startswith("|") or key.endswith("|"):
            return None
        hit, plain = self._cached(con, key)
        if hit:
            return {"source": "genius", "plain": plain} if plain else None
        if self.clock() < self.paused_until or not may_search():
            return None
        try:
            await asyncio.wait_for(self.lock.acquire(), LOCK_WAIT_S)
        except TimeoutError:
            return None   # очередь к Genius длинная — «нет», без кэша: следующий раз спросим
        try:
            hit, plain = self._cached(con, key)   # пока ждали, мог найти соседний запрос
            if not hit:
                if self.clock() < self.paused_until:
                    return None
                try:
                    async with asyncio.timeout(SEARCH_BUDGET_S):
                        plain = await genius_text(self.fetch, artist, title)
                except TimeoutError:
                    raise GeniusError(f"Genius: не уложился в {SEARCH_BUDGET_S} с") from None
                self._remember(con, key, plain)
        except CloudflareBlock:
            self.paused_until = self.clock() + CF_PAUSE_S
            log.warning("diag: Genius просит проверку Cloudflare — пауза %d мин", CF_PAUSE_S // 60)
            return None
        except GeniusError as err:
            log.info("%s", err)
            return None
        finally:
            self.lock.release()
        return {"source": "genius", "plain": plain} if plain else None
