"""Дашборд админки: всё в уникальных пользователях (docs/ADMIN.md, PACK_1 §5а).

Источники — что сервер уже знает, даже без событий клиентов: «открыл плеер» — событие (`open` от ПК и iPhone),
прослушивание из синка (`plays`), запрос устройства (`sessions.last_seen_at`) или снимок плеера
(`player_state.heartbeat_at`) за день; «слушал» и все счёты треков — только `plays` (события `play` клиенты не шлют).
В `sessions` и `player_state` лежит только последний заход: для окна «по сегодня» это точно, для прошлых дней — нижняя
граница, поэтому сравнение периодов и график по дням их не берут. Прослушивания группируются в SQL по часам (индекс
`plays_time`), день по поясу админки — на час, а не на строку. Пустая база даёт нули и пустые списки.
"""
from __future__ import annotations

import json
import sqlite3
from collections import defaultdict
from datetime import date, datetime, time, timedelta
from functools import lru_cache

from ..db import now_ms
from ..track_meta import track_titles
from ..events import day_of, service_of, tz
from ..subs import DAY_MS, PLAN_ORDER

# VK убран (2026-11-25): старые прослушивания `vk` встанут в конец, как любой незнакомый сервис
SERVICE_ORDER = ["soundcloud", "yandex", "youtube", "spotify", "local"]
# «Сейчас слушают»: снимок плеера свежее этого — как `api/integrations.py` STALE_MS у `/oauth/now` и бота (тест сверяет)
LIVE_MS = 90_000


def today(now: int | None = None) -> str:
    return day_of(now or now_ms())


def shift(day: str, n: int) -> str:
    return (date.fromisoformat(day) + timedelta(days=n)).isoformat()


def days_between(start: str, end: str) -> list[str]:
    a, b = date.fromisoformat(start), date.fromisoformat(end)
    return [(a + timedelta(days=i)).isoformat() for i in range((b - a).days + 1)]


def day_start_ms(day: str) -> int:
    return int(datetime.combine(date.fromisoformat(day), time(), tz()).timestamp() * 1000)


def _one(con, sql, args=()) -> int:
    return con.execute(sql, args).fetchone()[0] or 0


# ---- активность ----

HOUR_MS = 3_600_000


def _span(start: str, end: str) -> tuple[int, int]:
    return day_start_ms(start), day_start_ms(shift(end, 1))


@lru_cache(maxsize=50_000)
def _hour_day(hour: int, zone: str) -> str:
    """День по поясу админки для часа с начала эпохи: прослушивания группируем по часам в SQL, а не по строкам
    (у поясов с целым часовым сдвигом — точно)."""
    return day_of(hour * HOUR_MS)


def _zone_key() -> str:
    return str(tz())


def _seen(con: sqlite3.Connection, start: str, end: str, live: bool = True) -> set[tuple[str, str]]:
    """(день, пользователь) — кто открывал Sonar: события и прослушивания; `live` — ещё запросы устройств и снимки
    плеера. Там хранится только последний заход, поэтому для сравнения периодов и графика по дням `live=False`
    (иначе прошлые дни без них, а последний — с ними: выглядит как рост)."""
    lo, hi = _span(start, end)
    z = _zone_key()
    out = {(r[0], r[1]) for r in con.execute("SELECT DISTINCT day, user_id FROM events WHERE day BETWEEN ? AND ?",
                                              (start, end))}
    out |= _listeners(con, start, end)
    if live:
        for sql in ("SELECT DISTINCT last_seen_at / 3600000, user_id FROM sessions WHERE last_seen_at >= ? AND last_seen_at < ?",
                    "SELECT DISTINCT heartbeat_at / 3600000, user_id FROM player_state WHERE heartbeat_at >= ? AND heartbeat_at < ?"):
            out |= {(_hour_day(r[0], z), r[1]) for r in con.execute(sql, (lo, hi))}
    return out


def _listeners(con: sqlite3.Connection, start: str, end: str) -> set[tuple[str, str]]:
    lo, hi = _span(start, end)
    z = _zone_key()
    return {(_hour_day(r[0], z), r[1]) for r in con.execute(
        "SELECT DISTINCT played_at / 3600000, user_id FROM plays WHERE played_at >= ? AND played_at < ?", (lo, hi))}


