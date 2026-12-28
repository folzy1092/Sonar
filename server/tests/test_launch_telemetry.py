"""Наблюдения запусков, контракт v2 (docs/API.md §5ж): конверт, поштучная проверка, сборки, окна, лимит, соли, сворачивание."""
import json
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from sonar import launch_stats
from sonar.api import auth as api_auth
from sonar.api import telemetry as api_telemetry
from sonar.api.auth import RateLimit
from sonar.config import Settings
from sonar.db import connect, now_ms
from sonar.events import Device
from sonar.web import create_app

KEY = "test-key-only-12345678901234567890"
KEY_BYTES = KEY.encode()
DAY = launch_stats.DAY_MS
HOUR = launch_stats.HOUR_MS
URL = "/api/telemetry/launches"


@pytest.fixture(autouse=True)
def fresh_compact_mark(monkeypatch):
    monkeypatch.setattr(launch_stats, "_last_compact_ms", None)


def add_build(con, platform="windows", channel="release", build=None, version="1.0.1+1442", revoked=0, tag=None):
    con.execute("INSERT OR IGNORE INTO builds (platform, channel, tag, version, build, notes_json, file, size, sha256, published_at, "
                "published_by, revoked) VALUES (?, ?, ?, ?, ?, '{}', 'x', 1, 'x', 1, 'test', ?)",
                (platform, channel, tag or f"{platform}-{channel}-{version}-{build}", version, build, revoked))


def event(**over):
    e = dict(event_id=str(uuid4()), observation_id=str(uuid4()), kind="start", occurred_at=now_ms(),
             platform="windows", app_version="1.0.1", build_id="1442", channel="release", os_major=11,
             device_family="windows_pc")
    e.update(over)
    e.setdefault("observation_started_at", e["occurred_at"])
    return e


def outcome(start, kind="clean", **over):
    e = {**start, "event_id": str(uuid4()), "kind": kind}
    if kind == "crash":
        e.update(category="native", fingerprint="a" * 64)
    e.update(over)
    return e


DEV = Device("user-1", "pc-1", "windows")


def store(con, events, now=None, dev=DEV):
    return api_telemetry._store_launches(con, events, dev, KEY_BYTES, now if now is not None else now_ms())


def count(con, table="telemetry_launch_events"):
    return con.execute(f"SELECT count(*) FROM {table}").fetchone()[0]


def make_site(con, tmp_path):
    c = TestClient(create_app(con, Settings(data_dir=tmp_path, launch_telemetry_enabled=True, launch_telemetry_hmac_key=KEY)),
                   base_url="http://testserver")
    return c


@pytest.fixture
def site(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", RateLimit(limit=50, window_s=3600))
    monkeypatch.setattr(api_telemetry, "_launch_limit", api_telemetry.Limiter(limit=60, window_s=3600))
    add_build(con)
    c = make_site(con, tmp_path)
    r = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device":
               {"id": "pc-1", "name": "Windows", "platform": "windows"}})
    return c, {"Authorization": f"Bearer {r.json()['session']}"}


def post(site, *events):
    c, h = site
    return c.post(URL, headers=h, json={"v": 2, "events": list(events)})


# ---------------------------------------------------------------- конверт

@pytest.mark.parametrize("body", [
    {"v": 1, "events": [event()]}, {"v": 3, "events": [event()]}, {"v": True, "events": [event()]},
    {"v": 2.0, "events": [event()]}, {"v": "2", "events": [event()]},
    {"events": [event()]}, {"v": 2}, {"v": 2, "events": []}, {"v": 2, "events": [event()] * 51},
    {"v": 2, "events": event()}, {"v": 2, "events": [event()], "extra": 1}, [event()], "text", None,
])
def test_bad_envelope_is_422(site, con, body):
    c, h = site
    assert c.post(URL, headers=h, json=body).status_code == 422
    assert count(con) == 0


def test_non_json_body_is_422(site):
    c, h = site
    assert c.post(URL, headers=h, content=b"not json").status_code == 422
    assert c.post(URL, headers=h, content=b"[" * 20000).status_code == 422


def test_fifty_events_allowed(site, con):
    r = post(site, *[event() for _ in range(50)])
    assert r.status_code == 200 and r.json() == {"accepted": 50, "rejected": []}


def test_body_limit_by_content_length_before_reading_and_by_actual_size(site, con):
    c, h = site
    small = json.dumps({"v": 2, "events": [event()]}).encode()
    # заголовок врёт в большую сторону: тело не читаем
    assert c.post(URL, headers={**h, "content-length": str(32 * 1024 + 1)}, content=small).status_code == 413
    # заголовка нет или он занижен — считаем фактические байты
    assert c.post(URL, headers=h, content=b" " * (32 * 1024 + 1)).status_code == 413
    assert c.post(URL, headers=h, content=small).status_code == 200
    assert count(con) == 1


