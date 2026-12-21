import time
from types import SimpleNamespace

import pytest

from sonar import backup_jobs, db, monitoring
from sonar.admin import monitor_view
from sonar.db import kv_set
from test_admin import app, client, logged_in


def test_health_and_route_template_metrics(app, client):
    @app.get("/api/monitor-test/{value}")
    async def probe(value: str):
        return {"ok": True}

    assert client.get("/api/health").json() == {"ok": True}
    assert client.get("/api/monitor-test/synthetic-user-id?secret=synthetic-value").status_code == 200
    counts = app.state.monitor_traffic.drain()
    routes = {(kind, route) for kind, route, *_ in counts}
    assert ("api", "/api/monitor-test/{value}") in routes
    assert "synthetic" not in repr(counts)


def test_monitor_auth_and_panel_with_samples(app, client, con):
    guest = client.get("/admin/monitor", follow_redirects=False)
    assert guest.status_code in (302, 303)
    logged_in(client)
    monitoring.record_sample(con, int(time.time()), {
        "cpu_process_pct": 12,
        "cpu_host_pct": 19,
        "rss_bytes": 4 * 2**20,
        "memory_available_bytes": 16 * 2**20,
        "memory_limit_bytes": 32 * 2**20,
        "volumes": {"db": {"free_bytes": 2**30, "total_bytes": 2**31, "free_pct": 50}},
    }, [])
    page = client.get("/admin/monitor?period=week")
    assert page.status_code == 200
    assert "Последний замер" in page.text and "Загрузки файлов" in page.text and "ГиБ" in page.text
    assert "Резервные копии" in page.text and "<svg" in page.text


def _traffic_sample(con, at, api=(), download=()):
    traffic = monitoring.Traffic()
    for kind, statuses in (("api", api), ("download", download)):
        for status in statuses:
            traffic.record(kind, None, status, 0.1)
    monitoring.record_sample(con, at, {}, traffic.drain())


def _chart(panel, label):
    return next(chart for chart in panel["charts"] if chart["label"] == label)


def test_traffic_charts_distinguish_zero_missing_and_no_denominator(app, client, con, monkeypatch):
    now = 1_800_000_000
    monkeypatch.setattr(monitor_view, "time", SimpleNamespace(time=lambda: now))
    _traffic_sample(con, now - 3600 - 30, api=(500,) * 12)
    _traffic_sample(con, now - 90, api=(200,), download=(502,))
    _traffic_sample(con, now - 60, download=(200,))  # measured 0 API requests
    # No sample at now - 30: not represented by 0 traffic.
    _traffic_sample(con, now, api=(200, 500))
    _traffic_sample(con, now + 30, api=(500,) * 12)  # clock moved backwards
    hourly = monitor_view.data(con, "hour", now)
    traffic = _chart(hourly, "API · число запросов")
    error_rate = _chart(hourly, "API · доля 5xx")
    download_rate = _chart(hourly, "Загрузки файлов · доля 5xx")
    assert traffic["runs"] == ["351.0,49.0 354.0,94.0", "360.0,4.0"]
    assert traffic["last"] == traffic["peak"] == 2
    assert error_rate["runs"] == ["351.0,94.0", "360.0,49.0"]  # known 0%, absent %, 50%
    assert error_rate["last"] == 50 and error_rate["peak"] == 100
    assert download_rate["runs"] == ["351.0,4.0 354.0,94.0"]
    assert download_rate["last"] is None
    assert _chart(hourly, "Загрузки файлов · число запросов")["last"] == 0

    guest = client.get("/admin/monitor", follow_redirects=False)
    assert guest.status_code in (302, 303)
    assert "доля 5xx" not in guest.text
    logged_in(client)
    page = client.get("/admin/monitor")
    assert page.status_code == 200
    assert "API · доля 5xx · 50.0 %" in page.text
    assert "Загрузки файлов · доля 5xx · —" in page.text
    assert '<circle cx="360.0" cy="49.0"' in page.text
    assert "Сбои до Sonar" in page.text


