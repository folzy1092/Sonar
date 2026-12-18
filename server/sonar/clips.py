"""Поиск клипов YouTube для режима «Клипы» ПК (SONAR_1_2_0 §3, API.md «Клипы»).

Клиент шлёт только название, исполнителей и длительность записи. Сервер делает один `search.list` (только видео,
разрешённые для встройки и показа вне YouTube) и один пакетный `videos.list` на найденные id: длительность, статус,
категория. Наружу — только кандидаты, которые можно встроить; выбор клипа и баллы считает клиент (`lib/clips/match.ts`).

Ключ — `SONAR_YOUTUBE_API_KEY` в `.env` сервера; нет ключа — `ClipSearchOff` (клиент пишет «Поиск клипов не настроен»).
Кэш — в памяти процесса по нормализованному запросу: квота YouTube Data API мала (поиск — 100 единиц из 10 000 в сутки).
"""
from __future__ import annotations

import asyncio
import json
import os
import re
import time
import unicodedata
from collections import OrderedDict
from dataclasses import dataclass, field
from typing import Awaitable, Callable

SEARCH_URL = "https://www.googleapis.com/youtube/v3/search"
VIDEOS_URL = "https://www.googleapis.com/youtube/v3/videos"
MAX_RESULTS = 8
TIMEOUT_S = 8
BODY_MAX = 512 * 1024
CACHE_TTL_S = 6 * 3600
CACHE_MAX = 500
QUERY_MAX = 300

# (url, параметры) → (HTTP-код, тело)
Get = Callable[[str, dict], Awaitable[tuple[int, str]]]

_ID = re.compile(r"^[\w-]{11}$")
_DURATION = re.compile(r"^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?)?$")
_SPACES = re.compile(r"\s+")
_QUOTA = {"quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded", "userRateLimitExceeded"}
_UNCONFIGURED = {"keyInvalid", "keyExpired", "accessNotConfigured", "forbidden", "ipRefererBlocked"}


class ClipSearchOff(Exception):
    """Ключа нет или он не годится — `503 clip_search_unconfigured`."""


class ClipSearchQuota(Exception):
    """Квота YouTube Data API на сегодня кончилась — `503 clip_search_quota`."""


class ClipSearchUnavailable(Exception):
    """YouTube не ответил или ответил не то — `502 clip_search_unavailable`."""


def key() -> str:
    return os.getenv("SONAR_YOUTUBE_API_KEY", "").strip()


def query_text(title: str, artists: list[str]) -> str:
    """Строка поиска: исполнители и название, без пустых и повторов, не длиннее `QUERY_MAX`."""
    seen: list[str] = []
    for a in artists:
        a = _SPACES.sub(" ", a).strip()
        if a and a.casefold() not in (s.casefold() for s in seen):
            seen.append(a)
    return _SPACES.sub(" ", " ".join([*seen[:3], title])).strip()[:QUERY_MAX]


def cache_key(text: str) -> str:
    """Регистр, Unicode, пробелы, кавычки и тире — к одной форме: «NAME» и «name» — один запрос к YouTube."""
    s = unicodedata.normalize("NFKC", text).casefold()
    s = re.sub(r"[‐‑‒–—―−]", "-", s)
    s = re.sub(r"[«»„“”\"'’`]", "", s)
    return _SPACES.sub(" ", s).strip()


def parse_duration(raw: object) -> int | None:
    """ISO 8601 `PT3M44S` → секунды; живой эфир (`P0D`) и мусор — None."""
    m = _DURATION.match(raw) if isinstance(raw, str) else None
    if not m:
        return None
    d, h, mi, s = (int(x or 0) for x in m.groups())
    total = ((d * 24 + h) * 60 + mi) * 60 + s
    return total or None


def _dict(v: object) -> dict:
    return v if isinstance(v, dict) else {}


def _list(v: object) -> list:
    return v if isinstance(v, list) else []


def _reason(body: str) -> str:
    try:
        err = json.loads(body).get("error") or {}
        reasons = [e.get("reason") for e in err.get("errors") or [] if isinstance(e, dict)]
        return next((r for r in reasons if isinstance(r, str)), "") or str(err.get("status") or "")
    except (ValueError, AttributeError, TypeError):
        return ""


def _check(status: int, body: str) -> dict:
    if status == 200:
        try:
            data = json.loads(body)
        except ValueError:
            raise ClipSearchUnavailable("YouTube прислал непонятное") from None
        if not isinstance(data, dict):
            raise ClipSearchUnavailable("YouTube прислал непонятное")
        return data
    reason = _reason(body)
    if status in (403, 429) and reason in _QUOTA:
        raise ClipSearchQuota(reason)
    if status in (400, 401, 403) and (reason in _UNCONFIGURED or status == 401):
        raise ClipSearchOff(reason or str(status))
    raise ClipSearchUnavailable(f"YouTube ответил {status}")