def test_auth_and_flags(site, con):
    c, h = site
    assert c.post(URL, json={"v": 2, "events": [event()]}).status_code == 401
    c.app.state.settings.launch_telemetry_hmac_key = ""
    assert post(site, event()).status_code == 503
    c.app.state.settings.launch_telemetry_hmac_key = KEY
    c.app.state.settings.launch_telemetry_enabled = False
    assert post(site, event()).status_code == 503
    assert count(con) == 0


def test_no_installation_id_from_client(site, con):
    r = post(site, event(installation_id=str(uuid4())))
    assert r.status_code == 200 and r.json()["accepted"] == 0 and len(r.json()["rejected"]) == 1
    assert count(con) == 0


# ---------------------------------------------------------------- поштучная проверка

def test_each_event_is_checked_separately(site, con):
    good = event()
    extra = event(path="/home/mira")
    no_ref = event(os_major="11")
    no_ref["event_id"] = "pc-1"
    unknown_build = event(build_id="9999")
    old = event(occurred_at=now_ms() - 15 * DAY)
    future = event(occurred_at=now_ms() + 10 * 60_000)
    wrong_platform = event(platform="ios", device_family="iphone")
    r = post(site, good, extra, no_ref, unknown_build, old, future, wrong_platform, "not-an-object")
    assert r.status_code == 200
    assert r.json() == {"accepted": 1, "rejected": [extra["event_id"], "#2", unknown_build["event_id"], old["event_id"],
                                                   future["event_id"], wrong_platform["event_id"], "#7"]}
    assert count(con) == 1


def test_conflicts_and_second_outcome_are_rejected_not_409(site, con):
    start = event()
    crash = outcome(start, "crash")
    r = post(site, crash)                       # исход раньше старта
    assert r.json() == {"accepted": 1, "rejected": []}
    r = post(site, start, crash)                # идемпотентный повтор — принят
    assert r.json() == {"accepted": 2, "rejected": []}
    assert count(con) == 2
    second = outcome(start, "clean")            # второй исход с новым event_id
    changed_build = {**start, "build_id": "999"}
    same_id_other_data = {**start, "os_major": 10}
    second_start = {**start, "event_id": str(uuid4())}
    r = post(site, second, changed_build, same_id_other_data, second_start)
    assert r.status_code == 200
    assert r.json() == {"accepted": 0, "rejected": [second["event_id"], changed_build["event_id"],
                                                   same_id_other_data["event_id"], second_start["event_id"]]}
    assert count(con) == 2


def test_outcome_outside_seven_days_rejected_in_both_orders(site, con):
    start = event(occurred_at=now_ms() - 9 * DAY)
    late = outcome(start, "clean", occurred_at=start["occurred_at"] + 8 * DAY)
    assert post(site, late).json()["rejected"] == [late["event_id"]]
    assert post(site, start).json()["accepted"] == 1
    assert post(site, late).json()["rejected"] == [late["event_id"]]
    ok = outcome(start, "clean", occurred_at=start["occurred_at"] + 7 * DAY)
    assert post(site, ok).json() == {"accepted": 1, "rejected": []}
    assert count(con) == 2


def test_window_rules(con):
    now = 25_000 * DAY + 5 * HOUR
    add_build(con)
    start = event(occurred_at=now - 14 * DAY)
    assert store(con, [start], now) == (1, [])
    too_old = event(occurred_at=now - 14 * DAY - 1)
    assert store(con, [too_old], now) == (0, [too_old["event_id"]])
    # старт: occurred_at == observation_started_at; исход не раньше старта
    bad_start = event(occurred_at=now - 1000, observation_started_at=now - 2000)
    before_start = outcome(event(occurred_at=now - 1000), "clean", observation_started_at=now - 1000, occurred_at=now - 2000)
    edge = event(occurred_at=now + 5 * 60_000)
    over = event(occurred_at=now + 5 * 60_000 + 1)
    assert store(con, [bad_start, before_start, edge, over], now) == \
        (1, [bad_start["event_id"], before_start["event_id"], over["event_id"]])
    # исход не позже 7 суток после старта
    st = event(occurred_at=now - 13 * DAY)
    assert store(con, [st], now)[0] == 1
    late_outcome = outcome(st, "clean", occurred_at=st["occurred_at"] + 7 * DAY + HOUR)
    assert store(con, [late_outcome], now) == (0, [late_outcome["event_id"]])
    assert store(con, [outcome(st, "clean", occurred_at=st["occurred_at"] + 7 * DAY)], now)[0] == 1


