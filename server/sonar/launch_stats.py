"""Статистика добровольных запусков без идентификаторов в долгой истории (контракт v2, docs/API.md §5ж).

Сырые события принимаются не позже 14 суток после начала наблюдения, исход относится к запуску не позже 7 суток после
старта. День старта закрывается через 14 суток после конца его UTC-дня, поэтому сырьё живёт не дольше 15 суток (плюс час
до ближайшей чистки). При закрытии дня события атомарно сворачиваются в `telemetry_launch_daily` (хранится 90 суток),
сырьё удаляется, а соль 14-дневной эпохи псевдонимов удаляется, когда свёрнуты все дни эпохи. Запуск без исхода остаётся
неизвестным. Уникальные установки за закрытый период не вычисляются: суммирование дневных уникальных значений было бы
неверным.

`compact` — плановая чистка (`prune_loop`); `maybe_compact` — то же при приёме событий, не чаще раза в час.
`summary` — выборка для панели владельца: закрытые дни из агрегатов, открытые — из сырых событий.
"""
from __future__ import annotations

from .db import now_ms, tx

DAY_MS = 86_400_000
HOUR_MS = 3_600_000
MAX_DURATION_MS = 7 * DAY_MS         # исход не позже 7 суток после старта
DELIVERY_MS = 14 * DAY_MS            # событие не позже 14 суток после начала наблюдения
EPOCH_MS = 14 * DAY_MS               # эпоха соли псевдонимов
AGGREGATE_MS = 90 * DAY_MS
COMPACT_EVERY_MS = HOUR_MS
DIMENSIONS = ("platform", "app_version", "build_id", "channel", "os_major", "device_family")
PERIOD_DAYS = (7, 30, 90)
# Группы отпечатков меньше этих порогов объединяются в «прочее».
MIN_GROUP_INSTALLATIONS = 3
MIN_GROUP_EVENTS = 5

_last_compact_ms: int | None = None


def _closed_before(now: int) -> int:
    """Старты раньше этой границы (начало суток UTC) уже нельзя дополнить: их день закрыт."""
    return (now - DELIVERY_MS) // DAY_MS * DAY_MS