def _item(video: dict) -> dict | None:
    """Кандидат для клиента — только то, что можно встроить и показать сейчас."""
    vid = video.get("id")
    snippet, status, details = (_dict(video.get(k)) for k in ("snippet", "status", "contentDetails"))
    if not isinstance(vid, str) or not _ID.match(vid):
        return None
    if status.get("embeddable") is not True or status.get("privacyStatus") != "public":
        return None
    if status.get("uploadStatus") not in (None, "processed"):
        return None
    if snippet.get("liveBroadcastContent", "none") != "none":
        return None
    duration = parse_duration(details.get("duration"))
    title, channel = snippet.get("title"), snippet.get("channelTitle")
    if not duration or not isinstance(title, str) or not isinstance(channel, str):
        return None
    category = snippet.get("categoryId")
    return {"id": vid, "title": title[:300], "channel": channel[:200], "duration_s": duration,
            "category": category if isinstance(category, str) and category.isdigit() else None,
            # поиск шёл с videoSyndicated=true и videoEmbeddable=true; встройку ещё раз подтвердил videos.list
            "embeddable": True, "syndicated": True}


async def http_get(url: str, params: dict) -> tuple[int, str]:
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as s:
            async with s.get(url, params=params, max_redirects=0) as r:
                body = bytearray()
                async for chunk in r.content.iter_chunked(64 * 1024):
                    body += chunk
                    if len(body) > BODY_MAX:
                        raise ClipSearchUnavailable("YouTube: слишком большой ответ")
                return r.status, body.decode("utf-8", errors="replace")
    except (aiohttp.ClientError, TimeoutError):
        # адрес с ключом в журнал не попадает: текст ошибки без URL
        raise ClipSearchUnavailable("YouTube не ответил") from None


async def fetch(text: str, *, api_key: str, get: Get = http_get) -> list[dict]:
    """Один `search.list` + один пакетный `videos.list`. Порядок — как у поиска YouTube."""
    found = _check(*await get(SEARCH_URL, {
        "part": "id", "type": "video", "videoEmbeddable": "true", "videoSyndicated": "true",
        "maxResults": str(MAX_RESULTS), "q": text, "key": api_key, "safeSearch": "none",
    }))
    ids: list[str] = []
    for row in _list(found.get("items")):
        vid = _dict(_dict(row).get("id")).get("videoId")
        if isinstance(vid, str) and _ID.match(vid) and vid not in ids:
            ids.append(vid)
    if not ids:
        return []
    meta = _check(*await get(VIDEOS_URL, {
        "part": "contentDetails,status,snippet", "id": ",".join(ids[:MAX_RESULTS]), "key": api_key,
        "maxResults": str(MAX_RESULTS),
    }))
    by_id = {v.get("id"): v for v in _list(meta.get("items")) if isinstance(v, dict) and isinstance(v.get("id"), str)}
    out = []
    for vid in ids:
        item = _item(by_id.get(vid) or {})
        if item:
            out.append(item)
    return out


@dataclass
class Searcher:
    """Кэш ответов (по нормализованному запросу) и общий запрос на одинаковые поиски, пока первый ещё идёт."""
    ttl: float = CACHE_TTL_S
    size: int = CACHE_MAX
    clock: Callable[[], float] = time.monotonic
    cache: OrderedDict = field(default_factory=OrderedDict)
    running: dict = field(default_factory=dict)

    def cached(self, text: str) -> list[dict] | None:
        k = cache_key(text)
        hit = self.cache.get(k)
        if hit is None:
            return None
        if self.clock() - hit[0] > self.ttl:
            del self.cache[k]
            return None
        self.cache.move_to_end(k)
        return hit[1]

    def running_for(self, text: str) -> bool:
        """Такой же поиск уже идёт: новый запрос присоединится к нему и в YouTube не пойдёт."""
        return cache_key(text) in self.running

    def _store(self, k: str, items: list[dict]) -> None:
        self.cache[k] = (self.clock(), items)
        self.cache.move_to_end(k)
        while len(self.cache) > self.size:
            self.cache.popitem(last=False)

    async def search(self, text: str, *, api_key: str, get: Get = http_get) -> list[dict]:
        k = cache_key(text)
        hit = self.cached(text)
        if hit is not None:
            return hit
        task = self.running.get(k)
        if task is None:
            task = asyncio.ensure_future(fetch(text, api_key=api_key, get=get))
            self.running[k] = task

            def done(t: asyncio.Task) -> None:
                self.running.pop(k, None)
                # в кэш — из самой задачи: ответ, за который уже заплачено квотой, не теряется, даже если все
                # ждавшие клиенты отключились
                if not t.cancelled() and t.exception() is None:
                    self._store(k, t.result())
            task.add_done_callback(done)
        return await asyncio.shield(task)