# ---------------------------------------------------------------- сборки

def test_build_must_be_released_not_revoked_and_in_channel(con):
    add_build(con, "ios", "release", build=700, version="1.0")
    add_build(con, "ios", "beta", build=701, version="1.0")
    add_build(con, "ios", "dev", build=702, version="1.0")
    add_build(con, "ios", "release", build=703, version="1.0", revoked=1)
    ios = Device("u", "d", "ios")
    def run(build, channel):
        e = event(platform="ios", device_family="iphone", build_id=str(build), channel=channel)
        return store(con, [e], dev=ios)[0]
    assert run(700, "release") == 1
    assert run(700, "beta") == 1          # релизная сборка видна и в бете
    assert run(700, "dev") == 1
    assert run(701, "beta") == 1 and run(701, "dev") == 1
    assert run(701, "release") == 0       # бета-сборка в релизном канале не бывает
    assert run(702, "dev") == 1 and run(702, "beta") == 0
    assert run(703, "release") == 0       # отозвана
    assert run(704, "release") == 0       # неизвестна


def test_windows_build_matches_ci_number_from_version_or_build_column(con):
    add_build(con, "windows", "dev", build=None, version="1.2.3+45")
    add_build(con, "windows", "release", build=77, version="0.4.354")     # номер из названия релиза
    add_build(con, "windows", "release", build=None, version="0.4.300")   # без номера: события собрать нельзя
    def run(build, channel):
        return store(con, [event(build_id=str(build), channel=channel)])[0]
    assert run(45, "dev") == 1
    assert run(45, "release") == 0
    assert run(77, "release") == 1
    assert run(354, "release") == 0       # 354 — часть версии, не номер сборки
    assert run(0, "release") == 0
    assert run(123456789012, "dev") == 0


def test_android_uses_build_column(con):
    add_build(con, "android", "release", build=55, version="1.0")
    dev = Device("u", "d", "android")
    ok = event(platform="android", device_family="android_phone", build_id="55")
    bad = event(platform="android", device_family="android_phone", build_id="56")
    assert store(con, [ok, bad], dev=dev) == (1, [bad["event_id"]])


# ---------------------------------------------------------------- лимит

def _starts(n):
    return [event() for _ in range(n)]


def test_daily_limit_200_starts_and_200_outcomes_per_pseudonym(con):
    add_build(con)
    now = 25_000 * DAY + 3 * HOUR
    starts = [event(occurred_at=now - 1000) for _ in range(201)]
    accepted = 0
    for i in range(0, 201, 50):
        accepted += store(con, starts[i:i + 50], now)[0]
    assert accepted == 201
    assert count(con) == 200                               # 201-й принят, но не записан
    out = [outcome(s) for s in starts[:201]]
    accepted = sum(store(con, out[i:i + 50], now)[0] for i in range(0, 201, 50))
    assert accepted == 201
    assert count(con) == 400                               # исходы — свой лимит; старты не мешают
    # повтор записанного — принят без записи
    assert store(con, starts[:5], now) == (5, [])
    assert count(con) == 400
    # на следующие UTC-сутки лимит сброшен
    nxt = event(occurred_at=now + DAY - 1000)
    assert store(con, [nxt], now + DAY) == (1, [])
    assert count(con) == 401


def test_daily_limit_survives_restart_and_is_per_pseudonym(con, tmp_path, monkeypatch):
    db = tmp_path / "launch.db"
    first = connect(db)
    add_build(first)
    now = 25_000 * DAY + 3 * HOUR
    for i in range(0, 200, 50):
        assert store(first, [event(occurred_at=now - 1000) for _ in range(50)], now)[0] == 50
    first.close()
    again = connect(db)                                    # «перезапуск»: новое соединение к той же базе
    assert store(again, [event(occurred_at=now - 1000)], now) == (1, [])
    assert count(again) == 200
    other_device = Device("user-1", "pc-2", "windows")
    assert store(again, [event(occurred_at=now - 1000)], now, other_device) == (1, [])
    assert count(again) == 201


def test_endpoint_reports_accepted_over_limit(site, con):
    c, h = site
    for _ in range(4):
        assert post(site, *_starts(50)).json()["accepted"] == 50
    assert count(con) == 200
    r = post(site, *_starts(5))
    assert r.json() == {"accepted": 5, "rejected": []}
    assert count(con) == 200


# ---------------------------------------------------------------- псевдонимы и соли

