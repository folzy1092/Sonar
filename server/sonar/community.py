"""Вкладка «Вместе» (docs/COMMUNITY.md Э3, API.md «Вместе»): таблица слушателей и популярные плейлисты.

Слушатели — по `plays`: часы = сумма `listened_ms`, прослушивания = число строк; импорт истории (`context = 'import'`)
не считается. В таблицу идут не забаненные и с открытой статистикой (`privacy.stats`: `everyone`, нет строки — тоже);
для `scope=friends` — друзья (без забаненных) со статистикой `everyone` или `friends` и сам пользователь. Себя
пользователь видит всегда, даже при закрытой статистике, но другим из-за этого не виден: общий рейтинг кэшируется без
него, а «себя» мы подставляем уже в ответе. Кэш рейтинга — 10 минут (на 25 % vCPU): `all` — по периоду, `friends` — по
(пользователь, период); срез `limit` и данные людей (ник, аватар, Deep) берём уже из кэшированного рейтинга одним запросом.

Популярные плейлисты — из `list_shares`: `period=all` по `opens + saves * 3` за всё время (колонки), `week` — по тому же
счёту за 7 суток UTC (открытия — строки `list_share_opens`, сохранения — `list_share_saves.at`; в ответе тоже недельные
`opens` / `saves`); к ним добавляются снимки, созданные за эти 7 суток (с нулём — в конце, по свежести). Один снимок на
пару (автор, название): с лучшим счётом, при равенстве свежий. Не показываем забаненных авторов, авторов с закрытыми
плейлистами (`privacy.playlists` ≠ `everyone`, нет значения — открыто, как в `public_profile._open`) и тех, кто
заблокировал смотрящего. Спрятанные от других плейлисты (`privacy.hidden_playlists`, «Скрыть» из «Все», чужие совместные) в «Популярных» не показываются — по `source` живой ссылки (`pl:<id>`); у снимка без `source` id неизвестен, его не отсеять.
Заблокировавших смотрящего убираем после кэша (рейтинг общий), места пересчитываем.
"""
from __future__ import annotations

import json
import sqlite3
import time

from . import friends, profile_look, subs
from .db import now_ms

DAY_MS = 86_400_000
HOUR_MS = 3_600_000
PERIODS = {"week": 7 * DAY_MS, "month": 30 * DAY_MS, "all": None}
PLAYLIST_PERIODS = ("week", "all")
LIMIT_MIN, LIMIT_MAX = 10, 50
CACHE_S = 600
CACHE_MAX = 300
SAVE_WEIGHT = 3

_cache: dict[tuple, tuple[float, int, list[tuple[str, int, int]]]] = {}


def reset() -> None:
    """Сбросить кэш рейтингов (тесты)."""
    _cache.clear()


def _open_sql(key: str, values: tuple[str, ...]) -> str:
    """SQL «у пользователя `u` настройка `key` открыта аудитории из `values`» (нет строки — по умолчанию открыта всем)."""
    ok = ", ".join(f"'\"{v}\"'" for v in values)
    return ("NOT EXISTS (SELECT 1 FROM sync_rows s WHERE s.user_id = u.id AND s.type = 'setting' AND s.key = '" + key + "'"
            f" AND s.value_json IS NOT NULL AND s.value_json NOT IN ({ok}))")


def _stats_of(values: tuple[str, ...]) -> str:
    return _open_sql("privacy.stats", values)


def _blockers(con: sqlite3.Connection, viewer_id: str) -> set[str]:
    """Кто заблокировал смотрящего: их не показываем (как в поиске друзей)."""
    return {r[0] for r in con.execute("SELECT user_id FROM user_blocks WHERE blocked_id = ?", (viewer_id,))}