def _per_ref(con: sqlite3.Connection, start: str, end: str) -> list[sqlite3.Row]:
    """Прослушивания за период по (трек, человек): сколько раз и исполнитель."""
    return con.execute("SELECT ref, user_id, COUNT(*) AS n, MAX(artist) AS artist FROM plays"
                       " WHERE played_at >= ? AND played_at < ? GROUP BY ref, user_id", _span(start, end)).fetchall()


def _per_hour(con: sqlite3.Connection, start: str, end: str) -> list[sqlite3.Row]:
    return con.execute("SELECT played_at / 3600000 AS h, COUNT(*) AS n FROM plays WHERE played_at >= ? AND played_at < ?"
                       " GROUP BY h", _span(start, end)).fetchall()


def _registrations(con: sqlite3.Connection, start: str, end: str) -> int:
    return _one(con, "SELECT COUNT(*) FROM users WHERE created_at >= ? AND created_at < ?", _span(start, end))


def summary(con: sqlite3.Connection, start: str, end: str, live: bool = True) -> dict:
    openers = len({u for _, u in _seen(con, start, end, live)})
    listeners = len({u for _, u in _listeners(con, start, end)})
    plays = _one(con, "SELECT COUNT(*) FROM plays WHERE played_at >= ? AND played_at < ?", _span(start, end))
    return {"openers": openers, "listeners": listeners, "idle": openers - listeners, "plays": plays,
            "per_listener": round(plays / listeners, 1) if listeners else None,
            "listen_share": round(listeners * 100 / openers) if openers else None,
            "registrations": _registrations(con, start, end)}


def active(con: sqlite3.Connection, end: str) -> dict:
    dau, wau, mau = (len({u for _, u in _seen(con, shift(end, 1 - n), end)}) for n in (1, 7, 30))
    return {"dau": dau, "wau": wau, "mau": mau, "stickiness": round(dau * 100 / mau) if mau else None}


def by_service(con: sqlite3.Connection, start: str, end: str) -> list[dict]:
    users: dict = defaultdict(set)
    plays: dict = defaultdict(int)
    for r in _per_ref(con, start, end):
        k = service_of(r["ref"])
        users[k].add(r["user_id"])
        plays[k] += r["n"]
    keys = SERVICE_ORDER + sorted(k for k in users if k not in SERVICE_ORDER and k)
    out = [{"key": k, "users": len(users.get(k, ())), "plays": plays.get(k, 0)}
           for k in keys if k != "local" or k in users]
    if None in users:
        out.append({"key": None, "users": len(users[None]), "plays": plays[None]})
    return out


def by_platform(con: sqlite3.Connection, start: str, end: str) -> list[dict]:
    """Кто открывал на платформе (события + устройства, заходившие за период) и сколько из них слушали."""
    lo, hi = _span(start, end)
    users: dict = defaultdict(set)
    for r in con.execute("SELECT DISTINCT platform, user_id FROM events WHERE day BETWEEN ? AND ?", (start, end)):
        users[r[0]].add(r[1])
    for r in con.execute("SELECT DISTINCT platform, user_id FROM sessions WHERE last_seen_at >= ? AND last_seen_at < ?",
                         (lo, hi)):
        users[r[0]].add(r[1])
    # у прослушиваний из синка платформы нет: слушатель засчитан платформам, где он открывал Sonar за период
    heard = {r[0] for r in con.execute("SELECT DISTINCT user_id FROM plays WHERE played_at >= ? AND played_at < ?", (lo, hi))}
    keys = ["windows", "ios"] + sorted(k for k in users if k not in ("windows", "ios"))
    return [{"key": k, "users": len(users.get(k, ())), "listeners": len(users.get(k, set()) & heard)} for k in keys]


