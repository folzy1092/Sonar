"""Ссылка из личного чата с ботом → что это (чистая логика без Telegram и без сети, BOT.md §2.14).

Разбор только по тексту ссылки и белому списку хостов (`api.integrations.URL_HOSTS`): никаких запросов по присланному
адресу. «Точные совпадения» трека — `ids` снимка (`shares`), их записали клиенты; сервер сам ничего не ищет в сервисах.
"""
from __future__ import annotations

import re
import sqlite3
from urllib.parse import parse_qs, urlsplit

from . import shares
from .api.integrations import clean_url

SITE_HOSTS = {"try-sonar.ru", "www.try-sonar.ru"}
SHOWN = ("ym", "sc", "yt")   # кнопки только для этих сервисов; Spotify и прочее не показываем
SERVICE_NAMES = {"ym": "Яндекс Музыка", "sc": "SoundCloud", "yt": "YouTube Music"}
SERVICE_ICONS = {"ym": "logo_yandex_music", "sc": "logo_soundcloud", "yt": "logo_youtube"}
# в тексте: ссылка со схемой или «try-sonar.ru/…» без неё; перед «try-sonar.ru» не должно быть слова (evil-try-sonar.ru)
URL_RE = re.compile(r"(?:https?://|(?<![\w.@/-])(?:www\.)?try-sonar\.ru/)[^\s<>]+", re.ASCII | re.IGNORECASE)
_TRAIL = ".,;:!?)]}»\"'"
_SONAR_PATH = re.compile(r"/(?:(?P<lang>[a-z]{2})/)?(?P<kind>[tp])/(?P<code>[0-9A-Za-z]{7})/?")
_SC_PATH = re.compile(r"/(?P<path>[\w-]{1,80}/[\w-]{1,160})/?", re.ASCII)
_SC_NOT_USER = {"discover", "search", "you", "stations", "charts", "tags", "upload", "feed", "stream"}
# второй сегмент пути — раздел профиля, а не трек (soundcloud.com/xx/likes)
_SC_NOT_TRACK = {"likes", "sets", "tracks", "albums", "reposts", "followers", "following", "popular-tracks", "comments",
                 "spotlight"}
_YM_PATH = re.compile(r"/(?:album/\d{1,12}/)?track/(?P<id>\d{1,12})/?", re.ASCII)
TWINS_MAX = 20


def find_url(text: str | None) -> str | None:
    """Первая ссылка в тексте сообщения (без хвостовой пунктуации) или None."""
    m = URL_RE.search(text or "")
    if not m:
        return None
    url = m.group(0).rstrip(_TRAIL)
    return url if url.lower().startswith("http") else "https://" + url


def parse_url(url: str):
    """("t", код) | ("p", код) | ("svc", сервис, id или путь SoundCloud) | None (чужое, битое, неподдерживаемое)."""
    try:
        u = urlsplit(url)
        port = u.port
    except ValueError:
        return None
    host = (u.hostname or "").lower()
    if u.scheme not in ("http", "https") or u.username is not None or u.password is not None or port is not None:
        return None
    if host in SITE_HOSTS:
        m = _SONAR_PATH.fullmatch(u.path)
        if not m or (m["lang"] and m["lang"] not in shares.LANGS):
            return None
        return (m["kind"], m["code"])
    for svc, parser in (("sc", _parse_sc), ("ym", _parse_ym), ("yt", _parse_yt)):
        if clean_url(url, svc):    # только https и хост из белого списка
            ident = parser(host, u)
            return ("svc", svc, ident) if ident else None
    return None


def _parse_sc(host: str, u) -> str | None:
    if host == "on.soundcloud.com":   # короткая ссылка раскрывается только запросом — не раскрываем
        return None
    m = _SC_PATH.fullmatch(u.path)
    if not m or not shares.SC_PATH_RE.fullmatch(m["path"]):
        return None
    user, slug = m["path"].lower().split("/")
    if user in _SC_NOT_USER or slug in _SC_NOT_TRACK:
        return None
    return m["path"]


def _parse_ym(host: str, u) -> str | None:
    m = _YM_PATH.fullmatch(u.path)
    return m["id"] if m else None


def _parse_yt(host: str, u) -> str | None:
    if host == "youtu.be":
        ident = u.path.strip("/")
    elif u.path == "/watch":
        ident = (parse_qs(u.query).get("v") or [""])[0]
    else:
        return None
    return ident if shares.ID_RE["yt"].fullmatch(ident) else None


def service_url(svc: str, ident: str | None = None, sl: str | None = None) -> str | None:
    """Ссылка на конкретный трек сервиса, собранная заново из id (SoundCloud — из пути `sl`)."""
    if svc == "sc":
        return f"https://soundcloud.com/{sl}" if sl and shares.SC_PATH_RE.fullmatch(sl) else None
    if svc in SHOWN and ident and shares.ID_RE[svc].fullmatch(ident):
        return shares.SERVICE_URL[svc].format(ident)
    return None


