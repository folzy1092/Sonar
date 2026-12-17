"""Добровольные наблюдения: строгая схема, повтор и независимость ручных отчётов."""
from uuid import uuid4
import pytest
from fastapi.testclient import TestClient
from sonar.api import telemetry as api_telemetry
from sonar.api.auth import RateLimit
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

@pytest.fixture
def site(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", RateLimit(limit=50, window_s=3600))
    monkeypatch.setattr(api_telemetry, "_launch_limit", api_telemetry.Limiter(limit=60, window_s=3600))
    c = TestClient(create_app(con, Settings(data_dir=tmp_path, launch_telemetry_enabled=True, launch_telemetry_hmac_key="test-key-only-12345678901234567890")), base_url="http://testserver")
    r = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device":
               {"id": "pc-1", "name": "Windows", "platform": "windows"}})
    return c, {"Authorization": f"Bearer {r.json()['session']}"}

def event(**over):
    e = dict(event_id=str(uuid4()), observation_id=str(uuid4()), installation_id=str(uuid4()), kind="start",
             occurred_at=now_ms(), platform="windows", app_version="1.0.1", build_id="1442",
             channel="release", os_major=11, device_family="windows_pc")
    e.update(over)
    e.setdefault("observation_started_at", e["occurred_at"])
    return e

def post(site, *events):
    c, h = site
    return c.post("/api/telemetry/launches", headers=h, json={"v": 1, "events": list(events)})

def test_retries_out_of_order_and_conflicting_outcome(site, con):
    start = event()
    crash = {**start, "event_id": str(uuid4()), "kind": "crash", "category": "native", "fingerprint": "a" * 64}
    assert post(site, crash).status_code == 204
    assert post(site, start, crash).status_code == 204
    assert post(site, start, crash).status_code == 204
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 2
    changed = {**crash, "event_id": str(uuid4()), "kind": "clean", "category": None, "fingerprint": None}
    assert post(site, changed).status_code == 409
    assert post(site, {**start, "build_id": "999"}).status_code == 409
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 2

@pytest.mark.parametrize("change", [
    {"path": "/home/mira"}, {"app_version": "mira"}, {"build_id": "1442/path"},
    {"event_id": "pc-1"}, {"os_major": "11"}, {"device_family": "iphone"},
    {"kind": "crash", "category": "native", "fingerprint": "a"},
    {"occurred_at": 0}, {"occurred_at": now_ms() + 8_000_000},
])
def test_invalid_data_is_rejected(site, con, change):
    assert post(site, event(**change)).status_code == 422
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0

def test_batch_is_atomic_and_body_size_limited(site, con):
    first = event()
    assert post(site, first, event(occurred_at=0)).status_code == 422
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0
    c, h = site
    assert c.post("/api/telemetry/launches", headers=h, content=b" " * 32769).status_code == 413
    assert c.post("/api/telemetry/launches", json={"v": 1, "events": [first]}).status_code == 401

def test_persistent_dedup_and_retention(site, con):
    e = event()
    assert post(site, e).status_code == 204
    api_telemetry._launch_limit = api_telemetry.Limiter(limit=60, window_s=3600)
    assert post(site, e).status_code == 204
    row = con.execute("SELECT * FROM telemetry_launch_events").fetchone()
    assert row["occurred_at"] % 3_600_000 == 0
    assert "mira" not in str(tuple(row)) and "pc-1" not in str(tuple(row))
    from sonar import launch_stats
    launch_stats.compact(con, e["occurred_at"] + 23 * 86400_000)
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0
    assert con.execute("SELECT count(*) FROM telemetry_launch_daily").fetchone()[0] == 1

