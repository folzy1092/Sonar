"""Ограниченные метрики HTTP, снимки ресурсов и состояния предупреждений."""
from __future__ import annotations

import bisect
import json
import math
import re
import sqlite3
import threading
from collections.abc import Iterable
from dataclasses import dataclass, field
from pathlib import Path

from .db import tx

INTERVAL_S = 30
RETENTION_S = 7 * 24 * 60 * 60
MAX_LABELS = 64
MAX_ROUTE_LENGTH = 160
MAX_HISTORY_POINTS = 600
MAX_SAMPLE_BYTES = 64 * 1024
BUCKET_MS = (5, 10, 25, 50, 100, 250, 500, 750, 1000, 1500, 2000, 3000, 5000,
             10_000, 30_000, 60_000, 120_000, 300_000, 900_000, 3_600_000)
KINDS = {"api": "/api", "download": "/downloads"}
ROUTE_PATTERN = re.compile(r"/[a-zA-Z0-9._{}:/-]+")
RESOURCE_FIELDS = ("cpu_process_pct", "cpu_container_pct", "cpu_host_pct", "rss_bytes",
                   "memory_available_bytes", "memory_limit_bytes")
VOLUME_FIELDS = ("free_bytes", "total_bytes", "free_pct")
VOLUMES = ("db", "files", "backups")

# Пороги предупреждений. Срабатывание и восстановление разведены (гистерезис), чтобы значение у границы не дребезжало.
DISK_ALERT_FREE_PCT = 15       # сработало: свободно меньше 15 %
DISK_RECOVER_FREE_PCT = 17     # восстановилось: свободно больше 17 %
CPU_ALERT_PCT = 90             # сработало: десять минут подряд больше 90 %
CPU_RECOVER_PCT = 85           # восстановилось: хотя бы одна точка окна десяти минут ниже 85 %
API_P95_ALERT_MS = 1000        # сработало: p95 за пять минут больше 1000 мс
API_P95_RECOVER_MS = 800       # восстановилось: p95 за пять минут меньше 800 мс
API_P95_MIN_REQUESTS = 20
ALERT_UNITS = {"disk": "%", "cpu": "%", "api_p95": "мс"}


@dataclass
class _Counts:
    errors: int = 0
    histogram: list[int] = field(default_factory=lambda: [0] * (len(BUCKET_MS) + 1))
    max_ms: int = 0

    def add(self, status: int, elapsed_ms: int) -> None:
        self.errors += int(500 <= status < 600)
        self.histogram[bisect.bisect_left(BUCKET_MS, elapsed_ms)] += 1
        self.max_ms = max(self.max_ms, elapsed_ms)

    def merge(self, other: _Counts) -> None:
        self.errors += other.errors
        for index, count in enumerate(other.histogram):
            self.histogram[index] += count
        self.max_ms = max(self.max_ms, other.max_ms)

    def summary(self) -> dict:
        count = sum(self.histogram)
        output = {"requests": count, "errors": self.errors}
        for percentile in (50, 95, 99):
            output[f"p{percentile}_ms"] = self._percentile(count, percentile)
        return output

    def _percentile(self, count: int, percentile: int) -> int | None:
        if not count:
            return None
        rank = (count * percentile + 99) // 100
        for index, size in enumerate(self.histogram[:-1]):
            rank -= size
            if rank <= 0:
                # Последний запрос может быть существенно быстрее верхней границы корзины.
                return min(BUCKET_MS[index], self.max_ms)
        return self.max_ms


def _belongs_to_kind(kind: str, route: str) -> bool:
    root = KINDS[kind]
    return route == root or route.startswith(root + "/")


def _route_template(route: object) -> bool:
    return isinstance(route, str) and len(route) <= MAX_ROUTE_LENGTH and ROUTE_PATTERN.fullmatch(route) is not None


