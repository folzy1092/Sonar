"""Чарты Sonar (`GET /charts`, этап 8): что слушают все пользователи Sonar — три колонки на Главной.

- `week` — топ недели: больше всего слушателей за 7 дней, при равенстве — прослушиваний;
- `rising` — растут: прослушиваний за эту неделю больше, чем за прошлую (по приросту, от 3 прослушиваний);
- `fresh` — новое в Sonar: впервые сыграно за 7 дней.
Приватность: считаются только прослушивания тех, у кого статистика открыта всем (`privacy.stats`, по умолчанию
`everyone`) и кто не забанен. Порог — `MIN_LISTENERS = 1`: пользователей единицы, треки почти не пересекаются, и
с порогом «от двух слушателей» чарты были пустыми; раскрывать при этом нечего — в чарт идут только те, у кого статистика
открыта всем, а их топ и так виден в публичном профиле. Только треки сервисов (без `local:` / `ext:` и импорта
истории). Карточка — из общего кэша `tracks` (его пополняет `PUT /player/state`, `sync._remember_track`), иначе из лайка
по ключу (индекс). Ответ кэшируется на 10 минут: на 25 % vCPU не считаем на каждый запрос.
"""
from __future__ import annotations

import json
import sqlite3
import time

from .db import now_ms

DAY = 86_400_000
LIMIT = 10
MIN_LISTENERS = 1
CACHE_S = 600
_cache: tuple[float, dict] | None = None


def _card(con: sqlite3.Connection, ref: str) -> dict | None:
    r = con.execute("SELECT title, artist, artwork_url, duration_ms FROM tracks WHERE ref = ?", (ref,)).fetchone()
    if r and r["title"]:
        return {"ref": ref, "title": r["title"], "artist": r["artist"], "cover_url": r["artwork_url"], "duration_ms": r["duration_ms"]}
    for row in con.execute("SELECT value_json FROM sync_rows WHERE type = 'like' AND key = ? AND value_json IS NOT NULL LIMIT 3", (ref,)):
        try:
            v = json.loads(row["value_json"]) or {}
        except (ValueError, TypeError):
            continue
        t = v.get("track") if isinstance(v, dict) and isinstance(v.get("track"), dict) else {}
        if t.get("title"):
            cover = t.get("cover_url") or t.get("artwork_url")
            dur = t.get("duration_ms")
            return {"ref": ref, "title": str(t["title"])[:300], "artist": str(t.get("artist") or "")[:300],
                    "cover_url": cover if isinstance(cover, str) else None,
                    "duration_ms": dur if isinstance(dur, int) and not isinstance(dur, bool) else None}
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


# кто попадает в чарты: не забанен и статистика открыта всем (нет строки — по умолчанию открыта)
_OPEN = ("user_id IN (SELECT u.id FROM users u WHERE u.banned = 0 AND NOT EXISTS (SELECT 1 FROM sync_rows s"
         " WHERE s.user_id = u.id AND s.type = 'setting' AND s.key = 'privacy.stats'"
         " AND s.value_json IS NOT NULL AND s.value_json != '\"everyone\"'))")
_SKIP = "ref NOT LIKE 'local:%' AND ref NOT LIKE 'ext:%' AND (context IS NULL OR context != 'import')"


def build(con: sqlite3.Connection, now: int | None = None) -> dict:
    now = now or now_ms()
    week, prev = now - 7 * DAY, now - 14 * DAY
    where = f"{_SKIP} AND {_OPEN}"
    top = _rows(con, f"SELECT ref, COUNT(*) plays, COUNT(DISTINCT user_id) users FROM plays WHERE played_at >= ? AND {where}"
                     " GROUP BY ref HAVING users >= ? ORDER BY users DESC, plays DESC LIMIT 60", (week, MIN_LISTENERS))
    rising = _rows(con, f"""
        SELECT ref, SUM(played_at >= ?) plays, COUNT(DISTINCT CASE WHEN played_at >= ? THEN user_id END) users,
               SUM(played_at >= ?) - SUM(played_at < ?) grow
        FROM plays WHERE played_at >= ? AND {where}
        GROUP BY ref HAVING SUM(played_at >= ?) >= 3 AND users >= ? AND grow > 0 ORDER BY grow DESC, plays DESC LIMIT 60""",
                   (week, week, week, week, prev, week, MIN_LISTENERS))
    # только треки, сыгранные за неделю (индекс plays_time), и без прослушиваний раньше (индекс plays_ref_time)
    fresh = _rows(con, f"""
        SELECT ref, COUNT(*) plays, COUNT(DISTINCT user_id) users FROM plays p WHERE played_at >= ? AND {where}
          AND NOT EXISTS (SELECT 1 FROM plays e WHERE e.ref = p.ref AND e.played_at < ?)
        GROUP BY ref HAVING users >= ? ORDER BY users DESC, plays DESC LIMIT 60""", (week, week, MIN_LISTENERS))
    return {"updated_at": now, "week": top, "rising": rising, "fresh": fresh}


def cached(con: sqlite3.Connection) -> dict:
    global _cache
    if _cache and time.monotonic() - _cache[0] < CACHE_S:
        return _cache[1]
    data = build(con)
    _cache = (time.monotonic(), data)
    return data
