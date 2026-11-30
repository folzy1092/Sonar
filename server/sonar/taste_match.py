"""«Схожесть» вкуса (API.md `GET /users/{username}/taste`) — та же формула, что ПК `windows/src/lib/taste-match.ts` и
iPhone `Core/Account/TasteMatch.swift`; **менять во всех трёх местах** (тесты — одни и те же примеры).

Процент = round(√(0.7 · исполнители + 0.3 · лайки) · 100): исполнители — Σ min(доля у меня, доля у друга) по общим
(доля = прослушивания / все прослушивания топа до 50), лайки — общие / max(меньший список, 20). Нет лайков у кого-то —
только исполнители, нет топа — только лайки, нет ничего — None.
"""
from __future__ import annotations

import math
import re
import sqlite3
import time

from .public_profile import _rows, _text, public_track

ARTIST_WEIGHT, LIKES_WEIGHT, LIKES_FLOOR = 0.7, 0.3, 20
VERY_FROM, SIMILAR_FROM = 85, 60
TRACKS_SHOWN, ARTISTS_SHOWN, TOP_N = 5, 24, 50
CACHE_S = 3600
_SPACE = re.compile(r"\s+")


def key(name: str) -> str:
    return _SPACE.sub(" ", (name or "").lower().replace("ё", "е")).strip()


def level(percent: int) -> str:
    return "very" if percent >= VERY_FROM else "similar" if percent >= SIMILAR_FROM else "different"


def _shares(artists: list[dict]) -> dict[str, float]:
    total = sum(max(0, a["plays"]) for a in artists)
    out: dict[str, float] = {}
    if total <= 0:
        return out
    for a in artists:
        k = key(a["name"])
        if k and a["plays"] > 0:
            out[k] = out.get(k, 0) + a["plays"] / total
    return out


def _by_key(all_: list[dict]) -> dict[str, dict]:
    out: dict[str, dict] = {}
    for a in all_:
        k = key(a["name"])
        known = out.get(k)
        out[k] = ({**known, "ref": known.get("ref") or a.get("ref"), "avatar_url": known.get("avatar_url") or a.get("avatar_url")}
                  if known else a)
    return out


def _track_key(t: dict) -> str:
    return f"{key(t['artist'])}\x00{key(t['title'])}"


def match(me: dict, friend: dict) -> dict | None:
    """`me`/`friend` = {artists: [{name, ref, avatar_url, plays}], likes: [{ref, title, artist, …}]}."""
    a, b = _shares(me["artists"]), _shares(friend["artists"])
    by = _by_key(me["artists"] + friend["artists"])
    common = sorted(((k, min(a[k], b[k])) for k in a if k in b), key=lambda x: (-x[1], x[0]))
    artists_known = bool(a) and bool(b)
    a_overlap = sum(w for _, w in common)

    refs = {t["ref"] for t in friend["likes"]}
    keys = {_track_key(t) for t in friend["likes"]}
    seen: set[str] = set()
    shared = []
    for t in me["likes"]:
        k = _track_key(t)
        if k in seen or not (t["ref"] in refs or k in keys):
            continue
        seen.add(k)
        shared.append(t)
    smaller = min(len({_track_key(t) for t in me["likes"]}), len(keys))
    l_overlap = min(1, len(shared) / max(smaller, LIKES_FLOOR)) if smaller else 0
    likes_known = bool(me["likes"]) and bool(friend["likes"])

    if artists_known and likes_known:
        raw = ARTIST_WEIGHT * a_overlap + LIKES_WEIGHT * l_overlap
    elif artists_known:
        raw = a_overlap
    elif likes_known:
        raw = l_overlap
    else:
        return None
    # Math.round из JS: половина — вверх
    percent = math.floor(math.sqrt(min(1, max(0, raw))) * 100 + 0.5)
    return {"percent": percent, "level": level(percent),
            "artists": [by[k] for k, _ in common[:ARTISTS_SHOWN]], "tracks": shared[:TRACKS_SHOWN]}


def side(con: sqlite3.Connection, user_id: str, artists_open: bool, likes_open: bool) -> dict:
    """Топ исполнителей за всё время (до 50) и Любимые — только открытое смотрящему."""
    artists = [{"name": r["artist"], "ref": None, "avatar_url": None, "plays": r["n"]} for r in con.execute(
        "SELECT artist, COUNT(*) n FROM plays WHERE user_id = ? AND artist != '' GROUP BY artist ORDER BY n DESC, artist"
        " LIMIT ?", (user_id, TOP_N))] if artists_open else []
    likes = []
    if likes_open:
        liked = sorted(((v.get("added_at") or 0, ref, v.get("track")) for ref, v in _rows(con, user_id, "like")
                        if v.get("kind", "track") == "track"), key=lambda x: x[0] if isinstance(x[0], (int, float)) else 0,
                       reverse=True)
        likes = [t for _, ref, card in liked if (t := public_track(card, ref)) and _text(t["artist"])]
    return {"artists": artists, "likes": likes}


_cache: dict[tuple, tuple[float, dict | None]] = {}
CACHE_MAX = 500


def cached(k: tuple, compute) -> dict | None:
    """Кэш на час по ключу (смотрящий, владелец, что открыто)."""
    hit = _cache.get(k)
    if hit and time.monotonic() - hit[0] < CACHE_S:
        return hit[1]
    value = compute()
    if len(_cache) >= CACHE_MAX:
        _cache.clear()
    _cache[k] = (time.monotonic(), value)
    return value
