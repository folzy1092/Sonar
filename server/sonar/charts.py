"""Чарты Sonar (`GET /charts`, этап 8): что слушают все пользователи Sonar — колонки на Главной и «Вместе».

- `week` — топ недели: больше всего слушателей за 7 дней, при равенстве — прослушиваний;
- `rising` — растут: прослушиваний за эту неделю больше, чем за прошлую (по приросту, от 3 прослушиваний);
- `fresh` — новое в Sonar: впервые сыграно за 7 дней;
- `artists` — исполнители недели, `albums` — альбомы недели (по слушателям). Плейлисты недели — `GET /community/playlists`.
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
    return {"updated_at": now, "week": top, "rising": rising, "fresh": fresh,
            "artists": _artists(con, week, where), "albums": _albums(con, week, where)}


def _artists(con: sqlite3.Connection, since: int, where: str) -> list[dict]:
    """Исполнители недели: по слушателям, потом по прослушиваниям. Аватаров у сервера нет — обложка самого слушаемого
    трека исполнителя за неделю (`track_ref` — им клиент открывает страницу исполнителя через карточку трека)."""
    out = []
    for r in con.execute(f"SELECT artist, COUNT(*) plays, COUNT(DISTINCT user_id) users FROM plays"
                         f" WHERE played_at >= ? AND artist != '' AND {where} GROUP BY artist"
                         " HAVING users >= ? ORDER BY users DESC, plays DESC, artist LIMIT ?",
                         (since, MIN_LISTENERS, LIMIT)):
        card = None
        for t in con.execute(f"SELECT ref, COUNT(*) n FROM plays WHERE played_at >= ? AND artist = ? AND {where}"
                             " GROUP BY ref ORDER BY n DESC, ref LIMIT 5", (since, r["artist"])):
            card = _card(con, t["ref"])
            if card and card.get("cover_url"):
                break
        if not card:  # ни одной карточки трека — открыть исполнителя нечем, в колонку не берём
            continue
        out.append({"name": r["artist"], "plays": r["plays"], "listeners": r["users"],
                    "cover_url": card.get("cover_url"), "track_ref": card["ref"]})
    return out


def _albums(con: sqlite3.Connection, since: int, where: str) -> list[dict]:
    """Альбомы недели: прослушивания треков, у которых известен альбом (`tracks.album_ref` — из карточки
    `PUT /player/state`), из любого контекста, а не только со страницы альбома."""
    rows = con.execute(f"""
        SELECT t.album_ref ref, MAX(t.album_title) title, MAX(t.artist) artist, MAX(t.artwork_url) cover_url,
               COUNT(*) plays, COUNT(DISTINCT p.user_id) users
        FROM (SELECT ref, user_id FROM plays WHERE played_at >= ? AND {where}) p
        JOIN tracks t ON t.ref = p.ref
        WHERE t.album_ref IS NOT NULL AND t.album_title IS NOT NULL
        GROUP BY t.album_ref HAVING users >= ? ORDER BY users DESC, plays DESC, t.album_ref LIMIT ?""",
                       (since, MIN_LISTENERS, LIMIT))
    return [{"ref": r["ref"], "title": r["title"], "artist": r["artist"], "cover_url": r["cover_url"],
             "plays": r["plays"], "listeners": r["users"]} for r in rows]


def cached(con: sqlite3.Connection) -> dict:
    global _cache
    if _cache and time.monotonic() - _cache[0] < CACHE_S:
        return _cache[1]
    data = build(con)
    _cache = (time.monotonic(), data)
    return data
