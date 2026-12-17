import asyncio
import json
import sqlite3
from types import SimpleNamespace
from concurrent.futures import ThreadPoolExecutor

from sonar import db, monitor_runner, monitoring


START = 1_800_000_000
API = "/api/playlists/{playlist_id}"
DOWNLOAD = "/downloads/{channel}/{tag}/{name}"


def _resources(cpu=None, disk=None, container=None):
    return {
        "cpu_host_pct": cpu,
        "cpu_container_pct": container,
        "cpu_process_pct": 12.5,
        "rss_bytes": 100 * 1024**2,
        "memory_available_bytes": 400 * 1024**2,
        "memory_limit_bytes": 500 * 1024**2,
        "volumes": {"db": {"free_pct": disk, "free_bytes": 20_000, "total_bytes": 100_000}},
    }


def _sample(con, at, resource=None, durations=(), downloads=()):
    meter = monitoring.Traffic((API, DOWNLOAD))
    for elapsed in durations:
        meter.record("api", API, 200, elapsed)
    for elapsed in downloads:
        meter.record("download", DOWNLOAD, 200, elapsed)
    monitoring.record_sample(con, at, resource or {}, meter.drain())


def test_routes_count_errors_and_percentiles_by_template(con):
    meter = monitoring.Traffic((API, DOWNLOAD))
    for idx, elapsed in enumerate((0.001, 0.008, 0.050, 0.500, 7.0)):
        meter.record("api", API, 500 if idx == 0 else 200, elapsed)
    meter.record("download", DOWNLOAD, 502, 0.450)
    meter.record("api", "/api/playlists/private-id?token=fiction", 499, 0.250)
    meter.record("api", "/api/playlists/letters-only-user-id", 200, 0.030)
    meter.record("site", API, 500, 0.001)
    monitoring.record_sample(con, START, _resources(cpu=12), meter.drain())
    assert meter.drain() == []
    [snapshot] = monitoring.history(con, START)
    assert snapshot["at"] == START and snapshot["resources"]["cpu_host_pct"] == 12
    labels = {(route["kind"], route["route"]): route for route in snapshot["routes"]}
    assert labels["api", API] == {
        "kind": "api", "route": API, "requests": 5, "errors": 1,
        "p50_ms": 50, "p95_ms": 7000, "p99_ms": 7000,
    }
    assert labels["api", "other"]["requests"] == 2
    assert labels["api", "other"]["errors"] == 0
    assert labels["download", DOWNLOAD]["errors"] == 1
    assert snapshot["totals"]["api"]["requests"] == 7
    assert snapshot["totals"]["download"]["requests"] == 1
    stored = con.execute("SELECT traffic_json FROM monitoring_samples").fetchone()[0]
    assert "private-id" not in stored and "fiction" not in stored and "letters-only-user-id" not in stored


def test_meter_memory_is_bounded_even_with_concurrent_slugs():
    known = tuple(f"/api/known/{idx}" for idx in range(150))
    meter = monitoring.Traffic(known)
    def record(number):
        meter.record("api", f"/api/raw/user-{number}", 200, 0.01)
        meter.record("api", known[number % len(known)], 503, 0.04)
        meter.record("download", f"/downloads/private/{number}", 200, 15)

    with ThreadPoolExecutor(max_workers=8) as threads:
        list(threads.map(record, range(1_000)))
    rows = meter.drain()
    assert len(rows) == monitoring.MAX_LABELS
    assert all(not route.startswith("/api/raw") for _, route, *_ in rows)
    assert sum(sum(histogram) for _, _, _, _, histogram in rows) == 3_000
    assert sum(errors for _, _, errors, _, _ in rows) == 1_000
    assert meter.drain() == []


def test_router_can_mark_templates_without_growing_a_second_registry():
    meter = monitoring.Traffic()
    meter.record("api", API, 200, 0.1, registered=True)
    meter.record("api", DOWNLOAD, 200, 0.1, registered=True)
    meter.record("api", "/api/unsafe?arg=private", 200, 0.1, registered=True)
    assert {(kind, route): sum(hist) for kind, route, _, _, hist in meter.drain()} == {
        ("api", API): 1, ("api", "other"): 2,
    }