def compact(con, now: int | None = None) -> None:
    global _last_compact_ms
    at = now if now is not None else now_ms()
    cutoff = _closed_before(at)
    with tx(con):
        con.execute("""
          INSERT INTO telemetry_launch_daily
          (day,platform,app_version,build_id,channel,os_major,device_family,category,fingerprint,
           starts,clean,crashes,unknown,installations,clean_installations,crashes_installations,unknown_installations)
          SELECT (s.occurred_at / ?) * ?, s.platform,s.app_version,s.build_id,s.channel,s.os_major,s.device_family,
                 coalesce(o.category,''), coalesce(o.fingerprint,''), count(*),
                 sum(CASE WHEN o.kind='clean' THEN 1 ELSE 0 END),
                 sum(CASE WHEN o.kind='crash' THEN 1 ELSE 0 END),
                 sum(CASE WHEN o.kind IS NULL THEN 1 ELSE 0 END), count(DISTINCT s.installation_id),
                 count(DISTINCT CASE WHEN o.kind='clean' THEN s.installation_id END),
                 count(DISTINCT CASE WHEN o.kind='crash' THEN s.installation_id END),
                 count(DISTINCT CASE WHEN o.kind IS NULL THEN s.installation_id END)
          FROM telemetry_launch_events s LEFT JOIN telemetry_launch_events o
            ON o.observation_id=s.observation_id AND o.kind IN ('clean','crash')
            AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
          WHERE s.kind='start' AND s.occurred_at < ?
          GROUP BY 1,2,3,4,5,6,7,8,9
          ON CONFLICT(day,platform,app_version,build_id,channel,os_major,device_family,category,fingerprint)
          DO UPDATE SET starts=starts+excluded.starts, clean=clean+excluded.clean,
                        crashes=crashes+excluded.crashes, unknown=unknown+excluded.unknown,
                        installations=max(installations,excluded.installations),
                        clean_installations=max(clean_installations,excluded.clean_installations),
                        crashes_installations=max(crashes_installations,excluded.crashes_installations),
                        unknown_installations=max(unknown_installations,excluded.unknown_installations)
        """, (DAY_MS, DAY_MS, MAX_DURATION_MS, cutoff))
        con.execute("""DELETE FROM telemetry_launch_events WHERE observation_id IN
                     (SELECT observation_id FROM telemetry_launch_events WHERE kind='start' AND occurred_at < ?)""", (cutoff,))
        # Сиротский исход (старт не пришёл) уже не встретит допустимый запуск.
        con.execute("DELETE FROM telemetry_launch_events WHERE kind != 'start' AND observation_started_at < ?", (cutoff,))
        con.execute("DELETE FROM telemetry_launch_daily WHERE day < ?", ((at - AGGREGATE_MS) // DAY_MS * DAY_MS,))
        # Соль эпохи нужна, пока в ней есть несвёрнутые дни: конец эпохи ≤ границы закрытия — все дни свёрнуты.
        con.execute("DELETE FROM telemetry_launch_salts WHERE (epoch + 1) * ? <= ?", (EPOCH_MS, cutoff))
    _last_compact_ms = at


def maybe_compact(con, now: int | None = None) -> bool:
    """Чистка при приёме событий: не чаще раза в час (метка в памяти процесса). → выполнялась ли."""
    at = now if now is not None else now_ms()
    if _last_compact_ms is not None and 0 <= at - _last_compact_ms < COMPACT_EVERY_MS:
        return False
    compact(con, at)
    return True


# ---------------------------------------------------------------- summary для панели

def _filter_clause(filters: dict | None) -> tuple[str, tuple]:
    """` AND s.<измерение> = ?` только для измерений из белого списка; значения — параметрами."""
    filters = filters or {}
    unknown = set(filters) - set(DIMENSIONS)
    if unknown:
        raise ValueError("неизвестный фильтр")
    keys = [k for k in DIMENSIONS if k in filters]
    return "".join(f" AND s.{k} = ?" for k in keys), tuple(filters[k] for k in keys)


def _crash_fingerprints(con, since: int, until: int, clause: str, params: tuple) -> set[tuple[str, str]]:
    """(категория, отпечаток) сбоев со стартом в [since, until): закрытые дни и сырьё."""
    rows = con.execute("SELECT DISTINCT s.category, s.fingerprint FROM telemetry_launch_daily s "
                       "WHERE s.day >= ? AND s.day < ? AND s.fingerprint != ''" + clause, (since, until, *params)).fetchall()
    rows += con.execute("""SELECT DISTINCT o.category, o.fingerprint FROM telemetry_launch_events s
                           JOIN telemetry_launch_events o ON o.observation_id=s.observation_id AND o.kind='crash'
                             AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
                           WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?""" + clause,
                        (MAX_DURATION_MS, since, until, *params)).fetchall()
    return {(r[0], r[1]) for r in rows}


def _version_key(value) -> tuple:
    text = str(value)
    return tuple(int(p) if p.isdigit() else -1 for p in text.split(".")) + (text,)


def _filter_values(con) -> dict[str, list]:
    values: dict[str, list] = {}
    for dim in DIMENSIONS:   # dim — из константы, не из ввода
        found = {r[0] for r in con.execute(f"SELECT DISTINCT {dim} FROM telemetry_launch_daily")}
        found |= {r[0] for r in con.execute(f"SELECT DISTINCT {dim} FROM telemetry_launch_events WHERE kind='start'")}
        values[dim] = sorted(found, key=_version_key if dim in ("app_version", "build_id", "os_major") else str)
    return values


def _split_groups(rows: dict[tuple[str, str], dict]) -> tuple[list[dict], dict | None]:
    """Группы выше порога — как есть, остальные — в одну «прочее» (events, число объединённых групп)."""
    shown, merged_events, merged_groups = [], 0, 0
    for group in sorted(rows.values(), key=lambda g: (-g["events"], g["category"], g["fingerprint"])):
        if group["installations"] >= MIN_GROUP_INSTALLATIONS and group["events"] >= MIN_GROUP_EVENTS:
            shown.append(group)
        else:
            merged_events += group["events"]
            merged_groups += 1
    other = {"events": merged_events, "groups": merged_groups} if merged_groups else None
    return shown, other


def summary(con, now: int, *, days: int, filters: dict | None = None) -> dict:
    """Сводка для панели за последние `days` (7, 30 или 90) UTC-суток, включая текущие.

    Закрытые дни берутся из `telemetry_launch_daily`, открытые — из сырых событий. Фильтры — только измерения из
    `DIMENSIONS`, значения подставляются параметрами. Результат:

    - `since`, `until`, `days`, `starts`, `clean`, `crashes`;
    - `pending` — старт моложе 7 суток без исхода, `unknown` — старше 7 суток без исхода;
    - `crash_free` — `{"value": clean / (clean + crashes) | None, "numerator": clean, "denominator": clean + crashes}`;
    - `affected_installations` — установки со сбоем; считается только по сырым дням, при архивных днях в окне — None («н/д»);
    - `daily` — по дню окна: `day, starts, clean, crashes, pending, unknown` (дни без данных — нули);
    - `groups` — сбои по `(category, fingerprint)`: `events, installations` (для архивных дней — нижняя граница по
      максимуму дневных групп); группы меньше 3 установок или 5 событий объединены в `other` (`events`, `groups`), None, если
      объединять нечего;
    - `new_fingerprints` — показанные группы, которых не было в предыдущем окне той же длины;
      `new_fingerprints_comparable` — False, если предыдущее окно уходит глубже хранения агрегатов (сравнивать нечего);
    - `filter_values` — доступные значения фильтров по каждому измерению.
    """
    if days not in PERIOD_DAYS:
        raise ValueError("период — 7, 30 или 90 суток")
    clause, params = _filter_clause(filters)
    today = now // DAY_MS * DAY_MS
    until = today + DAY_MS
    since = until - days * DAY_MS
    pending_after = now - MAX_DURATION_MS     # старт позже — исход ещё могут прислать

    series = {since + i * DAY_MS: {"day": since + i * DAY_MS, "starts": 0, "clean": 0, "crashes": 0, "pending": 0, "unknown": 0}
              for i in range(days)}
    groups: dict[tuple[str, str], dict] = {}

    def add_group(category: str, fingerprint: str, events: int, installations: int) -> None:
        g = groups.setdefault((category, fingerprint), {"category": category, "fingerprint": fingerprint,
                                                        "events": 0, "installations": 0})
        g["events"] += events
        g["installations"] = max(g["installations"], installations)

    for r in con.execute("""SELECT s.day AS day, s.category AS category, s.fingerprint AS fingerprint, sum(s.starts) AS starts,
                                   sum(s.clean) AS clean, sum(s.crashes) AS crashes, sum(s.unknown) AS unknown,
                                   max(s.crashes_installations) AS crash_installations
                            FROM telemetry_launch_daily s WHERE s.day >= ? AND s.day < ?""" + clause +
                         " GROUP BY 1,2,3", (since, until, *params)):
        day = series[r["day"]]
        for key in ("starts", "clean", "crashes", "unknown"):
            day[key] += r[key]
        if r["fingerprint"]:
            add_group(r["category"], r["fingerprint"], r["crashes"], r["crash_installations"])

    raw_rows = con.execute("""SELECT (s.occurred_at / ?) * ? AS day, coalesce(o.category,'') AS category,
                                     coalesce(o.fingerprint,'') AS fingerprint, count(*) AS starts,
                                     sum(CASE WHEN o.kind='clean' THEN 1 ELSE 0 END) AS clean,
                                     sum(CASE WHEN o.kind='crash' THEN 1 ELSE 0 END) AS crashes,
                                     sum(CASE WHEN o.kind IS NULL AND s.occurred_at > ? THEN 1 ELSE 0 END) AS pending,
                                     sum(CASE WHEN o.kind IS NULL AND s.occurred_at <= ? THEN 1 ELSE 0 END) AS unknown
                              FROM telemetry_launch_events s LEFT JOIN telemetry_launch_events o
                                ON o.observation_id=s.observation_id AND o.kind IN ('clean','crash')
                               AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
                              WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?""" + clause +
                           " GROUP BY 1,2,3",
                           (DAY_MS, DAY_MS, pending_after, pending_after, MAX_DURATION_MS, since, until, *params)).fetchall()
    for r in raw_rows:
        day = series[r["day"]]
        for key in ("starts", "clean", "crashes", "pending", "unknown"):
            day[key] += r[key]
    # Установки по отпечатку — точное число различных по сырым дням (одним запросом, без суммирования по дням).
    for r in con.execute("""SELECT o.category AS category, o.fingerprint AS fingerprint, count(*) AS events,
                                   count(DISTINCT s.installation_id) AS installations
                            FROM telemetry_launch_events s
                            JOIN telemetry_launch_events o ON o.observation_id=s.observation_id AND o.kind='crash'
                              AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
                            WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?""" + clause +
                         " GROUP BY 1,2", (MAX_DURATION_MS, since, until, *params)):
        add_group(r["category"], r["fingerprint"], r["events"], r["installations"])

    daily = list(series.values())
    totals = {key: sum(d[key] for d in daily) for key in ("starts", "clean", "crashes", "pending", "unknown")}
    completed = totals["clean"] + totals["crashes"]
    archived = since < _closed_before(now)
    affected = None if archived else con.execute("""
        SELECT count(DISTINCT s.installation_id) FROM telemetry_launch_events s
        JOIN telemetry_launch_events o ON o.observation_id=s.observation_id AND o.kind='crash'
          AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
        WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?""" + clause,
        (MAX_DURATION_MS, since, until, *params)).fetchone()[0]

    # Сырьё и архив не пересекаются по дням, но у одного отпечатка могут быть строки в обоих источниках.
    shown, other = _split_groups(groups)
    previous_since = since - days * DAY_MS
    previous = _crash_fingerprints(con, previous_since, since, clause, params)
    new = [g for g in shown if (g["category"], g["fingerprint"]) not in previous]
    return {
        "since": since, "until": until, "days": days,
        **totals,
        "crash_free": {"value": totals["clean"] / completed if completed else None,
                       "numerator": totals["clean"], "denominator": completed},
        "affected_installations": affected,
        "daily": daily,
        "groups": shown, "other": other,
        "new_fingerprints": new,
        "new_fingerprints_comparable": previous_since >= (now - AGGREGATE_MS) // DAY_MS * DAY_MS,
        "filter_values": _filter_values(con),
    }
