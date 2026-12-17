import sqlite3
from concurrent.futures import ThreadPoolExecutor

from sonar import db, monitoring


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
        _sample(con, START + 90, _resources(disk=15))
        assert monitoring.evaluate_alerts(con, START + 90) == [
            {"kind": "disk", "active": False, "at": START + 90, "value": 15},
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
        _sample(con, START + offset, durations=(1.0, 1.0), downloads=(30,) * 20)
    assert monitoring.evaluate_alerts(con, START + 600) == [
        {"kind": "api_p95", "active": False, "at": START + 600, "value": 1000},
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