def _totals(con: sqlite3.Connection, where: str, args: tuple, since: int | None) -> list[tuple[str, int, int]]:
    """[(user_id, listened_ms, plays)] по убыванию; `where` отбирает пользователей `u`."""
    time_sql, time_args = (" AND played_at >= ?", (since,)) if since is not None else ("", ())
    # как в charts.py: отбор людей — подзапросом один раз, а не на строку; период идёт по индексу plays_time
    rows = con.execute(
        "SELECT user_id AS id, SUM(listened_ms) AS ms, COUNT(*) AS n FROM plays"
        f" WHERE (context IS NULL OR context != 'import'){time_sql}"
        f" AND user_id IN (SELECT u.id FROM users u WHERE u.banned = 0 AND ({where}))"
        " GROUP BY user_id", (*time_args, *args)).fetchall()
    return sorted(((r["id"], r["ms"] or 0, r["n"]) for r in rows), key=lambda t: (-t[1], -t[2], t[0]))


def _own(con: sqlite3.Connection, user_id: str, since: int | None) -> tuple[str, int, int] | None:
    r = _totals(con, "u.id = ?", (user_id,), since)
    return r[0] if r else None


def _ranking(con: sqlite3.Connection, user_id: str, period: str, scope: str, now: int) -> tuple[int, list[tuple[str, int, int]]]:
    """Рейтинг без среза: (когда посчитан, [(user_id, ms, plays)]). Из кэша, если ему нет 10 минут."""
    key = (period, scope, user_id if scope == "friends" else "")
    hit = _cache.get(key)
    if hit and time.monotonic() - hit[0] < CACHE_S:
        return hit[1], hit[2]
    span = PERIODS[period]
    since = None if span is None else now - span
    if scope == "friends":
        ids = friends.friend_ids(con, user_id)
        marks = ",".join("?" for _ in ids)
        where = f"(u.id IN ({marks}) AND {_stats_of(('everyone', 'friends'))}) OR u.id = ?" if ids else "u.id = ?"
        ranking = _totals(con, where, (*ids, user_id), since)
    else:
        ranking = _totals(con, _stats_of(("everyone",)), (), since)
    if len(_cache) >= CACHE_MAX:
        _cache.clear()
    _cache[key] = (time.monotonic(), now, ranking)
    return now, ranking


def _with_self(con: sqlite3.Connection, ranking: list[tuple[str, int, int]], user_id: str, period: str,
               now: int) -> list[tuple[str, int, int]]:
    """Общий рейтинг (`all`) не содержит человека со скрытой статистикой — подставляем его для него самого."""
    if any(r[0] == user_id for r in ranking):
        return ranking
    span = PERIODS[period]
    own = _own(con, user_id, None if span is None else now - span)
    if own is None:
        return ranking
    return sorted([*ranking, own], key=lambda t: (-t[1], -t[2], t[0]))


def _hours(ms: int) -> float:
    return round(ms / HOUR_MS, 1)


def listeners(con: sqlite3.Connection, user_id: str, period: str = "week", scope: str = "all", limit: int = LIMIT_MIN,
              now: int | None = None) -> dict:
    """Ответ `GET /community/listeners` (форма — API.md «Вместе»)."""
    now = now or now_ms()
    limit = max(LIMIT_MIN, min(LIMIT_MAX, limit))
    updated, ranking = _ranking(con, user_id, period, scope, now)
    ranking = _with_self(con, ranking, user_id, period, now)
    blockers = _blockers(con, user_id)
    if blockers:
        ranking = [r for r in ranking if r[0] not in blockers]
    top = ranking[:limit]
    me = None
    for pos, (uid, ms, n) in enumerate(ranking, 1):
        if uid == user_id:
            me = {"pos": pos, "hours": _hours(ms), "plays": n}
            break
    ids = [r[0] for r in top]
    users = {}
    deep: set[str] = set()
    if ids:
        marks = ",".join("?" for _ in ids)
        users = {r["id"]: r for r in con.execute(
            f"SELECT id, username, display_name FROM users WHERE id IN ({marks})", ids)}
        deep = subs.deep_ids(con, ids, now)
    # стиль ника (цвет, шрифт, эффект) — таблица рисует ник так же, как профиль
    styles = profile_look.nick_styles(con, ids)
    items = []
    for pos, (uid, ms, n) in enumerate(top, 1):
        u = users.get(uid)
        if u is None:
            continue
        user = {**friends.member(con, u), "deep": uid in deep, **({"nick": styles[uid]} if styles.get(uid) else {})}
        items.append({"pos": pos, "user": user, "hours": _hours(ms), "plays": n})
    return {"period": period, "scope": scope, "updated_at": updated, "items": items, "me": me}