def links(ids: dict, sl: str | None) -> list[tuple[str, str]]:
    """[(сервис, ссылка)] только для найденных точных совпадений ym / sc / yt; SoundCloud — только если известен путь."""
    out = []
    for svc in SHOWN:
        url = service_url(svc, ids.get(svc), sl)
        if url:
            out.append((svc, url))
    return out


def card_of(data: dict) -> dict:
    """Снимок трека (`shares.get`) → карточка: название, исполнитель, секунды, автор ссылки, id и путь SoundCloud."""
    return {"t": data["t"], "a": data.get("a") or "", "d": data.get("d"), "by": data.get("by"),
            "ids": dict(data.get("ids") or {}), "sl": data.get("sl")}


def twins(con: sqlite3.Connection, svc: str, ident: str | None = None, sl: str | None = None) -> list[dict]:
    """Снимки треков, где у сервиса `svc` тот же id (SoundCloud — тот же путь `sl`), новые первыми. Поиск — по полю
    JSON (`json_extract`), не по подстроке; сервис — только из белого списка, в путь JSON ввод не попадает.
    У `shares` нет `updated_at`, порядок — по `created_at`."""
    if svc == "sc" and sl is not None:
        path, value = "$.sl", sl
    elif svc in shares.ID_RE and ident is not None and shares.ID_RE[svc].fullmatch(ident):
        path, value = f"$.ids.{svc}", ident
    else:
        return []
    rows = con.execute("SELECT code FROM shares WHERE CASE WHEN json_valid(data_json)"
                       " THEN json_extract(data_json, ?) END = ? ORDER BY created_at DESC LIMIT ?",
                       (path, value, TWINS_MAX)).fetchall()
    return [d for d in (shares.get(con, r["code"]) for r in rows) if d]


def _single(values: list[str]) -> str | None:
    """Единственное значение, если все двойники с ним согласны; спорят между собой — None (не показываем)."""
    unique = set(values)
    return unique.pop() if len(unique) == 1 else None


def with_twins(ids: dict, sl: str | None, found: list[dict]) -> tuple[dict, str | None]:
    """Известные `ids` / `sl` + то, что добавляют чужие снимки того же трека. Двойник учитывается, только если не спорит
    с уже известным (совпадает по всем общим сервисам и по `sl`); добавляет лишь сервисы, которых ещё нет; если
    двойники спорят между собой по сервису — этот сервис не берём. Так подставной снимок не подменяет чужую ссылку."""
    cards = [card_of(d) for d in found]
    agree = [c for c in cards
             if all(c["ids"].get(k, v) == v for k, v in ids.items()) and (not sl or not c["sl"] or c["sl"] == sl)]
    out = dict(ids)
    for svc in SHOWN:
        if svc in out:
            continue
        value = _single([c["ids"][svc] for c in agree if svc in c["ids"]])
        if value:
            out[svc] = value
    return out, sl or _single([c["sl"] for c in agree if c["sl"]])


def direct_card(con: sqlite3.Connection, svc: str, ident: str) -> dict | None:
    """Карточка по прямой ссылке сервиса из того, что знает сервер (снимки `shares` и таблица `tracks`); ничего не
    знает — None. Кто поделился, не раскрываем: ссылку прислал не владелец снимка. Названия из синка и плеера
    других людей (`track_meta.track_titles`) не берём. `ident` — id (Яндекс, YouTube) или путь `artist/slug` (SoundCloud)."""
    by_sl = svc == "sc"
    found = twins(con, svc, None if by_sl else ident, ident if by_sl else None)
    if found:
        ids, sl = with_twins({} if by_sl else {svc: ident}, ident if by_sl else None, found)
        return {**card_of(found[0]), "by": None, "ids": ids, "sl": sl}
    if by_sl:
        return None
    r = con.execute("SELECT title, artist FROM tracks WHERE ref = ?", (f"{svc}:{ident}",)).fetchone()
    if not r or not r["title"]:
        return None
    return {"t": r["title"], "a": r["artist"] or "", "d": None, "by": None, "ids": {svc: ident}, "sl": None}


def ref_card(con: sqlite3.Connection, track: dict) -> dict:
    """Карточка трека списка: его `ref` — одно точное совпадение, остальные берём из снимков треков с тем же id."""
    svc, _, ident = track["ref"].partition(":")
    ids, sl = with_twins({svc: ident}, None, twins(con, svc, ident))
    return {"t": track["title"], "a": track.get("artist") or "",
            "d": round(track["duration_ms"] / 1000) if track.get("duration_ms") else None,
            "by": None, "ids": ids, "sl": sl}


def clock(seconds: int | None) -> str | None:
    """Секунды → «м:сс» (минуты могут быть больше 59); нет данных — None."""
    if not seconds or seconds <= 0:
        return None
    return f"{seconds // 60}:{seconds % 60:02d}"