def test_daily_compaction_boundaries_late_outcomes_and_repeat(con):
    from sonar import launch_stats
    day = 25_000 * launch_stats.DAY_MS
    start_at = day + 3_600_000
    start = event(occurred_at=start_at)
    crash = {**start, "event_id": str(uuid4()), "kind": "crash", "category": "native",
             "fingerprint": "b" * 64, "occurred_at": start_at + 6 * launch_stats.DAY_MS}
    # Задержанный исход пришёл раньше запуска.
    api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(crash)], crash["occurred_at"])
    api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(start)], start_at + 13 * launch_stats.DAY_MS)
    unknown = event(occurred_at=start_at, build_id="1443")
    api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(unknown)], start_at + 13 * launch_stats.DAY_MS)
    just_before = day + 22 * launch_stats.DAY_MS - 1
    launch_stats.compact(con, just_before)
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 3
    before = launch_stats.snapshot(con, day, day + launch_stats.DAY_MS, now=just_before)
    assert before["totals"] == {"starts": 2, "clean": 0, "crashes": 1, "unknown": 1,
                                "completed": 1, "crash_free_rate": 0.0, "affected_installations": 1,
                                "installation_lower_bound": 1, "outcome_lower_bounds": {"clean": 0, "crashes": 1, "unknown": 1}}
    closed = day + 22 * launch_stats.DAY_MS
    launch_stats.compact(con, closed)
    launch_stats.compact(con, closed)
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0
    after = launch_stats.snapshot(con, day, day + launch_stats.DAY_MS, now=closed)
    assert after["totals"] == {**before["totals"], "affected_installations": None}
    assert launch_stats.snapshot(con, day, day + launch_stats.DAY_MS, {"build_id": "1443"}, now=closed)["totals"]["unknown"] == 1
    launch_stats.compact(con, day + 91 * launch_stats.DAY_MS)
    assert con.execute("SELECT count(*) FROM telemetry_launch_daily").fetchone()[0] == 0


@pytest.mark.parametrize("first_kind", ["start", "crash"])
def test_outcome_outside_seven_day_window_rejected_in_both_orders(con, first_kind):
    from sonar import launch_stats
    day = 25_000 * launch_stats.DAY_MS
    start = event(occurred_at=day)
    crash = {**start, "event_id": str(uuid4()), "kind": "crash", "category": "fatal", "fingerprint": "a" * 64,
             "occurred_at": day + 8 * launch_stats.DAY_MS}
    first, second = (start, crash) if first_kind == "start" else (crash, start)
    now = day + 8 * launch_stats.DAY_MS
    from sonar.api.errors import ApiError
    if first_kind == "start":
        api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(first)], now)
        with pytest.raises(ApiError):
            api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(second)], now)
    else:
        with pytest.raises(ApiError):
            api_telemetry._store_launches(con, [api_telemetry.LaunchEvent.model_validate(first)], now)


@pytest.mark.parametrize("clean_count,unknown_count", [(2, 1), (1, 2)])
def test_separate_outcome_installations_before_and_after_archiving(con, clean_count, unknown_count):
    from sonar import launch_stats
    day = 25_000 * launch_stats.DAY_MS
    at = day + 3_600_000
    for kind, count in (("clean", clean_count), ("unknown", unknown_count)):
        for _ in range(count):
            start = event(occurred_at=at)
            batch = [api_telemetry.LaunchEvent.model_validate(start)]
            if kind == "clean":
                batch.append(api_telemetry.LaunchEvent.model_validate({**start, "event_id": str(uuid4()), "kind": "clean"}))
            api_telemetry._store_launches(con, batch, at)
    expected = {"clean": clean_count, "unknown": unknown_count, "crashes": 0}
    for now in (day + 10 * launch_stats.DAY_MS, day + 22 * launch_stats.DAY_MS):
        data = launch_stats.snapshot(con, day, day + launch_stats.DAY_MS, now=now)
        assert data["totals"]["outcome_lower_bounds"] == expected
        assert data["rows"][0]["installations"] == 3
        assert data["rows"][0]["clean_installations"] == clean_count
        assert data["rows"][0]["unknown_installations"] == unknown_count


def test_launch_telemetry_default_disabled_without_affecting_daily(site, con):
    from datetime import datetime, timezone
    c, h = site
    c.app.state.settings.launch_telemetry_enabled = False
    assert c.post("/api/telemetry/launches", headers=h, json={"v": 1, "events": [event()]}).status_code == 503
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0
    daily = {"v": 1, "platform": "windows", "app_version": "1.0.1", "day": datetime.now(timezone.utc).date().isoformat(),
             "mix": {"modes": {"normal": {"served": 1, "skipped": 0, "finished": 1}}}, "blend": []}
    assert c.post("/api/telemetry/daily", headers=h, json=daily).status_code == 204
    assert con.execute("SELECT count(*) FROM telemetry_daily").fetchone()[0] == 1
    assert Settings().launch_telemetry_enabled is False


