from uuid import uuid4

from fastapi.testclient import TestClient
from sonar.api import telemetry
from sonar.db import now_ms
from test_admin_payments import site, _panel_helper


def _add(con, build, os_major=11):
    now = now_ms()
    start = dict(event_id=str(uuid4()), observation_id=str(uuid4()), installation_id=str(uuid4()),
                 kind="start", occurred_at=now, platform="windows", app_version="1.0.1", build_id=build,
                 channel="release", os_major=os_major, device_family="windows_pc")
    if "observation_started_at" in telemetry.LaunchEvent.model_fields:
        start["observation_started_at"] = now
    event = telemetry.LaunchEvent.model_validate(start)
    telemetry._store_launches(con, [event], now)


def test_owner_only_and_no_calculation(site, monkeypatch):
    from sonar import launch_stats
    def no_snapshot(*args, **kwargs):
        raise AssertionError("панель не должна рассчитывать статистику")
    monkeypatch.setattr(launch_stats, "snapshot", no_snapshot)
    guest = TestClient(site.app, base_url="http://testserver")
    assert guest.get("/admin/launch-stats", follow_redirects=False).status_code in (302, 303)
    assert _panel_helper(site).get("/admin/launch-stats", follow_redirects=False).status_code == 403
    response = site.owner.get("/admin/launch-stats")
    assert response.status_code == 200
    assert "Статистика пока недоступна" in response.text


def test_no_leaks_for_overlapping_filters_or_archived_groups(site, con):
    # 3+1 можно было бы восстановить вычитанием при независимой проверке итогов.
    for _ in range(3):
        _add(con, "1442", 11)
    _add(con, "1442", 10)
    con.execute("""INSERT INTO telemetry_launch_daily
        (day,platform,app_version,build_id,channel,os_major,device_family,category,fingerprint,
         starts,clean,crashes,unknown,installations,clean_installations,crashes_installations,unknown_installations)
        VALUES (0,'windows','1.0.1','1442','release',11,'windows_pc','native',?,3,0,3,0,3,0,3,0)""", ("a" * 64,))
    base = site.owner.get("/admin/launch-stats")
    assert base.status_code == 200
    for query in ("?period=90", "?os_major=11", "?os_major=10", "?build_id=1442",
                  "?platform=windows&os_major=11", "?build_id=%3Cscript%3Eunique-leak%3C/script%3E"):
        page = site.owner.get("/admin/launch-stats" + query)
        assert page.status_code == 200
        assert page.text == base.text
        assert "unique-leak" not in page.text
        assert "a" * 64 not in page.text
    for text in ("Запуски:", "подтверждённые сбои:", "Без сбоев:", "Неизвестные исходы:", "Затронутые установки:"):
        assert text not in base.text
