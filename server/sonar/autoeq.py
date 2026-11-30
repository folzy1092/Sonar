"""Коррекция наушников AutoEq (docs/PACK_2.md §2): указатель моделей и разобранные `ParametricEQ.txt`.

База — репо `jaakkopasanen/AutoEq` (MIT, © Jaakko Pasanen); измерения внутри — oratory1990, crinacle, Rtings и др.
Указатель строится раз в сутки из `results/README.md` — это список «рекомендованных» результатов, одна строка на модель
(лучший источник из нескольких), ≈ 6 тыс. строк. Он лежит на raw.githubusercontent.com: без GitHub API и его лимита
60 запросов в час, без клонирования. Строка — `- [Имя](./<источник>/<стенд и форма>/<Имя>)`, файл коррекции —
`<путь>/<Имя> ParametricEQ.txt`.

На диске: `data/autoeq/index.json` (указатель) и `data/autoeq/cache/<id>.json` (разобранные коррекции, не больше
`CACHE_MAX` на всё — старые по времени удаляются). Сеть — только `fetch` (в тестах подменяется).
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import re
import time
from pathlib import Path
from typing import Awaitable, Callable
from urllib.parse import quote, unquote

log = logging.getLogger("sonar.autoeq")

RAW = "https://raw.githubusercontent.com/jaakkopasanen/AutoEq/master/results/"
INDEX_URL = RAW + "README.md"
REFRESH_S = 24 * 3600
SEARCH_LIMIT = 30
QUERY_MAX = 80
CACHE_MAX = 2 * 1024 * 1024
INDEX_MAX = 4 * 1024 * 1024
FILE_MAX = 64 * 1024
FILTERS_MAX = 20
FETCH_TIMEOUT_S = 15
# не обновился указатель — столько секунд не трогаем GitHub
RETRY_S = 600
FORMS = ("over-ear", "in-ear", "earbud")
TYPES = {"PK": "PK", "PEQ": "PK", "LSC": "LSC", "LS": "LSC", "HSC": "HSC", "HS": "HSC"}

_LINE = re.compile(r"^- \[(?P<name>.+)\]\(\./(?P<path>.+)\)\s*$")
_ID = re.compile(r"[0-9a-f]{12}")
_PREAMP = re.compile(r"^Preamp:\s*(?P<db>[-+]?\d+(?:\.\d+)?)\s*dB", re.I)
_FILTER = re.compile(
    r"^Filter\s+\d+:\s*(?P<on>ON|OFF)\s+(?P<type>[A-Z]+)\s+Fc\s+(?P<fc>\d+(?:\.\d+)?)\s*Hz"
    r"(?:\s+Gain\s+(?P<gain>[-+]?\d+(?:\.\d+)?)\s*dB)?(?:\s+Q\s+(?P<q>\d+(?:\.\d+)?))?",
    re.I,
)

Fetch = Callable[[str], Awaitable[str]]


class EqError(Exception):
    """Файл коррекции не разобрался или сеть не ответила — текст для ответа API."""


def headphone_id(path: str) -> str:
    """Короткий постоянный id модели — от пути в репо (имя может повторяться у разных источников)."""
    return hashlib.sha1(path.encode("utf-8")).hexdigest()[:12]


def parse_index(md: str) -> list[dict]:
    """`results/README.md` → `[{id, name, source, form, path}]`. Строки не того вида пропускаются."""
    out: list[dict] = []
    seen: set[str] = set()
    for line in md.splitlines():
        m = _LINE.match(line.strip())
        if not m:
            continue
        path = unquote(m.group("path")).strip("/")
        parts = path.split("/")
        if len(parts) != 3 or any(not p or p in (".", "..") for p in parts):
            continue
        rig = parts[1]
        form = next((f for f in FORMS if rig.endswith(f)), rig)
        hid = headphone_id(path)
        if hid in seen:
            continue
        seen.add(hid)
        out.append({"id": hid, "name": m.group("name").strip(), "source": parts[0], "form": form, "path": path})
    return out


def _words(text: str) -> list[str]:
    return [w for w in re.split(r"[\s\-_/]+", text.lower()) if w]


def search(index: list[dict], q: str, limit: int = SEARCH_LIMIT) -> list[dict]:
    """Без регистра, по словам: каждое слово запроса — в названии модели. Сначала те, что начинаются с запроса,
    потом короче, потом по алфавиту. Пустой запрос — пусто."""
    words = _words(q[:QUERY_MAX])
    if not words:
        return []
    head = q.strip().lower()
    hits = []
    for h in index:
        name = h["name"].lower()
        if all(w in name for w in words):
            hits.append((0 if name.startswith(head) else 1, len(name), name, h))
    hits.sort(key=lambda x: x[:3])
    return [{k: h[k] for k in ("id", "name", "source", "form")} for *_, h in hits[:limit]]


def parse_parametric(text: str) -> dict:
    """`ParametricEQ.txt` → `{preamp_db, filters: [{type: PK|LSC|HSC, fc, q, gain_db}]}`. OFF-фильтры и нулевые
    пропускаются; числа вне разумного (частота 10…24 000 Гц, Q 0,05…20, усиление ±30 дБ) — ошибка: такой файл не наш."""
    preamp = 0.0
    filters: list[dict] = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        if m := _PREAMP.match(line):
            preamp = float(m.group("db"))
            if not -30 <= preamp <= 10:
                raise EqError("Странное предусиление в файле коррекции")
            continue
        m = _FILTER.match(line)
        if not m or m.group("on").upper() == "OFF":
            continue
        kind = TYPES.get(m.group("type").upper())
        if kind is None:
            continue
        fc = float(m.group("fc"))
        gain = float(m.group("gain") or 0)
        q = float(m.group("q") or 0.7)
        if not (10 <= fc <= 24000 and 0.05 <= q <= 20 and -30 <= gain <= 30):
            raise EqError("Странные числа в файле коррекции")
        if gain == 0:
            continue
        filters.append({"type": kind, "fc": fc, "q": q, "gain_db": gain})
    if not filters:
        raise EqError("В файле коррекции нет фильтров")
    if len(filters) > FILTERS_MAX:
        raise EqError("Слишком много фильтров в файле коррекции")
    return {"preamp_db": preamp, "filters": filters}


def file_url(path: str) -> str:
    """Адрес `ParametricEQ.txt` модели на raw.githubusercontent.com."""
    name = path.rsplit("/", 1)[-1]
    return RAW + quote(f"{path}/{name} ParametricEQ.txt")


async def read_limited(stream, limit: int) -> bytes:
    """Тело ответа целиком, но не больше `limit`. `StreamReader.read(n)` отдаёт только то, что уже в буфере
    (указатель резался до 64 КБ — 799 моделей из 6 тыс.), поэтому читаем кусками до конца."""
    body = bytearray()
    async for chunk in stream.iter_chunked(64 * 1024):
        body += chunk
        if len(body) > limit:
            raise EqError("Слишком большой файл")
    return bytes(body)


async def http_fetch(url: str) -> str:
    import aiohttp
    try:
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=FETCH_TIMEOUT_S),
                                         headers={"User-Agent": "Sonar (try-sonar.ru)"}) as s:
            async with s.get(url) as r:
                if r.status == 404:
                    raise EqError("В AutoEq нет такого файла")
                if r.status != 200:
                    raise EqError(f"GitHub ответил {r.status}")
                limit = INDEX_MAX if url == INDEX_URL else FILE_MAX
                return (await read_limited(r.content, limit)).decode("utf-8", errors="replace")
    except (aiohttp.ClientError, TimeoutError):
        raise EqError("GitHub не ответил") from None


class AutoEq:
    """Указатель в памяти + кэш коррекций на диске. Один на приложение (`app.state.autoeq`)."""

    def __init__(self, data_dir: Path, fetch: Fetch = http_fetch, clock: Callable[[], float] = time.time):
        self.dir = Path(data_dir) / "autoeq"
        self.cache = self.dir / "cache"
        self.fetch = fetch
        self.clock = clock
        self.index: list[dict] = []
        self.by_id: dict[str, dict] = {}
        self.built_at = 0.0
        self._refreshing: asyncio.Task | None = None
        self._loaded = False
        # после неудачного обновления — пауза, а не GitHub на каждом запросе
        self._failed_at = 0.0
        self._last_error = "Указатель AutoEq пока не собран"

    def _set(self, index: list[dict], at: float) -> None:
        self.index = index
        self.by_id = {h["id"]: h for h in index}
        self.built_at = at

    def _load_disk(self) -> None:
        self._loaded = True
        try:
            data = json.loads((self.dir / "index.json").read_text("utf-8"))
            if isinstance(data, dict) and isinstance(data.get("items"), list):
                self._set([h for h in data["items"] if isinstance(h, dict) and _ID.fullmatch(str(h.get("id", "")))],
                          float(data.get("at") or 0))
        except (OSError, ValueError):
            pass

    async def refresh(self) -> None:
        """Скачать и разобрать указатель; не вышло — остаётся прежний."""
        md = await self.fetch(INDEX_URL)
        index = parse_index(md)
        if not index:
            raise EqError("Указатель AutoEq пустой")
        now = self.clock()
        self._set(index, now)
        self.dir.mkdir(parents=True, exist_ok=True)
        tmp = self.dir / "index.json.tmp"
        tmp.write_text(json.dumps({"at": now, "items": index}, ensure_ascii=False), "utf-8")
        tmp.replace(self.dir / "index.json")
        log.info("AutoEq: в указателе %d моделей", len(index))

    async def _refresh_quietly(self) -> None:
        try:
            await self.refresh()
        except EqError as err:
            self._failed_at = self.clock()
            self._last_error = str(err)
            log.warning("AutoEq: указатель не обновился — %s", err)

    async def ensure_index(self) -> None:
        """Указателя нет — дождаться (первый запрос); устарел на сутки — обновить фоном, отвечать старым.
        Обновление одно на всех (одновременные запросы ждут ту же задачу); не вышло — `RETRY_S` не пробуем снова."""
        if not self._loaded:
            self._load_disk()
        now = self.clock()
        stale = now - self.built_at > REFRESH_S
        cooling = now - self._failed_at < RETRY_S
        running = self._refreshing is not None and not self._refreshing.done()
        if not running and (not self.index or stale) and not cooling:
            self._refreshing = asyncio.create_task(self._refresh_quietly())
            running = True
        if not self.index:
            if running:
                await asyncio.shield(self._refreshing)
            if not self.index:
                raise EqError(self._last_error)

    async def search(self, q: str) -> list[dict]:
        await self.ensure_index()
        return search(self.index, q)

    async def profile(self, hid: str) -> dict | None:
        """Коррекция модели: из кэша на диске или с GitHub. Неизвестный id — None."""
        if not _ID.fullmatch(hid):
            return None
        await self.ensure_index()
        h = self.by_id.get(hid)
        if h is None:
            return None
        path = self.cache / f"{hid}.json"
        try:
            eq = json.loads(path.read_text("utf-8"))
            path.touch()
        except (OSError, ValueError):
            eq = parse_parametric(await self.fetch(file_url(h["path"])))
            self.cache.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(eq), "utf-8")
            self._prune()
        return {"id": hid, "name": h["name"], "source": h["source"], "form": h["form"], **eq}

    def _prune(self) -> None:
        """Кэш не больше `CACHE_MAX`: удаляем самые давно нужные."""
        try:
            files = [(f.stat().st_mtime, f.stat().st_size, f) for f in self.cache.glob("*.json")]
        except OSError:
            return
        total = sum(size for _, size, _ in files)
        for _, size, f in sorted(files, key=lambda x: x[0]):
            if total <= CACHE_MAX:
                break
            try:
                f.unlink()
                total -= size
            except OSError:
                pass