def series(con: sqlite3.Connection, start: str, end: str) -> list[dict]:
    """По дням: открыли, слушали, треков, регистраций, новых подписок. Пустые дни — нули. «Открыли» — без снимков
    последнего захода (`_seen(live=False)`), иначе последний день выглядит скачком."""
    days = days_between(start, end)
    out = {d: {"day": d, "openers": 0, "listeners": 0, "plays": 0, "registrations": 0, "subs": 0} for d in days}
    seen: dict = defaultdict(set)
    heard: dict = defaultdict(set)
    for d, u in _seen(con, start, end, live=False):
        seen[d].add(u)
    for d, u in _listeners(con, start, end):
        heard[d].add(u)
    for d in days:
        out[d]["openers"] = len(seen[d])
        out[d]["listeners"] = len(heard[d])
    z = _zone_key()
    for r in _per_hour(con, start, end):
        d = _hour_day(r["h"], z)
        if d in out:
            out[d]["plays"] += r["n"]
    lo, hi = _span(start, end)
    # Регистраций и подписок — единицы в день, день по местному поясу считаем здесь (SQLite не знает переходов на летнее время).
    for r in con.execute("SELECT created_at FROM users WHERE created_at >= ? AND created_at < ?", (lo, hi)):
        d = day_of(r["created_at"])
        if d in out:
            out[d]["registrations"] += 1
    for r in con.execute("SELECT created_at FROM subscriptions WHERE created_at >= ? AND created_at < ?", (lo, hi)):
        d = day_of(r["created_at"])
        if d in out:
            out[d]["subs"] += 1
    return list(out.values())


def top_tracks(con: sqlite3.Connection, start: str, end: str, n: int = 10) -> list[dict]:
    acc: dict[str, dict] = {}
    for r in _per_ref(con, start, end):
        a = acc.setdefault(r["ref"], {"ref": r["ref"], "title": None, "artist": None, "service": service_of(r["ref"]),
                                      "users": set(), "plays": 0})
        a["users"].add(r["user_id"])
        a["plays"] += r["n"]
        a["artist"] = a["artist"] or r["artist"] or None
    rows = sorted(acc.values(), key=lambda a: (-len(a["users"]), -a["plays"], a["ref"]))[:n]
    names = track_titles(con, [a["ref"] for a in rows], {a["ref"]: a["users"] for a in rows})
    for a in rows:
        a["users"] = len(a["users"])
        title, artist = names.get(a["ref"], (None, None))
        a["title"] = title or a["ref"]
        a["artist"] = a["artist"] or artist
    return rows


def top_artists(con: sqlite3.Connection, start: str, end: str, n: int = 10) -> list[dict]:
    acc: dict[str, dict] = {}
    for r in con.execute("SELECT MAX(artist) AS artist, user_id, COUNT(*) AS n FROM plays WHERE played_at >= ?"
                         " AND played_at < ? AND artist != '' GROUP BY lower(artist), user_id", _span(start, end)):
        name = r["artist"].strip()
        a = acc.setdefault(name.lower(), {"artist": name, "users": set(), "plays": 0})
        a["users"].add(r["user_id"])
        a["plays"] += r["n"]
    rows = sorted(acc.values(), key=lambda a: (-len(a["users"]), -a["plays"], a["artist"].lower()))[:n]
    return [{"artist": a["artist"], "users": len(a["users"]), "plays": a["plays"]} for a in rows]


def heatmap(con: sqlite3.Connection, start: str, end: str) -> list[list[int]]:
    """Прослушивания по дням недели (0 = пн) и часам в поясе админки — 7 × 24."""
    grid = [[0] * 24 for _ in range(7)]
    zone = tz()
    for r in _per_hour(con, start, end):
        t = datetime.fromtimestamp(r["h"] * HOUR_MS / 1000, zone)
        grid[t.weekday()][t.hour] += r["n"]
    return grid


def _privacy(con: sqlite3.Connection, user_id: str, key: str) -> str:
    r = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'setting' AND key = ?",
                    (user_id, key)).fetchone()
    try:
        v = json.loads(r["value_json"]) if r and r["value_json"] else None
    except ValueError:
        v = None
    return v if isinstance(v, str) else "everyone"