def test_launch_flag_requires_explicit_one(monkeypatch, tmp_path):
    from sonar import config
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("SONAR_LAUNCH_TELEMETRY_ENABLED", raising=False)
    assert config.load(tmp_path / "absent.env").launch_telemetry_enabled is False
    monkeypatch.setenv("SONAR_LAUNCH_TELEMETRY_ENABLED", "true")
    assert config.load(tmp_path / "absent.env").launch_telemetry_enabled is False
    monkeypatch.setenv("SONAR_LAUNCH_TELEMETRY_ENABLED", "1")
    assert config.load(tmp_path / "absent.env").launch_telemetry_enabled is True


def test_server_pseudonym_ignores_client_installation_id_and_binds_device(site, con):
    c, h = site
    first = event()
    second = event(installation_id=str(uuid4()))
    assert post(site, first, second).status_code == 204
    rows = con.execute("SELECT installation_id FROM telemetry_launch_events ORDER BY event_id").fetchall()
    assert rows[0][0] == rows[1][0]
    assert rows[0][0] not in (first["installation_id"], second["installation_id"])
    assert len(rows[0][0]) == 64
    login = c.post("/api/auth/login", json={"login": "mira", "password": "secret-pass", "device":
        {"id": "pc-2", "name": "Windows 2", "platform": "windows"}})
    h2 = {"Authorization": f"Bearer {login.json()['session']}"}
    # Передача чужого observation, включая известный клиентский ID, не связывает исходы.
    forged = {**first, "event_id": str(uuid4()), "kind": "clean"}
    assert c.post("/api/telemetry/launches", headers=h2, json={"v": 1, "events": [forged]}).status_code == 409
    third = event(installation_id=first["installation_id"])
    assert c.post("/api/telemetry/launches", headers=h2, json={"v": 1, "events": [third]}).status_code == 204
    ps = [r[0] for r in con.execute("SELECT DISTINCT installation_id FROM telemetry_launch_events")]
    assert len(ps) == 2


def test_epoch_boundary_outcome_before_start_and_restart(site, con, monkeypatch, tmp_path):
    c, h = site
    boundary = now_ms() // api_telemetry._LAUNCH_EPOCH_MS * api_telemetry._LAUNCH_EPOCH_MS
    fake_now = boundary + 3_600_000
    monkeypatch.setattr(api_telemetry, "now_ms", lambda: fake_now)
    first = event(occurred_at=boundary - 1000)
    outcome = {**first, "event_id": str(uuid4()), "kind": "crash", "occurred_at": boundary + 1000,
               "installation_id": str(uuid4()), "category": "native", "fingerprint": "a" * 64}
    assert post(site, outcome).status_code == 204
    # Повторный запуск приложения сервера с тем же ключом и БД.
    settings = Settings(data_dir=tmp_path, launch_telemetry_enabled=True,
                        launch_telemetry_hmac_key="test-key-only-12345678901234567890")
    restarted = TestClient(create_app(con, settings), base_url="http://testserver")
    assert restarted.post("/api/telemetry/launches", headers=h, json={"v": 1, "events": [first]}).status_code == 204
    rows = con.execute("SELECT installation_id FROM telemetry_launch_events").fetchall()
    assert len(rows) == 2 and rows[0][0] == rows[1][0]
    after = event(occurred_at=boundary + 1000)
    assert restarted.post("/api/telemetry/launches", headers=h, json={"v": 1, "events": [after]}).status_code == 204
    assert con.execute("SELECT count(DISTINCT installation_id) FROM telemetry_launch_events").fetchone()[0] == 2


def test_secret_required_and_start_timestamp_required(site, con):
    c, h = site
    c.app.state.settings.launch_telemetry_hmac_key = ""
    assert post(site, event()).status_code == 503
    assert con.execute("SELECT count(*) FROM telemetry_launch_events").fetchone()[0] == 0
    c.app.state.settings.launch_telemetry_hmac_key = "test-key-only-12345678901234567890"
    e = event()
    del e["observation_started_at"]
    assert post(site, e).status_code == 422
    e = event()
    e["observation_started_at"] -= 1000
    assert post(site, e).status_code == 422