class Traffic:
    """Запросы меняют только небольшую таблицу в памяти. Метки берутся из зарегистрированных маршрутов."""

    def __init__(self, allowed_routes: Iterable[str] = (), *, max_labels: int = MAX_LABELS):
        if not len(KINDS) <= max_labels <= MAX_LABELS:
            raise ValueError("Invalid traffic limit")
        self._lock = threading.Lock()
        self._allowed = frozenset()
        self._counts: dict[tuple[str, str], _Counts] = {}
        self._max_routes = max_labels - len(KINDS)
        self._routes = 0
        self.allow_routes(allowed_routes)

    def allow_routes(self, routes: Iterable[str]) -> None:
        allowed = frozenset(
            route for route in routes
            if _route_template(route) and any(_belongs_to_kind(kind, route) for kind in KINDS)
        )
        with self._lock:
            self._allowed = allowed

    def record(self, kind: str, route: str | None, status: int, elapsed_seconds: float, *,
               registered: bool = False) -> None:
        """registered разрешён только для шаблона, полученного из объекта роутера."""
        if kind not in KINDS or not math.isfinite(elapsed_seconds) or elapsed_seconds < 0:
            return
        elapsed_ms = math.ceil(min(elapsed_seconds, 24 * 60 * 60) * 1000)
        with self._lock:
            known = route in self._allowed or (registered and _route_template(route))
            name = route if known and _belongs_to_kind(kind, route) else "other"
            counts = self._counts.get((kind, name))
            if counts is None:
                if name != "other" and self._routes >= self._max_routes:
                    name = "other"
                counts = self._counts.get((kind, name))
                if counts is None:
                    counts = self._counts[kind, name] = _Counts()
                    self._routes += int(name != "other")
            counts.add(status, elapsed_ms)

    def drain(self) -> list:
        with self._lock:
            finished = self._counts
            self._counts = {}
            self._routes = 0
        return [[kind, route, counts.errors, counts.max_ms, counts.histogram]
                for (kind, route), counts in sorted(finished.items())]


def _number(value: object) -> int | float | None:
    if type(value) is int:
        return value if 0 <= value < 2**63 else None
    if type(value) is float:
        return value if math.isfinite(value) and 0 <= value < 2**63 else None
    return None


def _resources(values: dict) -> dict:
    resources = {name: _number(values.get(name)) for name in RESOURCE_FIELDS}
    disks = values.get("volumes")
    if not isinstance(disks, dict):
        disks = {}
    resources["volumes"] = {
        role: {name: _number(readings.get(name)) for name in VOLUME_FIELDS}
        for role in VOLUMES if isinstance(readings := disks.get(role), dict)
    }
    return resources


def _load_traffic(rows: list) -> list[tuple[str, str, _Counts]]:
    if not isinstance(rows, list) or len(rows) > MAX_LABELS:
        raise ValueError("Invalid traffic sample")
    result = []
    seen = set()
    for kind, route, errors, max_ms, histogram in rows:
        if (kind not in KINDS or not isinstance(route, str)
                or (route != "other" and not (_route_template(route) and _belongs_to_kind(kind, route)))
                or (kind, route) in seen or type(errors) is not int or type(max_ms) is not int
                or not isinstance(histogram, list) or len(histogram) != len(BUCKET_MS) + 1
                or any(type(count) is not int or not 0 <= count < 2**63 for count in histogram)
                or not 0 <= errors <= sum(histogram) or not 0 <= max_ms <= 86_400_000):
            raise ValueError("Invalid traffic sample")
        seen.add((kind, route))
        result.append((kind, route, _Counts(errors, histogram, max_ms)))
    return result


def _slot(at: int | float) -> int:
    return int(at) // INTERVAL_S * INTERVAL_S


def open_existing(path: Path) -> sqlite3.Connection:
    """Отдельное соединение рабочего цикла. Схему создаёт обычный db.connect при запуске."""
    return sqlite3.connect(path.absolute().as_uri() + "?mode=rw", uri=True, timeout=2, isolation_level=None)


def _dump_traffic(merged: dict[tuple[str, str], _Counts]) -> list:
    """Строки для хранения. Если меток больше лимита, лишние маршруты сливаются в «other» своего вида."""
    named = sorted(key for key in merged if key[1] != "other")
    keep = set(named[:MAX_LABELS - len(KINDS)])
    folded: dict[tuple[str, str], _Counts] = {}
    for key, counts in merged.items():
        target = key if key[1] == "other" or key in keep else (key[0], "other")
        folded.setdefault(target, _Counts()).merge(counts)
    return [[kind, route, counts.errors, counts.max_ms, counts.histogram]
            for (kind, route), counts in sorted(folded.items())]


def _stored_traffic(row: tuple | None) -> dict[tuple[str, str], _Counts]:
    if row is None:
        return {}
    try:
        return {(kind, route): counts for kind, route, counts in _load_traffic(json.loads(row[0]))}
    except (TypeError, ValueError):
        return {}