def _covers(data: dict) -> list[str]:
    out: list[str] = []
    for c in [data.get("cover"), *(t.get("cover_url") for t in data.get("tracks") or [])]:
        if isinstance(c, str) and c and c not in out:
            out.append(c)
        if len(out) >= 4:
            break
    return out


def playlists(con: sqlite3.Connection, period: str = "week", limit: int = 24, viewer_id: str | None = None,
              now: int | None = None) -> dict:
    """Ответ `GET /community/playlists`: плейлисты и альбомы, которыми поделились ссылкой `/p/<код>`."""
    now = now or now_ms()
    limit = max(1, min(48, limit))
    day = now // DAY_MS
    first = day - 6                       # 7 суток UTC, считая сегодняшние
    if period == "week":
        opens = "(SELECT COUNT(*) FROM list_share_opens o WHERE o.code = l.code AND o.day >= ?)"
        saves = "(SELECT COUNT(*) FROM list_share_saves v WHERE v.code = l.code AND v.at >= ?)"
        cols = f"{opens} AS w_opens, {saves} AS w_saves"
        args: tuple = (first, first * DAY_MS)
        fresh = " AND (l.created_at >= ? OR w_opens + w_saves > 0)"
        fresh_args: tuple = (first * DAY_MS,)
    else:
        cols, args, fresh, fresh_args = "l.opens AS w_opens, l.saves AS w_saves", (), "", ()
    # один снимок на пару (автор, название): лучший счёт, при равенстве свежий
    rows = con.execute(
        f"SELECT * FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY user_id, json_extract(data_json, '$.name')"
        f" ORDER BY w_opens + {SAVE_WEIGHT} * w_saves DESC, created_at DESC) AS rn FROM ("
        f"SELECT l.code, l.kind, l.data_json, l.user_id, l.source, l.created_at, u.username, u.display_name, {cols}"
        " FROM list_shares l JOIN users u ON u.id = l.user_id"
        f" WHERE l.retired IS NULL AND (l.expires_at IS NULL OR l.expires_at > ?) AND u.banned = 0 AND {_open_sql('privacy.playlists', ('everyone',))}"
        " AND l.user_id NOT IN (SELECT user_id FROM user_blocks WHERE blocked_id = ?)"
        f"{fresh})) WHERE rn = 1 ORDER BY w_opens + {SAVE_WEIGHT} * w_saves DESC, created_at DESC LIMIT ?",
        (*args, now, viewer_id or "", *fresh_args, limit * 4)).fetchall()
    from . import public_profile   # не наверху: public_profile → … → community
    items = []
    hidden: dict[str, set[str]] = {}   # автор → его скрытые плейлисты, читаем один раз
    for r in rows:
        if len(items) >= limit:
            break
        source = r["source"] or ""
        if source.startswith("pl:"):
            if r["user_id"] not in hidden:
                hidden[r["user_id"]] = public_profile.hidden_of(con, r["user_id"])
            if source[3:] in hidden[r["user_id"]]:
                continue
        try:
            data = json.loads(r["data_json"])
        except ValueError:
            continue
        items.append({"code": r["code"], "kind": r["kind"], "title": data.get("name") or "",
                      "owner": friends.member(con, {"id": r["user_id"], "username": r["username"], "display_name": r["display_name"]}),
                      "track_count": data.get("total") or len(data.get("tracks") or []), "covers": _covers(data),
                      "opens": r["w_opens"], "saves": r["w_saves"]})
    return {"period": period, "items": items}