def now_listening(con: sqlite3.Connection, now: int | None = None, owner: bool = True) -> list[dict]:
    """Кто играет прямо сейчас (свежий снимок плеера). Скрывший «Сейчас играет» от всех — без имени и трека;
    помощнику (`owner=False`) — так же и «только друзьям»."""
    now = now or now_ms()
    out = []
    for r in con.execute(
            "SELECT p.user_id, p.state_json, p.heartbeat_at, u.username FROM player_state p JOIN users u ON u.id = p.user_id"
            " WHERE p.is_playing = 1 AND p.heartbeat_at >= ? ORDER BY p.heartbeat_at DESC LIMIT 50", (now - LIVE_MS,)):
        seen_by = _privacy(con, r["user_id"], "privacy.now_playing")
        if seen_by == "nobody" or (not owner and seen_by != "everyone"):
            out.append({"user_id": None, "username": None, "title": None, "artist": None, "ref": None, "hidden": True})
            continue
        try:
            st = json.loads(r["state_json"] or "{}")
        except ValueError:
            st = {}
        meta = st.get("track") if isinstance(st.get("track"), dict) else {}
        ref = st.get("ref") if isinstance(st.get("ref"), str) else None
        out.append({"user_id": r["user_id"], "username": r["username"], "ref": ref, "hidden": False,
                    "title": str(meta.get("title") or "")[:300] or ref, "artist": str(meta.get("artist") or "")[:300] or None})
    return out


def versions(con: sqlite3.Connection, now: int | None = None, days: int = 30) -> list[dict]:
    """Платформа и версия по устройствам, заходившим за 30 дней: видно, все ли обновились после выпуска."""
    now = now or now_ms()
    rows = [dict(r) for r in con.execute(
        "SELECT platform, COALESCE(app_version, '') AS version, COUNT(DISTINCT user_id) AS users FROM sessions"
        " WHERE last_seen_at >= ? GROUP BY platform, version", (now - days * DAY_MS,))]

    def ver(v: str) -> tuple:   # «0.3.12» новее «0.3.9»
        return tuple(int(x) if x.isdigit() else -1 for x in v.split("."))
    return sorted(rows, key=lambda r: (r["platform"], -r["users"], tuple(-x for x in ver(r["version"]))))


def connected_services(con: sqlite3.Connection) -> list[dict]:
    """Сколько человек подключили сервис (по сохранённым входам, сами входы не читаем)."""
    rows = {r["service"]: r["n"] for r in con.execute(
        "SELECT service, COUNT(DISTINCT user_id) AS n FROM service_accounts GROUP BY service")}
    keys = [k for k in SERVICE_ORDER if k != "local"] + sorted(k for k in rows if k not in SERVICE_ORDER)
    return [{"key": k, "users": rows.get(k, 0)} for k in keys if k in rows or k in SERVICE_ORDER]


# ---- динамика: к прошлому периоду, темп, ближайший рубеж ----

MILESTONES = [10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000]


def pct(now: float, before: float) -> int | None:
    """Изменение в процентах; прошлого не было — None (не «+∞%»)."""
    return round((now - before) * 100 / before) if before else None


def compare(con: sqlite3.Connection, start: str, end: str) -> dict:
    """Этот период против прошлого такой же длины (сразу перед ним)."""
    n = len(days_between(start, end))
    # без снимков последнего захода: в прошлом периоде их нет, сравнение показало бы рост, которого не было
    prev = summary(con, shift(start, -n), shift(start, -1), live=False)
    cur = summary(con, start, end, live=False)
    rows = [(k, cur[k], prev[k], pct(cur[k] or 0, prev[k] or 0))
            for k in ("openers", "listeners", "plays", "per_listener", "registrations")]
    return {"prev_start": shift(start, -n), "prev_end": shift(start, -1),
            "rows": [{"key": k, "now": a, "before": b, "delta": d} for k, a, b, d in rows]}


def slope(values: list[float]) -> float:
    """Наклон прямой по методу наименьших квадратов (единиц в день)."""
    n = len(values)
    if n < 2:
        return 0.0
    mx, my = (n - 1) / 2, sum(values) / n
    den = sum((i - mx) ** 2 for i in range(n))
    return sum((i - mx) * (v - my) for i, v in enumerate(values)) / den


def pace(series: list[dict], key: str, ahead: int = 30) -> dict | None:
    """Среднее в день сейчас (последние до 7 дней) и где будет через `ahead` дней, если линия тренда продолжится.
    Меньше 7 дней данных — None: по паре точек тренд не строим."""
    vals = [d[key] for d in series]
    if len(vals) < 7 or not any(vals):
        return None
    now = sum(vals[-7:]) / 7
    k = slope(vals)
    later = max(0.0, now + k * ahead)
    return {"now": round(now, 1), "later": round(later, 1), "per_week": round(k * 7, 1), "delta": pct(later, now)}


