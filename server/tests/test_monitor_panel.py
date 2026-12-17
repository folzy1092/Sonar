import time
from types import SimpleNamespace

import pytest

from sonar import backup_jobs, monitoring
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