def record_sample(con: sqlite3.Connection, at: int | float, resource_dict: dict, traffic_buckets: list) -> None:
    """Записывает замер в интервал UTC. Если интервал уже занят, счётчики и гистограммы суммируются,
    ресурсы берутся из нового замера. Старые данные удаляются в той же транзакции."""
    slot = _slot(at)
    incoming = _load_traffic(traffic_buckets)
    resources = json.dumps(_resources(resource_dict), separators=(",", ":"), allow_nan=False)
    with tx(con):
        merged = _stored_traffic(
            con.execute("SELECT traffic_json FROM monitoring_samples WHERE at = ?", (slot,)).fetchone())
        for kind, route, counts in incoming:
            merged.setdefault((kind, route), _Counts()).merge(counts)
        traffic = json.dumps(_dump_traffic(merged), separators=(",", ":"), allow_nan=False)
        if len(traffic) + len(resources) > MAX_SAMPLE_BYTES:
            raise ValueError("Monitoring sample too large")
        con.execute(
            "INSERT INTO monitoring_samples (at, resources_json, traffic_json) VALUES (?, ?, ?) "
            "ON CONFLICT(at) DO UPDATE SET resources_json=excluded.resources_json, traffic_json=excluded.traffic_json",
            (slot, resources, traffic),
        )
        con.execute("DELETE FROM monitoring_samples WHERE at < ?", (slot - RETENTION_S,))


def _summary(traffic: list[tuple[str, str, _Counts]]) -> tuple[dict, list]:
    totals = {kind: _Counts() for kind in KINDS}
    routes = []
    for kind, route, counts in traffic:
        totals[kind].merge(counts)
        routes.append({"kind": kind, "route": route, **counts.summary()})
    return {kind: counts.summary() for kind, counts in totals.items()}, routes


def _decode(row: tuple) -> tuple[int, dict, list] | None:
    try:
        return row[0], _resources(json.loads(row[1])), _load_traffic(json.loads(row[2]))
    except (TypeError, ValueError, AttributeError):
        return None


def _peak(values: Iterable, pick=max):
    present = [value for value in values if value is not None]
    return pick(present) if present else None


# Свёртка замеров одного интервала графика: пики для нагрузки, сумма для счётчиков.
# Для «свободно» пик — минимум: худшее значение, а не самое свободное.
_MIN_RESOURCES = {"memory_available_bytes"}
_MIN_VOLUME_FIELDS = {"free_bytes", "free_pct"}


def _fold_resources(items: list[dict]) -> dict:
    folded = {name: _peak((item[name] for item in items), min if name in _MIN_RESOURCES else max)
              for name in RESOURCE_FIELDS}
    folded["volumes"] = {
        role: {name: _peak((item["volumes"][role][name] for item in items if role in item["volumes"]),
                           min if name in _MIN_VOLUME_FIELDS else max)
               for name in VOLUME_FIELDS}
        for role in VOLUMES if any(role in item["volumes"] for item in items)
    }
    return folded


def _fold_summaries(items: list[dict]) -> dict:
    folded = {name: sum(item[name] for item in items) for name in ("requests", "errors")}
    for name in ("p50_ms", "p95_ms", "p99_ms"):
        folded[name] = _peak(item[name] for item in items)
    return folded


def _fold_samples(batch: list[tuple[int, dict, list]]) -> dict:
    totals = {kind: [] for kind in KINDS}
    routes: dict[tuple[str, str], list[dict]] = {}
    for _, _, traffic in batch:
        sample_totals, sample_routes = _summary(traffic)
        for kind, summary in sample_totals.items():
            totals[kind].append(summary)
        for item in sample_routes:
            routes.setdefault((item["kind"], item["route"]), []).append(item)
    return {
        "at": batch[-1][0],
        "first_at": batch[0][0],
        "sample_count": len(batch),
        "resources": _fold_resources([resources for _, resources, _ in batch]),
        "totals": {kind: _fold_summaries(items) for kind, items in totals.items()},
        "routes": [{"kind": kind, "route": route, **_fold_summaries(items)}
                   for (kind, route), items in sorted(routes.items())],
    }