def pseudonyms(con):
    return [r[0] for r in con.execute("SELECT installation_id FROM telemetry_launch_events ORDER BY rowid")]


def test_pseudonym_is_server_side_and_bound_to_session_scope(site, con):
    c, h = site
    add_build(con, "windows", "beta", version="1.0.1+1500", tag="windows-beta")
    first, second = event(), event()
    assert post(site, first, second).status_code == 200
    p = pseudonyms(con)
    assert p[0] == p[1] and len(p[0]) == 64
    login = c.post("/api/auth/login", json={"login": "mira", "password": "secret-pass", "device":
                   {"id": "pc-2", "name": "Windows 2", "platform": "windows"}})
    h2 = {"Authorization": f"Bearer {login.json()['session']}"}
    assert c.post(URL, headers=h2, json={"v": 2, "events": [event()]}).json()["accepted"] == 1
    # другая сборка/канал — другой псевдоним
    assert post(site, event(build_id="1500", channel="beta")).json()["accepted"] == 1
    assert len(set(pseudonyms(con))) == 3
    # чужое устройство не продолжит наблюдение: исход с другого устройства отклоняется
    forged = outcome(first)
    assert c.post(URL, headers=h2, json={"v": 2, "events": [forged]}).json()["rejected"] == [forged["event_id"]]


def test_salt_created_once_per_epoch_and_changes_pseudonym(con):
    add_build(con)
    now = 25_000 * DAY + 3 * HOUR
    epoch = now // launch_stats.EPOCH_MS
    assert count(con, "telemetry_launch_salts") == 0
    a, b = event(occurred_at=now - 1000), event(occurred_at=now - 2000)
    assert store(con, [a, b], now)[0] == 2
    assert [r[0] for r in con.execute("SELECT epoch FROM telemetry_launch_salts")] == [epoch]
    salt = con.execute("SELECT salt FROM telemetry_launch_salts").fetchone()[0]
    assert len(salt) == 32
    p1 = pseudonyms(con)
    assert p1[0] == p1[1]
    # другая соль (как после удаления и пересоздания эпохи) — другой псевдоним того же устройства
    con.execute("DELETE FROM telemetry_launch_events")
    con.execute("UPDATE telemetry_launch_salts SET salt = ?", (b"\x01" * 32,))
    store(con, [event(occurred_at=now - 1000)], now)
    assert pseudonyms(con)[0] != p1[0]
    # соседняя эпоха — своя соль
    nxt = event(occurred_at=(epoch + 1) * launch_stats.EPOCH_MS + HOUR)
    assert store(con, [nxt], nxt["occurred_at"])[0] == 1
    assert count(con, "telemetry_launch_salts") == 2


def test_salt_is_deleted_when_all_days_of_epoch_are_folded(con):
    add_build(con)
    epoch = 1_800                                   # ~ 2038 год
    start_of_epoch = epoch * launch_stats.EPOCH_MS
    last_day = start_of_epoch + launch_stats.EPOCH_MS - DAY
    e = event(occurred_at=last_day + HOUR)
    assert store(con, [e], e["occurred_at"])[0] == 1
    assert count(con, "telemetry_launch_salts") == 1
    end = start_of_epoch + launch_stats.EPOCH_MS
    launch_stats.compact(con, end + 14 * DAY - 1)   # последний день эпохи ещё не закрыт
    assert count(con, "telemetry_launch_salts") == 1 and count(con) == 1
    launch_stats.compact(con, end + 14 * DAY)
    assert count(con, "telemetry_launch_salts") == 0 and count(con) == 0
    assert count(con, "telemetry_launch_daily") == 1


def test_no_account_or_device_ids_in_tables(site, con):
    c, h = site
    start = event()
    assert post(site, start, outcome(start, "crash")).json()["accepted"] == 2
    user_id = con.execute("SELECT id FROM users").fetchone()[0]
    for table in ("telemetry_launch_events", "telemetry_launch_daily", "telemetry_launch_salts"):
        columns = [r[1] for r in con.execute(f"PRAGMA table_info({table})")]
        assert not {"user_id", "device_id"} & set(columns)
    dump = str([tuple(r) for r in con.execute("SELECT * FROM telemetry_launch_events")])
    assert user_id not in dump and "pc-1" not in dump and "mira" not in dump
    assert all(row["occurred_at"] % HOUR == 0 for row in con.execute("SELECT * FROM telemetry_launch_events"))


# ---------------------------------------------------------------- хранение

