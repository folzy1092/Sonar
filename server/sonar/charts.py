"""Чарты Sonar (`GET /charts`, этап 8): что слушают все пользователи Sonar — три колонки на Главной.

- `week` — топ недели: больше всего слушателей за 7 дней, при равенстве — прослушиваний;
- `rising` — растут: прослушиваний за эту неделю больше, чем за прошлую (по приросту, от 3 прослушиваний);
- `fresh` — новое в Sonar: впервые сыграно за 7 дней.
Только треки сервисов (без `local:` и `ext:` из импорта истории), карточка трека — из общего кэша `tracks` или из
Любимых / плейлистов кого-то из слушателей. Ответ кэшируется на 10 минут: на 25 % vCPU не считаем на каждый запрос.
"""
from __future__ import annotations

import json
import sqlite3
import time

from .db import now_ms

DAY = 86_400_000
LIMIT = 10
CACHE_S = 600
_cache: tuple[float, dict] | None = None


def _card(con: sqlite3.Connection, ref: str) -> dict | None:
    from .public_profile import public_track   # не наверху: public_profile тянет api, а api — этот модуль
    r = con.execute("SELECT ref, title, artist, artwork_url, duration_ms FROM tracks WHERE ref = ?", (ref,)).fetchone()
    if r and r["title"]:
        return {"ref": ref, "title": r["title"], "artist": r["artist"], "cover_url": r["artwork_url"], "duration_ms": r["duration_ms"]}
    like = f'%"{ref}"%'
    for row in con.execute("SELECT value_json FROM sync_rows WHERE type IN ('like', 'playlist_item') AND value_json LIKE ? LIMIT 5",
                           (like,)):
        try:
            card = (json.loads(row["value_json"]) or {}).get("track")
        except (ValueError, AttributeError):
            continue
        t = public_track(card, ref) if isinstance(card, dict) and card.get("ref") == ref else None
        if t:
            return t
    return None


def _rows(con: sqlite3.Connection, sql: str, args: tuple) -> list[dict]:
    out = []
    for r in con.execute(sql, args):
        card = _card(con, r["ref"])
        if card:
            out.append({**card, "plays": r["plays"], "listeners": r["users"]})
        if len(out) >= LIMIT:
            break
    return out


def build(con: sqlite3.Connection, now: int | None = None) -> dict:
    now = now or now_ms()
    week, prev = now - 7 * DAY, now - 14 * DAY
    skip = "ref NOT LIKE 'local:%' AND ref NOT LIKE 'ext:%' AND (context IS NULL OR context != 'import')"
    top = _rows(con, f"SELECT ref, COUNT(*) plays, COUNT(DISTINCT user_id) users FROM plays WHERE played_at >= ? AND {skip}"
                     " GROUP BY ref ORDER BY users DESC, plays DESC LIMIT 60", (week,))
    rising = _rows(con, f"""
        SELECT ref, SUM(played_at >= ?) plays, COUNT(DISTINCT CASE WHEN played_at >= ? THEN user_id END) users,
               SUM(played_at >= ?) - SUM(played_at < ?) grow
        FROM plays WHERE played_at >= ? AND {skip}
        GROUP BY ref HAVING SUM(played_at >= ?) >= 3 AND grow > 0 ORDER BY grow DESC, plays DESC LIMIT 60""",
                   (week, week, week, week, prev, week))
    fresh = _rows(con, f"""
        SELECT ref, COUNT(*) plays, COUNT(DISTINCT user_id) users FROM plays WHERE {skip}
        GROUP BY ref HAVING MIN(played_at) >= ? ORDER BY users DESC, plays DESC LIMIT 60""", (week,))
    return {"updated_at": now, "week": top, "rising": rising, "fresh": fresh}


def cached(con: sqlite3.Connection) -> dict:
    global _cache
    if _cache and time.monotonic() - _cache[0] < CACHE_S:
        return _cache[1]
    data = build(con)
    _cache = (time.monotonic(), data)
    return data