def test_storage_prunes_and_history_is_bounded(con):
    for offset in range(0, 20 * monitoring.INTERVAL_S, monitoring.INTERVAL_S):
        _sample(con, START + offset)
    assert monitoring.history(con, START - 1_000_000, 3)[-1]["at"] == START + 19 * monitoring.INTERVAL_S
    assert len(monitoring.history(con, START, 3)) == 3
    stale = START + monitoring.RETENTION_S + 21 * monitoring.INTERVAL_S
    _sample(con, stale, {
        "cpu_host_pct": float("nan"), "raw": "personal value",
        "volumes": {"db": {"free_pct": 10, "path": "/sensitive/path"}, "/different/path": {"free_pct": 99}},
    })
    [sample] = monitoring.history(con, START)
    assert sample["at"] == stale
    assert sample["totals"]["api"]["p95_ms"] is None
    assert sample["resources"]["cpu_host_pct"] is None
    assert sample["resources"]["volumes"]["db"] == {"free_pct": 10, "free_bytes": None, "total_bytes": None}
    stored = con.execute("SELECT resources_json FROM monitoring_samples").fetchone()[0]
    assert "sensitive" not in stored and "personal" not in stored
    assert monitoring.history(con, stale + 1) == []


def test_disk_threshold_notifications_survive_restart(tmp_path):
    path = tmp_path / "monitor.db"
    con = db.connect(path)
    _sample(con, START, _resources(disk=15))
    assert monitoring.evaluate_alerts(con, START) == []
    _sample(con, START + 30, _resources(disk=14.9))
    assert monitoring.evaluate_alerts(con, START + 30) == [
        {"kind": "disk", "active": True, "at": START + 30, "value": 14.9},
    ]
    con.close()

    con = monitoring.open_existing(path)
    try:
        assert monitoring.evaluate_alerts(con, START + 50) == []
        _sample(con, START + 60)
        assert monitoring.evaluate_alerts(con, START + 60) == []
        assert con.execute("SELECT active FROM monitoring_alerts WHERE kind='disk'").fetchone() == (1,)
        _sample(con, START + 90, _resources(disk=17.5))
        assert monitoring.evaluate_alerts(con, START + 90) == [
            {"kind": "disk", "active": False, "at": START + 90, "value": 17.5},
        ]
        assert monitoring.evaluate_alerts(con, START + 91) == []
    finally:
        con.close()


def test_cpu_requires_ten_minutes_without_gaps_and_uses_container_quota(con):
    for offset in range(0, 600, 30):
        _sample(con, START + offset, _resources(cpu=12, container=91))
    assert monitoring.evaluate_alerts(con, START + 570) == []
    _sample(con, START + 600, _resources(cpu=12, container=91))
    assert monitoring.evaluate_alerts(con, START + 600) == [
        {"kind": "cpu", "active": True, "at": START + 600, "value": 91},
    ]
    _sample(con, START + 660, _resources(cpu=10, container=80))
    assert monitoring.evaluate_alerts(con, START + 660) == []  # потерян слот 630
    _sample(con, START + 630, _resources(cpu=90))
    assert monitoring.evaluate_alerts(con, START + 660) == [
        {"kind": "cpu", "active": False, "at": START + 660, "value": 80},
    ]


def test_api_percentile_threshold_ignores_downloads_and_insufficient_traffic(con):
    for offset in range(0, 300, 30):
        _sample(con, START + offset, durations=(1.01, 1.01) if offset else (1.01,), downloads=(30,) * 20)
    assert monitoring.evaluate_alerts(con, START + 270) == []  # 19 API, 200 загрузок
    _sample(con, START + 300, durations=(1.01, 1.01), downloads=(30,) * 20)
    assert monitoring.evaluate_alerts(con, START + 300) == [
        {"kind": "api_p95", "active": True, "at": START + 300, "value": 1010},
    ]
    assert monitoring.evaluate_alerts(con, START + 310) == []
    for offset in range(330, 630, 30):
        _sample(con, START + offset, durations=(0.75, 0.75), downloads=(30,) * 20)
    assert monitoring.evaluate_alerts(con, START + 600) == [
        {"kind": "api_p95", "active": False, "at": START + 600, "value": 750},
    ]