def test_day_closes_14_days_after_its_end_and_raw_lives_at_most_15(con):
    add_build(con)
    day = 25_000 * DAY
    start = event(occurred_at=day + 3 * HOUR)
    late_crash = outcome(start, "crash", occurred_at=day + 3 * HOUR + 6 * DAY)
    unknown = event(occurred_at=day + 5 * HOUR, build_id="1442", os_major=10)
    assert store(con, [late_crash], day + 6 * DAY + 4 * HOUR)[0] == 1     # исход раньше старта
    assert store(con, [start, unknown], day + 13 * DAY)[0] == 2
    just_before = day + 15 * DAY - 1
    launch_stats.compact(con, just_before)
    assert count(con) == 3 and count(con, "telemetry_launch_daily") == 0
    closed = day + 15 * DAY
    launch_stats.compact(con, closed)
    launch_stats.compact(con, closed)
    assert count(con) == 0
    rows = {r["os_major"]: dict(r) for r in con.execute("SELECT * FROM telemetry_launch_daily")}
    assert (rows[11]["starts"], rows[11]["crashes"], rows[11]["unknown"], rows[11]["fingerprint"]) == (1, 1, 0, "a" * 64)
    assert (rows[10]["starts"], rows[10]["crashes"], rows[10]["unknown"]) == (1, 0, 1)
    launch_stats.compact(con, day + 91 * DAY)
    assert count(con, "telemetry_launch_daily") == 0


def test_orphan_outcome_is_dropped_when_its_day_is_closed(con):
    add_build(con)
    day = 25_000 * DAY
    orphan = outcome(event(occurred_at=day + HOUR), "clean", occurred_at=day + 2 * HOUR)
    assert store(con, [orphan], day + 3 * HOUR)[0] == 1
    launch_stats.compact(con, day + 15 * DAY - 1)
    assert count(con) == 1
    launch_stats.compact(con, day + 15 * DAY)
    assert count(con) == 0 and count(con, "telemetry_launch_daily") == 0


def test_compact_on_ingest_runs_at_most_once_per_hour(con, monkeypatch):
    calls = []
    real = launch_stats.compact
    monkeypatch.setattr(launch_stats, "compact", lambda c, at=None: (calls.append(at), real(c, at))[1])
    t = 25_000 * DAY
    assert launch_stats.maybe_compact(con, t) is True
    assert launch_stats.maybe_compact(con, t + HOUR - 1) is False
    assert launch_stats.maybe_compact(con, t + HOUR) is True
    assert calls == [t, t + HOUR]


def test_endpoint_compacts_via_hourly_gate(site, con, monkeypatch):
    calls = []
    real = launch_stats.compact
    monkeypatch.setattr(launch_stats, "compact", lambda c, at=None: (calls.append(at), real(c, at))[1])
    post(site, event())
    post(site, event())
    assert len(calls) == 1


def test_launch_telemetry_default_disabled_without_affecting_daily(site, con):
    from datetime import datetime, timezone
    c, h = site
    c.app.state.settings.launch_telemetry_enabled = False
    assert post(site, event()).status_code == 503
    assert count(con) == 0
    daily = {"v": 1, "platform": "windows", "app_version": "1.0.1", "day": datetime.now(timezone.utc).date().isoformat(),
             "mix": {"modes": {"normal": {"served": 1, "skipped": 0, "finished": 1}}}, "blend": []}
    assert c.post("/api/telemetry/daily", headers=h, json=daily).status_code == 204
    assert count(con, "telemetry_daily") == 1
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


@pytest.mark.parametrize("change", [
    {"app_version": "mira"}, {"app_version": "1.0\n"}, {"build_id": "1442/path"}, {"build_id": "1442\n"},
    {"event_id": "pc-1"}, {"os_major": "11"}, {"os_major": True}, {"device_family": "iphone"},
    {"kind": "crash", "category": "native", "fingerprint": "a"}, {"kind": "crash"},
    {"kind": "clean", "category": "native"}, {"occurred_at": "1"}, {"channel": "stable"},
])
def test_invalid_schema_is_rejected_per_event(site, con, change):
    r = post(site, event(**change))
    assert r.status_code == 200 and r.json()["accepted"] == 0 and len(r.json()["rejected"]) == 1
    assert count(con) == 0


def test_mac_requires_own_desktop_build_and_device_family(con):
    dev = Device("u", "mac-1", "macos")
    mac = event(platform="macos", device_family="mac", os_major=15)
    add_build(con, "windows")
    assert store(con, [mac], dev=dev)[0] == 0
    add_build(con, "macos")
    assert store(con, [event(platform="macos", device_family="windows_pc"), mac], dev=dev)[0] == 1
    assert con.execute("SELECT platform FROM telemetry_launch_events").fetchone()[0] == "macos"