@pytest.mark.parametrize("period", ("day", "week"))
def test_compacted_traffic_uses_actual_counts_not_average_pct_or_bucket_length(con, period):
    now = 1_800_000_000
    start = now - monitor_view.PERIODS[period][1]
    _traffic_sample(con, start, api=(500,))
    # A hole inside the first compacted bucket, then 3 requests with zero errors.
    _traffic_sample(con, start + 60, api=(200, 200, 200))
    _traffic_sample(con, now, download=(200,))
    data = monitor_view.data(con, period, now)
    traffic = _chart(data, "API · число запросов")
    ratio = _chart(data, "API · доля 5xx")
    assert traffic["peak"] == 2  # 4 requests / 2 observed 30s slots, not the whole bucket
    assert len(traffic["runs"]) == 2 and all(" " not in run for run in traffic["runs"])
    assert ratio["runs"][0].endswith(",71.5")  # 1/4 -> 25%, not mean(100%, 0%) -> 50%
    assert ratio["last"] is None


def test_traffic_charts_with_no_snapshot_or_only_zero_requests(con):
    now = 1_800_000_000
    panel = monitor_view.data(con, "hour", now)
    assert panel["last"] is None
    assert _chart(panel, "API · число запросов")["runs"] == []
    _traffic_sample(con, now - 30)
    panel = monitor_view.data(con, "hour", now)
    assert _chart(panel, "API · число запросов")["runs"] == ["357.0,94.0"]
    assert _chart(panel, "API · число запросов")["last"] == 0
    assert _chart(panel, "API · доля 5xx")["runs"] == []
    assert _chart(panel, "API · доля 5xx")["last"] is None


def test_traffic_charts_read_file_database_without_writing(tmp_path, monkeypatch):
    now = 1_800_000_000
    monkeypatch.setattr(monitor_view, "time", SimpleNamespace(time=lambda: now))
    path = tmp_path / "monitor.db"
    con = db.connect(path)
    try:
        _traffic_sample(con, now - 30, api=(200, 404, 502))
    finally:
        con.close()

    before = path.read_bytes()
    panel = monitor_view.read_path(path, "hour")
    assert _chart(panel, "API · доля 5xx")["last"] == pytest.approx(100 / 3)
    assert _chart(panel, "API · число запросов")["last"] == 3
    assert path.read_bytes() == before


@pytest.mark.parametrize(
    ("last_notified", "current", "label"),
    [
        (None, None, "Нет данных"),
        ("stale", None, "Давно нет успешной копии"),  # состояние до обновления
        ("ok", None, "Сохранена"),
        ("ok", "stale", "Давно нет успешной копии"),  # новое уведомление не доставлено
        ("stale", "ok", "Сохранена"),
    ],
)
def test_monitor_backup_status(app, client, con, last_notified, current, label):
    if last_notified is not None:
        kv_set(con, backup_jobs.STATE, last_notified)
    if current is not None:
        kv_set(con, backup_jobs.CURRENT_STATE, current)
    logged_in(client)

    page = client.get("/admin/monitor")
    assert page.status_code == 200
    assert f"{label} · последняя копия" in page.text


def test_monitor_legacy_status_and_pending_notice_are_distinct(app, client, con):
    logged_in(client)
    kv_set(con, "backup:encrypted:state", "stale")  # реальная отметка прежней версии
    before = client.get("/admin/monitor").text
    note = "Telegram еще не подтвердил доставку"
    assert "Давно нет успешной копии · последняя копия" in before and note not in before
    kv_set(con, backup_jobs.CURRENT_STATE, "ok")
    kv_set(con, backup_jobs.PENDING_NOTICE, "test-only-private-value")
    after = client.get("/admin/monitor").text
    assert "Сохранена · последняя копия" in after and note in after
    assert "test-only-private-value" not in after


@pytest.mark.parametrize(
    ("state", "verified_age", "overdue"),
    [
        ("ok", 9 * 86400, True),
        ("retention_failed", 9 * 86400, True),
        ("ok", 8 * 86400 + 1, True),
        ("ok", 8 * 86400, False),
        ("ok", None, False),
        ("unconfigured", 9 * 86400, False),
    ],
)
def test_monitor_verified_copy_age_is_separate_from_last_upload(app, client, con, monkeypatch, state, verified_age, overdue):
    now = 1_800_000_000
    monkeypatch.setattr(monitor_view, "time", SimpleNamespace(time=lambda: now))
    kv_set(con, backup_jobs.CURRENT_STATE, state)
    kv_set(con, backup_jobs.LAST, str(now - 3600))
    if verified_age is not None:
        kv_set(con, backup_jobs.VERIFIED, str(now - verified_age))
    logged_in(client)

    page = client.get("/admin/monitor")
    assert page.status_code == 200
    assert "Последняя проверенная копия" in page.text
    assert ("Проверенная копия устарела." in page.text) is overdue
    if state == "ok":
        assert "Сохранена · последняя копия" in page.text
