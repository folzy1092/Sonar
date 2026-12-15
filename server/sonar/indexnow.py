"""IndexNow: после обновления сайта сказать Bing и партнёрам (DuckDuckGo берёт выдачу из индекса Bing), что адреса поменялись.

Ключ не секрет: его файл `https://try-sonar.ru/<ключ>.txt` лежит в `site/public/`. Адреса берутся из готового
`sitemap.xml` обновлённого сайта. Пинг идёт в фоне и никогда не ломает обновление: ошибка — строка `indexnow_failed`
в журнале (только тип ошибки или код ответа, без тела), не чаще раза в час (метка времени в `kv`).
Без `SONAR_HOME` (локальная разработка, тесты) и без сайта на диске ничего не шлёт.

Версия сайта — файл `.version` рядом с `index.html` (его пишет `deploy/sync.py` `install_site`). После удачного пинга
версия кладётся в `kv` (`indexnow:last_version`); при старте процесса (`ping_on_start`) шлём только если версия сменилась.
"""
from __future__ import annotations

import logging
import os
import sqlite3
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import urlsplit

import aiohttp

from .db import kv_get, kv_set

log = logging.getLogger("sonar.indexnow")

KEY = "c4cda5bd2383e3a61c89c7a70ceb3270"
HOST = "try-sonar.ru"
KEY_LOCATION = f"https://{HOST}/{KEY}.txt"
ENDPOINT = "https://api.indexnow.org/indexnow"
TIMEOUT_S = 10
MIN_INTERVAL_S = 3600
MAX_URLS = 10000
LAST_KEY = "indexnow:last_ping"
VERSION_KEY = "indexnow:last_version"      # версия сайта (`.version`), с которой пинг уже прошёл
VERSION_FILE = ".version"
PREFIX = f"https://{HOST}/"
LANGS = {"en", "uk", "es", "de", "pl"}
# Страницы с noindex (`site/src/pages`: account, p, t, 404): в sitemap их нет; на всякий случай отсекаем и здесь.
CLOSED = {"account", "p", "t", "404"}
SITEMAP = "sitemap.xml"


def _locs(path: Path, tag: str) -> list[str]:
    """`<loc>` внутри `<url>` (или `<sitemap>`): адреса из `xhtml:link` не берём."""
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError):
        return []
    out = []
    for item in root:
        if item.tag.rsplit("}", 1)[-1] != tag:
            continue
        for child in item:
            if child.tag.rsplit("}", 1)[-1] == "loc" and (child.text or "").strip():
                out.append(child.text.strip())
    return out


def _open(url: str) -> bool:
    if not url.startswith(PREFIX):
        return False
    parts = [p for p in urlsplit(url).path.split("/") if p]
    if parts and parts[0] in LANGS:
        parts = parts[1:]
    return not parts or parts[0].split(".")[0] not in CLOSED


def urls_from_sitemap(site_dir: Path) -> list[str]:
    """Адреса сайта из готового `sitemap.xml` (или индекса и его частей), только `https://try-sonar.ru/…`, без закрытых
    страниц, не больше 10 000, без повторов. Нет файла или он битый — пустой список."""
    site_dir = Path(site_dir)
    main = site_dir / SITEMAP
    if not main.is_file():
        return []
    found = _locs(main, "url")
    for part in _locs(main, "sitemap"):      # индекс: части лежат рядом в том же сайте
        name = urlsplit(part).path.lstrip("/")
        if part.startswith(PREFIX) and name and ".." not in name.split("/"):
            found += _locs(site_dir / name, "url")
    out: list[str] = []
    seen: set[str] = set()
    for url in found:
        if url in seen or not _open(url):
            continue
        seen.add(url)
        out.append(url)
        if len(out) >= MAX_URLS:
            break
    return out


def site_version(site_dir: Path) -> str:
    """Версия установленного сайта из `.version`; нет файла — пусто."""
    try:
        return (Path(site_dir) / VERSION_FILE).read_text(encoding="utf-8").strip()
    except OSError:
        return ""


def _recent(con: sqlite3.Connection) -> bool:
    try:
        last = float(kv_get(con, LAST_KEY) or 0)
    except ValueError:
        return False
    return 0 <= time.time() - last < MIN_INTERVAL_S


async def ping(site_dir: Path, con: sqlite3.Connection, *, client: aiohttp.ClientSession | None = None,
               endpoint: str = ENDPOINT) -> str:
    """`sent` / `skipped` (пинг был меньше часа назад) / `failed` / `none` (нечего слать или не на хостинге). Не бросает."""
    try:
        if not os.environ.get("SONAR_HOME", "").strip():
            return "none"
        urls = urls_from_sitemap(site_dir)
        if not urls:
            return "none"
        version = site_version(site_dir)
        if _recent(con):
            log.info("indexnow: skipped")
            return "skipped"
        kv_set(con, LAST_KEY, str(time.time()))      # метка при попытке: ошибки тоже не чаще раза в час
        body = {"host": HOST, "key": KEY, "keyLocation": KEY_LOCATION, "urlList": urls}
        session = client or aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=TIMEOUT_S))
        try:
            async with session.post(endpoint, json=body, timeout=aiohttp.ClientTimeout(total=TIMEOUT_S)) as r:
                code = r.status
        finally:
            if client is None:
                await session.close()
        if code in (200, 202):
            if version:
                kv_set(con, VERSION_KEY, version)
            log.info("indexnow: отправлено %d адресов", len(urls))
            return "sent"
        log.warning("indexnow_failed code=%s", code)
        return "failed"
    except Exception as err:  # noqa: BLE001 — пинг не должен ломать ни обновление, ни старт
        log.warning("indexnow_failed %s", type(err).__name__)
        return "failed"


async def ping_on_start(site_dir: Path, con: sqlite3.Connection, *, client: aiohttp.ClientSession | None = None,
                        endpoint: str = ENDPOINT) -> str:
    """Пинг при старте процесса: только если версия сайта не та, с которой прошёл прошлый удачный пинг.
    Версии нет (нет `.version`) или она та же — ничего не шлём и часовое окно не тратим (`none`). Не бросает."""
    try:
        version = site_version(site_dir)
        if not version or version == kv_get(con, VERSION_KEY):
            return "none"
    except Exception as err:  # noqa: BLE001
        log.warning("indexnow_failed %s", type(err).__name__)
        return "failed"
    return await ping(site_dir, con, client=client, endpoint=endpoint)
