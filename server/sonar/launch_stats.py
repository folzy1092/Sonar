"""Статистика добровольных запусков без идентификаторов в долгой истории.

Событие принимается до 14 суток после его времени. Исход относится к запуску
не позже семи суток после него. День закрывается целиком спустя 21 сутки; до
закрытия результат можно скорректировать поздней доставкой. Отсутствующий
исход остаётся неизвестным. Затем сырые события удаляются, а обезличенные
дневные итоги хранятся 90 дней. Уникальные установки за закрытый период не
вычисляются: суммирование дневных уникальных значений было бы неверным.
"""
from __future__ import annotations

from .db import now_ms, tx

DAY_MS = 86_400_000
MAX_DURATION_MS = 7 * DAY_MS
DELIVERY_MS = 14 * DAY_MS
AGGREGATE_MS = 90 * DAY_MS
DIMENSIONS = ("platform", "app_version", "build_id", "channel", "os_major", "device_family")


def _closed_before(now: int) -> int:
    return (now - DELIVERY_MS - MAX_DURATION_MS) // DAY_MS * DAY_MS


def compact(con, now: int | None = None) -> None:
    at = now if now is not None else now_ms()
    cutoff = _closed_before(at)
    with tx(con):
        # В этот момент старые запуски уже нельзя прислать, как и их исход в окне 7 дней.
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
        # Сиротский исход уже не встретит допустимый запуск.
        con.execute("DELETE FROM telemetry_launch_events WHERE kind != 'start' AND occurred_at < ?", (cutoff,))
        con.execute("DELETE FROM telemetry_launch_daily WHERE day < ?", ((at - AGGREGATE_MS) // DAY_MS * DAY_MS,))


def snapshot(con, since: int, until: int, filters: dict | None = None, now: int | None = None) -> dict:
    """Срез [since, until); границы — UTC-дни, фильтры только из белого списка.

    Число затронутых установок доступно только по непереведённым в агрегаты
    наблюдениям. При использовании архивных строк возвращаем None, а не
    несопоставимую сумму дневных уникальных значений.
    """
    if since % DAY_MS or until % DAY_MS or since >= until:
        raise ValueError("границы периода — начало суток UTC")
    filters = filters or {}
    if set(filters) - set(DIMENSIONS):
        raise ValueError("неизвестный фильтр")
    at = now if now is not None else now_ms()
    compact(con, at)
    where = " AND ".join(f"s.{key} = ?" for key in filters)
    condition = (" AND " + where) if where else ""
    params = tuple(filters.values())
    daily = con.execute("""
        SELECT s.day, s.platform, s.app_version, s.build_id, s.channel, s.os_major, s.device_family,
               s.category, s.fingerprint, s.starts, s.clean, s.crashes, s.unknown, s.installations,
               s.clean_installations, s.crashes_installations, s.unknown_installations
        FROM telemetry_launch_daily s WHERE s.day >= ? AND s.day < ?
        """ + condition, (since, until, *params)).fetchall()
    raw = con.execute("""
        SELECT (s.occurred_at / ?) * ? AS day, s.platform,s.app_version,s.build_id,s.channel,s.os_major,s.device_family,
               coalesce(o.category,'') AS category,coalesce(o.fingerprint,'') AS fingerprint,
               count(*) AS starts,
               sum(CASE WHEN o.kind='clean' THEN 1 ELSE 0 END) AS clean,
               sum(CASE WHEN o.kind='crash' THEN 1 ELSE 0 END) AS crashes,
               sum(CASE WHEN o.kind IS NULL THEN 1 ELSE 0 END) AS unknown,
               count(DISTINCT s.installation_id) AS installations,
               count(DISTINCT CASE WHEN o.kind='clean' THEN s.installation_id END) AS clean_installations,
               count(DISTINCT CASE WHEN o.kind='crash' THEN s.installation_id END) AS crashes_installations,
               count(DISTINCT CASE WHEN o.kind IS NULL THEN s.installation_id END) AS unknown_installations
        FROM telemetry_launch_events s LEFT JOIN telemetry_launch_events o
        ON o.observation_id=s.observation_id AND o.kind IN ('clean','crash')
        AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
        WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?
        """ + condition + " GROUP BY 1,2,3,4,5,6,7,8,9", (DAY_MS, DAY_MS, MAX_DURATION_MS, since, until, *params)).fetchall()
    entries = [dict(r) for r in (*daily, *raw)]
    totals = {key: sum(r[key] for r in entries) for key in ("starts", "clean", "crashes", "unknown")}
    completed = totals["clean"] + totals["crashes"]
    totals["completed"] = completed
    totals["crash_free_rate"] = totals["clean"] / completed if completed else None
    if since < _closed_before(at):
        totals["affected_installations"] = None
    else:
        totals["affected_installations"] = con.execute("""
            SELECT count(DISTINCT s.installation_id) FROM telemetry_launch_events s
            JOIN telemetry_launch_events o ON o.observation_id=s.observation_id AND o.kind='crash'
               AND o.occurred_at BETWEEN s.occurred_at AND s.occurred_at + ?
            WHERE s.kind='start' AND s.occurred_at >= ? AND s.occurred_at < ?
            """ + condition, (MAX_DURATION_MS, since, until, *params)).fetchone()[0]
    # Уникальные установки каждого исхода нужны только как порог раскрытия.
    # Максимум по группам — гарантированная нижняя граница, даже если группы пересекаются.
    totals["installation_lower_bound"] = max((r["installations"] for r in entries), default=0)
    totals["outcome_lower_bounds"] = {
        k: max((r[k + "_installations"] for r in entries), default=0)
        for k in ("clean", "crashes", "unknown")
    }
    return {"totals": totals, "rows": entries}