def milestone(con: sqlite3.Connection, start: str, end: str, now: int | None = None) -> dict | None:
    """Ближайший круглый рубеж пользователей и когда примерно будет при темпе регистраций за период."""
    now = now or now_ms()
    total = _one(con, "SELECT COUNT(*) FROM users WHERE banned = 0")
    target = next((m for m in MILESTONES if m > total), None)
    if target is None:
        return None
    prev = max([0] + [m for m in MILESTONES if m <= total])
    regs = _registrations(con, start, end)
    per_day = regs / len(days_between(start, end))
    days = None if per_day <= 0 else -(-(target - total) // per_day)
    return {"total": total, "target": target, "per_day": round(per_day, 2),
            "progress": round((total - prev) * 100 / (target - prev)),
            "days": int(days) if days is not None else None,
            "date": day_of(now + int(days) * DAY_MS) if days is not None else None}


# ---- подписки ----

def subscriptions(con: sqlite3.Connection, start: str, end: str, now: int | None = None) -> dict:
    now = now or now_ms()
    lo, hi = day_start_ms(start), day_start_ms(shift(end, 1))
    plans = {r["plan"]: r["n"] for r in con.execute(
        "SELECT plan, COUNT(DISTINCT user_id) AS n FROM subscriptions WHERE started_at <= ? AND ends_at > ? GROUP BY plan",
        (now, now))}
    kinds = {r["kind"]: r["n"] for r in con.execute(
        "SELECT kind, COUNT(DISTINCT user_id) AS n FROM subscriptions WHERE created_at >= ? AND created_at < ? GROUP BY kind",
        (lo, hi))}
    revenue = {r["currency"]: r["s"] for r in con.execute(
        "SELECT currency, SUM(amount) AS s FROM subscriptions WHERE created_at >= ? AND created_at < ? AND amount > 0"
        " GROUP BY currency", (lo, hi))}
    return {"active": sum(plans.values()), "by_plan": [{"plan": p, "users": plans.get(p, 0)} for p in PLAN_ORDER],
            "new": kinds.get("new", 0), "renew": kinds.get("renew", 0), "expiring_7d": expiring(con, 7, now),
            "revenue": revenue}


def expiring(con: sqlite3.Connection, days: int, now: int | None = None) -> int:
    """Сколько человек с действующей подпиской, у которых она кончится в ближайшие N дней (без уже оплаченного продления)."""
    now = now or now_ms()
    return _one(con, "SELECT COUNT(*) FROM (SELECT user_id, MAX(ends_at) AS e FROM subscriptions WHERE ends_at > ?"
                     " GROUP BY user_id HAVING e <= ?)", (now, now + days * DAY_MS))


def renew_rate(con: sqlite3.Connection, now: int | None = None, window_days: int = 90, grace_days: int = 7) -> tuple[int, int]:
    """(продлили, решали) за окно: период кончился за последние 90 дней, продление — новый период в течение 7 дней
    после конца. Кончившиеся меньше 7 дней назад и ещё не продлённые не считаем — человек ещё может продлить."""
    now = now or now_ms()
    grace = grace_days * DAY_MS
    r = con.execute(
        "SELECT SUM(renewed) AS renewed, COUNT(*) AS due FROM ("
        " SELECT s.ends_at, EXISTS (SELECT 1 FROM subscriptions n WHERE n.user_id = s.user_id AND n.id != s.id"
        "   AND n.source != 'gift_campaign' AND n.started_at >= s.ends_at AND n.started_at <= s.ends_at + ?) AS renewed"
        " FROM subscriptions s WHERE s.source != 'gift_campaign' AND s.ends_at >= ? AND s.ends_at < ?"
        " AND NOT EXISTS (SELECT 1 FROM subscriptions g WHERE g.user_id=s.user_id AND g.source='gift_campaign'"
        " AND g.ends_at > g.started_at AND g.started_at >= s.ends_at AND g.started_at <= s.ends_at + ?))"
        " WHERE renewed = 1 OR ends_at <= ?",
        (grace, now - window_days * DAY_MS, now, grace, now - grace)).fetchone()
    return r["renewed"] or 0, r["due"] or 0


def forecast(con: sqlite3.Connection, now: int | None = None, horizon_days: int = 30) -> dict | None:
    """Оценка числа действующих подписок через 30 дней.

    оценка = (действуют сейчас − кончатся за 30 дней) + кончатся × доля продлений + новые за 30 дней.
    Новые — линейный тренд двух последних 30-дневок: 2·последние − прошлые (не меньше 0). Доля продлений —
    из прошлых 90 дней; если решать ещё было некому, берём 50 % и показываем вилку 0–100 %. None — данных нет.
    """
    now = now or now_ms()
    a = _one(con, "SELECT COUNT(DISTINCT user_id) FROM subscriptions WHERE started_at <= ? AND ends_at > ?", (now, now))
    e = expiring(con, horizon_days, now)
    span = horizon_days * DAY_MS
    q = "SELECT COUNT(DISTINCT user_id) FROM subscriptions WHERE kind = 'new' AND source != 'gift_campaign' AND created_at >= ? AND created_at < ?"
    last, prev = _one(con, q, (now - span, now)), _one(con, q, (now - 2 * span, now - span))
    if a + last + prev == 0:
        return None
    renewed, due = renew_rate(con, now)
    rate = renewed / due if due else None
    new_next = max(0, 2 * last - prev)
    new_lo, new_hi = min(last, new_next), max(last, new_next)
    stay = a - e

    def est(r: float, new: float) -> int:
        return max(0, round(stay + e * r + new))

    if rate is None:
        estimate, low, high = est(0.5, new_next), est(0.0, new_lo), est(1.0, new_hi)
    else:
        estimate, low, high = est(rate, new_next), est(max(0.0, rate - 0.15), new_lo), est(min(1.0, rate + 0.15), new_hi)
    avg = con.execute("SELECT AVG(amount) AS a FROM subscriptions WHERE amount > 0 AND created_at >= ?",
                      (now - 90 * DAY_MS,)).fetchone()["a"]
    # Gift expiry is not a measured paid conversion; do not forecast revenue from it.
    paid_expiring = _one(con, "SELECT COUNT(*) FROM (SELECT user_id, MAX(ends_at) AS e"
                         " FROM subscriptions WHERE ends_at > ? GROUP BY user_id HAVING e <= ?) t"
                         " WHERE NOT EXISTS (SELECT 1 FROM subscriptions g WHERE g.user_id=t.user_id"
                         " AND g.ends_at=t.e AND g.ends_at > g.started_at AND g.source='gift_campaign')", (now, now + span))
    paying = paid_expiring * (rate if rate is not None else 0.5) + new_next
    return {"active": a, "expiring": e, "renewed": renewed, "due": due,
            "renew_rate": round(rate * 100) if rate is not None else None, "new_last": last, "new_prev": prev,
            "new_next": new_next, "estimate": estimate, "low": low, "high": high, "horizon_days": horizon_days,
            "revenue": round(paying * avg) if avg else None}


def build(con: sqlite3.Connection, start: str, end: str, now: int | None = None, owner: bool = True) -> dict:
    now = now or now_ms()
    day = today(now)
    series_ = series(con, start, end)
    return {"start": start, "end": end, "today": day, "days": len(days_between(start, end)),
            "today_summary": summary(con, day, day), "period": summary(con, start, end), "active": active(con, end),
            "services": by_service(con, start, end), "platforms": by_platform(con, start, end),
            "series": series_, "top_tracks": top_tracks(con, day, day),
            "top_artists": top_artists(con, day, day), "period_tracks": top_tracks(con, start, end),
            "subs": subscriptions(con, start, end, now), "forecast": forecast(con, now),
            "compare": compare(con, start, end), "milestone": milestone(con, start, end, now),
            # сегодняшний день ещё идёт — в темп не берём, иначе он тянет среднее и тренд вниз
            "pace": {k: pace(series_[:-1] if end == day else series_, k) for k in ("openers", "listeners", "plays")},
            "now_listening": now_listening(con, now, owner), "versions": versions(con, now),
            "connected": connected_services(con), "heatmap": heatmap(con, start, end),
            "period_artists": top_artists(con, start, end)}