def history(con: sqlite3.Connection, since: int | float, max_points: int = 240, *,
            until: int | float | None = None) -> list[dict]:
    """Точки графика: в каждом интервале пики CPU, памяти и задержек, суммы запросов и ошибок.
    Периоды без замеров не подменяются нулями."""
    max_points = max(1, min(max_points, MAX_HISTORY_POINTS))
    bounds = (since, until if until is not None else 2**63 - 1)
    start, end = con.execute("SELECT MIN(at), MAX(at) FROM monitoring_samples WHERE at BETWEEN ? AND ?", bounds).fetchone()
    if start is None:
        return []
    width = max(INTERVAL_S, (end - start + INTERVAL_S + max_points - 1) // max_points)
    rows = con.execute(
        "SELECT at, resources_json, traffic_json FROM monitoring_samples WHERE at BETWEEN ? AND ? ORDER BY at", bounds)
    snapshots = []
    batch: list[tuple[int, dict, list]] = []
    group = None
    for row in rows:
        if (sample := _decode(row)) is None:
            continue
        key = (sample[0] - start) // width
        if batch and key != group:
            snapshots.append(_fold_samples(batch))
            batch = []
        group = key
        batch.append(sample)
    if batch:
        snapshots.append(_fold_samples(batch))
    return snapshots


def _alert_values(con: sqlite3.Connection, now: int | float) -> dict[str, int | float]:
    """Текущие значения метрик для предупреждений. Метрика без достаточных данных в словарь не попадает."""
    now_slot = _slot(now)
    rows = con.execute(
        "SELECT at, resources_json, traffic_json FROM monitoring_samples WHERE at BETWEEN ? AND ? ORDER BY at",
        (now_slot - 600 - INTERVAL_S, now_slot),
    )
    samples = {sample[0]: sample[1:] for row in rows if (sample := _decode(row)) is not None}
    latest = max(samples, default=None)
    if latest is None or now - latest >= 2 * INTERVAL_S:
        return {}
    values = {}
    free = [
        volume["free_pct"] for volume in samples[latest][0]["volumes"].values()
        if volume["free_pct"] is not None and 0 <= volume["free_pct"] <= 100
    ]
    if free:
        values["disk"] = min(free)
    cpu = []
    for at in range(latest - 600, latest + INTERVAL_S, INTERVAL_S):
        if at not in samples:
            break
        resource = samples[at][0]
        percent = resource["cpu_container_pct"]
        if percent is None:
            percent = resource["cpu_host_pct"]
        if percent is None:
            break
        cpu.append(percent)
    else:
        values["cpu"] = min(cpu)
    totals = _Counts()
    for at in range(latest - 300 + INTERVAL_S, latest + INTERVAL_S, INTERVAL_S):
        if at not in samples:
            break
        for kind, _, counts in samples[at][1]:
            if kind == "api":
                totals.merge(counts)
    else:
        summary = totals.summary()
        if summary["requests"] >= API_P95_MIN_REQUESTS:
            values["api_p95"] = summary["p95_ms"]
    return values


# Для каждой метрики: (сработало, восстановилось). Между границами состояние не меняется.
_ALERT_RULES = {
    "disk": (lambda value: value < DISK_ALERT_FREE_PCT, lambda value: value > DISK_RECOVER_FREE_PCT),
    "cpu": (lambda value: value > CPU_ALERT_PCT, lambda value: value < CPU_RECOVER_PCT),
    "api_p95": (lambda value: value > API_P95_ALERT_MS, lambda value: value < API_P95_RECOVER_MS),
}


def format_alert_value(kind: str, value: int | float) -> str:
    """Значение для текста предупреждения: с единицей измерения."""
    unit = ALERT_UNITS.get(kind, "")
    return f"{value:.0f} {unit}".strip()


def evaluate_alerts(con: sqlite3.Connection, now: int | float, *, persist: bool = True) -> list[dict]:
    """Переходы порогов с гистерезисом. Недостаток данных не закрывает действующее предупреждение.

    persist=False ничего не пишет: вызывающий сохраняет переход через confirm_alert после отправки,
    иначе при сбое отправки переход потерялся бы. Неподтверждённый переход вернётся на следующем вызове."""
    events = []
    for kind, value in _alert_values(con, now).items():
        saved = con.execute("SELECT active FROM monitoring_alerts WHERE kind = ?", (kind,)).fetchone()
        was_active = bool(saved[0]) if saved else False
        triggered, recovered = _ALERT_RULES[kind]
        active = not recovered(value) if was_active else triggered(value)
        if active != was_active:
            events.append({"kind": kind, "active": active, "at": int(now), "value": value})
    if persist:
        for event in events:
            confirm_alert(con, event)
    return events


def confirm_alert(con: sqlite3.Connection, event: dict) -> None:
    """Запоминает переход, о котором уже сообщено."""
    with tx(con):
        con.execute(
            "INSERT INTO monitoring_alerts (kind, active, changed_at) VALUES (?, ?, ?) "
            "ON CONFLICT(kind) DO UPDATE SET active=excluded.active, changed_at=excluded.changed_at",
            (event["kind"], int(event["active"]), event["at"]),
        )