def test_bad_row_and_stale_sample_do_not_make_history_or_alerts_fail(con):
    _sample(con, START, _resources(disk=10))
    assert monitoring.evaluate_alerts(con, START)[0]["active"]
    con.execute("INSERT INTO monitoring_samples VALUES (?, ?, ?)", (START + 30, "invalid-json", "[]"))
    assert len(monitoring.history(con, START)) == 1
    assert monitoring.evaluate_alerts(con, START + 120) == []


def test_monitoring_tables_added_to_existing_db(tmp_path):
    path = tmp_path / "existing.db"
    with sqlite3.connect(path) as old:
        old.execute("CREATE TABLE preexisting_state (value TEXT NOT NULL)")
        old.execute("INSERT INTO preexisting_state VALUES ('kept')")
    con = db.connect(path)
    try:
        _sample(con, START)
        assert monitoring.history(con, START)[0]["at"] == START
        assert con.execute("SELECT value FROM preexisting_state").fetchone()[0] == "kept"
    finally:
        con.close()


def _traffic_rows(con, at):
    return json.loads(con.execute("SELECT traffic_json FROM monitoring_samples WHERE at = ?", (at,)).fetchone()[0])


def test_slot_collision_merges_counters_and_histograms(con):
    _sample(con, START, _resources(cpu=10), durations=(0.001, 0.4), downloads=(0.2,))
    _sample(con, START + 5, _resources(cpu=30), durations=(0.001, 7.0))
    assert con.execute("SELECT COUNT(*) FROM monitoring_samples").fetchone()[0] == 1
    [snapshot] = monitoring.history(con, START)
    assert snapshot["resources"]["cpu_host_pct"] == 30  # ресурсы берутся из последнего замера
    assert snapshot["totals"]["api"]["requests"] == 4
    assert snapshot["totals"]["download"]["requests"] == 1
    assert snapshot["totals"]["api"]["p99_ms"] == 7000
    rows = {(kind, route): (errors, max_ms, sum(hist)) for kind, route, errors, max_ms, hist in _traffic_rows(con, START)}
    assert rows[("api", API)] == (0, 7000, 4)


def test_slot_collision_keeps_label_limit(con):
    first = monitoring.Traffic(tuple(f"/api/first/{idx}" for idx in range(40)))
    second = monitoring.Traffic(tuple(f"/api/second/{idx}" for idx in range(40)))
    for idx in range(40):
        first.record("api", f"/api/first/{idx}", 200, 0.01)
        second.record("api", f"/api/second/{idx}", 200, 0.01)
    monitoring.record_sample(con, START, {}, first.drain())
    monitoring.record_sample(con, START + 1, {}, second.drain())
    rows = _traffic_rows(con, START)
    assert len(rows) <= monitoring.MAX_LABELS
    assert sum(sum(hist) for *_, hist in rows) == 80


def test_alert_hysteresis_for_disk_and_api_latency(con):
    _sample(con, START, _resources(disk=14))
    assert monitoring.evaluate_alerts(con, START)[0]["active"]
    _sample(con, START + 30, _resources(disk=16))  # выше порога срабатывания, но ниже порога восстановления
    assert monitoring.evaluate_alerts(con, START + 30) == []
    _sample(con, START + 60, _resources(disk=17))  # ровно 17 % — ещё не восстановилось
    assert monitoring.evaluate_alerts(con, START + 60) == []
    _sample(con, START + 90, _resources(disk=17.1))
    assert monitoring.evaluate_alerts(con, START + 90) == [
        {"kind": "disk", "active": False, "at": START + 90, "value": 17.1},
    ]
    _sample(con, START + 120, _resources(disk=16))  # снова между границами: не срабатывает
    assert monitoring.evaluate_alerts(con, START + 120) == []

    for offset in range(0, 300, 30):
        _sample(con, START + 1000 + offset, durations=(1.5, 1.5, 1.5, 1.5))
    assert monitoring.evaluate_alerts(con, START + 1270)[0]["kind"] == "api_p95"
    for offset in range(300, 600, 30):  # p95 = 900 мс: ниже порога срабатывания, выше порога восстановления
        _sample(con, START + 1000 + offset, durations=(0.9, 0.9, 0.9, 0.9))
    assert monitoring.evaluate_alerts(con, START + 1570) == []
    for offset in range(600, 900, 30):
        _sample(con, START + 1000 + offset, durations=(0.7, 0.7, 0.7, 0.7))
    assert monitoring.evaluate_alerts(con, START + 1870) == [
        {"kind": "api_p95", "active": False, "at": START + 1870, "value": 700},
    ]


