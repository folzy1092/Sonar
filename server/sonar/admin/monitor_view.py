"""Подготовка данных страницы мониторинга для владельца."""
from __future__ import annotations

import math
import sqlite3
import time
from contextlib import closing
from pathlib import Path

from .. import backup_jobs, monitoring
from ..db import kv_get

PERIODS = {"hour": ("Час", 3600), "day": ("Сутки", 86400), "week": ("Неделя", 7 * 86400)}
BACKUP_STATES = {
    "ok": "Сохранена", "unconfigured": "Не настроено", "archive_failed": "Сбой создания",
    "upload_failed": "Сбой отправки", "disk_failed": "Сбой записи", "retention_failed": "Сбой очистки",
    "stale": "Давно нет успешной копии", "scheduled": "Ожидается следующая копия",
}


def _number(value):
    return value if isinstance(value, (int, float)) and math.isfinite(value) else None


def _chart(samples, start, end, label, unit, value, *, gap_aware=False, ceiling=None):
    readings = [(row, _number(value(row))) for row in samples]
    top = ceiling or max((val for _, val in readings if val is not None), default=0) or 1
    points, runs = [], []
    previous_at = None

    def split():
        if points:
            runs.append(" ".join(points))
            points.clear()

    for row, val in readings:
        at = row["at"]
        # A compacted batch can have missing slots inside it. Still show its observed value,
        # but as a separate point, not a continuous line spanning the outage.
        incomplete = gap_aware and at - row["first_at"] != (row["sample_count"] - 1) * monitoring.INTERVAL_S
        between = gap_aware and previous_at is not None and row["first_at"] - previous_at > monitoring.INTERVAL_S
        if val is None or incomplete or between:
            split()
        if val is not None:
            x = max(0, min(360, 360 * (at - start) / max(end - start, 1)))
            points.append(f"{x:.1f},{94 - 90 * val / top:.1f}")
        if incomplete:
            split()
        previous_at = at
    split()
    return {"label": label, "unit": unit, "runs": runs, "peak": round(top, 1), "last": readings[-1][1] if readings else None}


def _error_rate(total):
    requests = total["requests"]
    return 100 * total["errors"] / requests if requests else None


def _backup_info(con, now):
    def value(key):
        try:
            return _number(float(kv_get(con, key) or 0)) or None
        except ValueError:
            return None

    state = (kv_get(con, backup_jobs.CURRENT_STATE) or kv_get(con, backup_jobs.STATE)
             or kv_get(con, backup_jobs.LEGACY_STATE))
    verified = value(backup_jobs.VERIFIED)
    limit = backup_jobs.VERIFICATION_MAX_AGE_DAYS
    return {
        "state": BACKUP_STATES.get(state, "Нет данных"),
        "local": kv_get(con, backup_jobs.STORAGE_MODE) == "local",
        "notice_pending": bool(kv_get(con, backup_jobs.PENDING_NOTICE)),
        "last": value(backup_jobs.LAST), "duration": value(backup_jobs.DURATION), "verified": verified,
        "verification_overdue": state != "unconfigured" and verified is not None and 0 < verified < now - limit * 86400,
        "verification_max_age_days": limit,
    }


def data(con, period: str, now: int | None = None):
    now = int(time.time()) if now is None else now
    start = now - PERIODS[period][1]
    samples = monitoring.history(con, start, max_points=180, until=now)
    latest = samples[-1] if samples else None
    charts = [
        _chart(samples, start, now, "CPU процесса", "%", lambda s: s["resources"].get("cpu_process_pct")),
        _chart(samples, start, now, "CPU узла", "%", lambda s: s["resources"].get("cpu_host_pct")),
        _chart(samples, start, now, "RSS процесса", "МиБ", lambda s: _mib(s["resources"].get("rss_bytes"))),
        _chart(samples, start, now, "API p95", "мс", lambda s: s["totals"]["api"].get("p95_ms")),
    ]
    for kind, label in (("api", "API"), ("download", "Загрузки файлов")):
        charts.extend([
            _chart(samples, start, now, f"{label} · число запросов", "за 30 с",
                   lambda s, k=kind: s["totals"][k]["requests"] / s["sample_count"], gap_aware=True),
            _chart(samples, start, now, f"{label} · доля 5xx", "%",
                   lambda s, k=kind: _error_rate(s["totals"][k]), gap_aware=True, ceiling=100),
        ])
    for key, label in (("db", "Свободно на томе БД"), ("files", "Свободно на томе файлов"), ("backups", "Свободно на томе копий")):
        charts.append(_chart(samples, start, now, label, "%", lambda s: s["resources"].get("volumes", {}).get(key, {}).get("free_pct")))
    return {"last": latest, "charts": charts, "backup": _backup_info(con, now), "periods": PERIODS, "period": period}


def _mib(value):
    return value / 2**20 if value is not None else None


def read_path(path: Path, period: str):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=1)) as con:
        con.row_factory = sqlite3.Row
        return data(con, period)
