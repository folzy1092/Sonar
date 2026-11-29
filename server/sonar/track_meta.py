"""Название и исполнитель трека по ref из всего, что знает сервер (дашборд админки, «Тексты»).

Своей карточки трека у сервера почти нет (`tracks` наполняет только перенос из Dotify), поэтому смотрим лайки по ключу,
плейлисты тех, кто трек слушал, и снимки плеера. Индекс `sync_rows_type_key` держит поиск лайка по ключу дешёвым.
"""
from __future__ import annotations

import json
import sqlite3


def track_titles(con: sqlite3.Connection, refs: list[str],
                 listeners: dict[str, set[str]] | None = None) -> dict[str, tuple[str | None, str | None]]:
    """ref → (название, исполнитель): карточка `tracks`, лайки и плейлисты из синка тех, кто трек слушал
    (`listeners`: ref → пользователи; без них — лайки по ключу у всех), снимки плеера."""
    out: dict[str, tuple[str | None, str | None]] = {}
    for ref in refs:
        r = con.execute("SELECT title, artist FROM tracks WHERE ref = ?", (ref,)).fetchone()
        if r and r["title"]:
            out[ref] = (r["title"], r["artist"])
            continue
        found = None
        like = ref.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        rows = list(con.execute("SELECT value_json FROM sync_rows WHERE type = 'like' AND key = ? LIMIT 3", (ref,)))
        for uid in list((listeners or {}).get(ref, ()))[:5]:
            rows += con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'playlist_item'"
                                " AND value_json LIKE ? ESCAPE '\\' LIMIT 3", (uid, f'%"{like}"%')).fetchall()
        rows += con.execute("SELECT state_json AS value_json FROM player_state WHERE state_json LIKE ? ESCAPE '\\' LIMIT 3",
                            (f'%"{like}"%',)).fetchall()
        for row in rows:
            try:
                v = json.loads(row["value_json"]) or {}
            except (ValueError, TypeError):
                continue
            t = v.get("track") if isinstance(v.get("track"), dict) else {}
            if (t.get("ref") == ref or v.get("ref") == ref) and t.get("title"):
                found = (str(t["title"])[:300], str(t.get("artist") or "")[:300] or None)
                break
        if found:
            out[ref] = found
    return out