def test_cpu_alert_recovers_only_below_recovery_threshold(con):
    for offset in range(0, 630, 30):
        _sample(con, START + offset, _resources(container=95))
    assert monitoring.evaluate_alerts(con, START + 600)[0]["active"]
    for offset in range(630, 1260, 30):
        _sample(con, START + offset, _resources(container=88))
    assert monitoring.evaluate_alerts(con, START + 1230) == []
    _sample(con, START + 1260, _resources(container=84))
    assert monitoring.evaluate_alerts(con, START + 1260) == [
        {"kind": "cpu", "active": False, "at": START + 1260, "value": 84},
    ]


def test_unconfirmed_alert_is_returned_again_until_confirmed(con):
    _sample(con, START, _resources(disk=10))
    [event] = monitoring.evaluate_alerts(con, START, persist=False)
    assert con.execute("SELECT COUNT(*) FROM monitoring_alerts").fetchone()[0] == 0
    [again] = monitoring.evaluate_alerts(con, START + 10, persist=False)
    assert again["kind"] == "disk" and again["active"]
    monitoring.confirm_alert(con, again)
    assert monitoring.evaluate_alerts(con, START + 20, persist=False) == []
    assert event["kind"] == again["kind"]


def test_alert_values_are_formatted_with_units():
    assert monitoring.format_alert_value("disk", 14.9) == "15 %"
    assert monitoring.format_alert_value("cpu", 91) == "91 %"
    assert monitoring.format_alert_value("api_p95", 1010) == "1010 мс"


def test_history_aggregates_peaks_and_sums_inside_one_point(con):
    _sample(con, START, _resources(cpu=10, disk=50), durations=(0.01, 0.01))
    _sample(con, START + 30, _resources(cpu=80, disk=40), durations=(2.0,) * 3)
    _sample(con, START + 60, _resources(cpu=20, disk=45), durations=(0.02,))
    monitoring.record_sample(con, START + 60, {}, [["api", API, 2, 20, [2] + [0] * len(monitoring.BUCKET_MS)]])
    [snapshot] = monitoring.history(con, START, 1)
    assert snapshot["at"] == START + 60
    assert snapshot["resources"]["cpu_host_pct"] == 80
    assert snapshot["resources"]["volumes"]["db"]["free_pct"] == 40
    api = snapshot["totals"]["api"]
    assert api["requests"] == 2 + 3 + 1 + 2 and api["errors"] == 2
    assert api["p95_ms"] == 2000 and api["p99_ms"] == 2000
    [route] = [route for route in snapshot["routes"] if route["route"] == API]
    assert route["requests"] == 8 and route["p95_ms"] == 2000


def test_failed_alert_delivery_is_retried_and_not_lost(tmp_path):
    path = tmp_path / "monitor.db"
    con = db.connect(path)
    _sample(con, START, _resources(disk=10))
    attempts = []

    async def failing(alert):
        attempts.append(alert["kind"])
        raise RuntimeError("telegram down")

    async def working(alert):
        attempts.append(alert["kind"])

    def confirm(alert):  # как в рабочем цикле: своё соединение в потоке
        own = monitoring.open_existing(path)
        try:
            monitoring.confirm_alert(own, alert)
        finally:
            own.close()

    def deliver(callback, at):
        app = SimpleNamespace(state=SimpleNamespace(on_monitor_alert=callback))
        alerts = monitoring.evaluate_alerts(con, at, persist=False)
        asyncio.run(monitor_runner._deliver(app, alerts, confirm))

    try:
        deliver(failing, START)
        assert con.execute("SELECT COUNT(*) FROM monitoring_alerts").fetchone()[0] == 0  # отправка упала: состояния нет
        deliver(working, START + 10)
        assert attempts == ["disk", "disk"]
        assert con.execute("SELECT active FROM monitoring_alerts WHERE kind='disk'").fetchone()["active"] == 1
        deliver(working, START + 20)
        assert attempts == ["disk", "disk"]  # доставленное не повторяется
    finally:
        con.close()
