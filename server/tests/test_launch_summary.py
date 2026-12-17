"""launch_stats.summary: числа на известном наборе данных, проверены вручную."""
import pytest

from sonar import launch_stats
from sonar.db import tx

DAY = launch_stats.DAY_MS
HOUR = launch_stats.HOUR_MS
T = 25_000 * DAY                 # начало «сегодняшних» UTC-суток
NOW = T + 12 * HOUR
A, B, C, D = "a" * 64, "b" * 64, "c" * 64, "d" * 64
_n = [0]


def raw(con, inst, at, outcome=None, fp=None, build="1442", version="1.0.1", os_major=11, platform="windows"):
    """Старт (и исход, если задан) в сырых событиях; псевдоним `inst` — просто строка."""
    _n[0] += 1
    obs = f"obs-{_n[0]}"
    family = "windows_pc" if platform == "windows" else "iphone"
    cols = "event_id,observation_id,installation_id,kind,occurred_at,observation_started_at,platform,app_version," \
           "build_id,channel,os_major,device_family,category,fingerprint,received_at"
    marks = ",".join("?" * 15)

    def insert(kind, when, category=None, fingerprint=None):
        con.execute(f"INSERT INTO telemetry_launch_events ({cols}) VALUES ({marks})",
                    (f"ev-{_n[0]}-{kind}", obs, inst, kind, when, at, platform, version, build, "release", os_major, family,
                     category, fingerprint, at))
    insert("start", at)
    if outcome:
        insert(outcome, at + HOUR, "native" if outcome == "crash" else None, fp)


def archived(con, day, starts, clean, crashes, unknown, category="", fingerprint="", crash_installs=0):
    con.execute("""INSERT INTO telemetry_launch_daily
      (day,platform,app_version,build_id,channel,os_major,device_family,category,fingerprint,
       starts,clean,crashes,unknown,installations,clean_installations,crashes_installations,unknown_installations)
      VALUES (?,'windows','1.0.1','1442','release',11,'windows_pc',?,?,?,?,?,?,?,0,?,0)""",
                (day, category, fingerprint, starts, clean, crashes, unknown, starts, crash_installs))


@pytest.fixture
def data(con):
    with tx(con):
        raw(con, "i1", T - DAY + HOUR, "clean")
        raw(con, "i2", T - DAY + 2 * HOUR, "clean")
        raw(con, "i7", T - DAY + 3 * HOUR, "clean", build="1443", version="1.0.2", os_major=10)
        for inst, at in (("i3", T - 2 * DAY), ("i4", T - 2 * DAY + HOUR), ("i5", T - 3 * DAY), ("i1", T - 3 * DAY + HOUR),
                         ("i2", T - 4 * DAY)):
            raw(con, inst, at, "crash", A)                                      # A: 5 событий, 5 установок
        raw(con, "i6", T - 2 * DAY, "crash", B)
        raw(con, "i6", T - 3 * DAY, "crash", B)                                 # B: 2 события, 1 установка
        for inst, at in (("i3", T - 5 * DAY), ("i3", T - 5 * DAY + HOUR), ("i4", T - 5 * DAY + 2 * HOUR),
                         ("i4", T - 5 * DAY + 3 * HOUR), ("i3", T - 6 * DAY + HOUR), ("i4", T - 6 * DAY + 2 * HOUR)):
            raw(con, inst, at, "crash", C)                                      # C: 6 событий, 2 установки
        raw(con, "i1", NOW - DAY)                                               # без исхода, 1 сутки — ожидает
        raw(con, "i2", T + HOUR)                                                # без исхода, сегодня — ожидает
    return con


def day(result, offset):
    return next(d for d in result["daily"] if d["day"] == T + offset * DAY)


def test_seven_days_known_numbers(data):
    r = launch_stats.summary(data, NOW, days=7, filters={})
    assert (r["since"], r["until"], r["days"]) == (T - 6 * DAY, T + DAY, 7)
    assert (r["starts"], r["clean"], r["crashes"], r["pending"], r["unknown"]) == (18, 3, 13, 2, 0)
    assert r["crash_free"] == {"value": 3 / 16, "numerator": 3, "denominator": 16}
    assert r["affected_installations"] == 6                                      # i1..i6
    assert len(r["daily"]) == 7 and sum(d["starts"] for d in r["daily"]) == 18
    assert day(r, -1) == {"day": T - DAY, "starts": 4, "clean": 3, "crashes": 0, "pending": 1, "unknown": 0}
    assert day(r, 0) == {"day": T, "starts": 1, "clean": 0, "crashes": 0, "pending": 1, "unknown": 0}
    assert (day(r, -5)["crashes"], day(r, -6)["crashes"]) == (4, 2)
    # B (2 события) и C (2 установки) меньше порогов — «прочее»; A — 5 событий и 5 установок
    assert r["groups"] == [{"category": "native", "fingerprint": A, "events": 5, "installations": 5}]
    assert r["other"] == {"events": 8, "groups": 2}
    assert r["new_fingerprints"] == r["groups"]                                  # в предыдущем окне ничего не было
    assert r["new_fingerprints_comparable"] is True
    assert r["filter_values"] == {"platform": ["windows"], "app_version": ["1.0.1", "1.0.2"], "build_id": ["1442", "1443"],
                                  "channel": ["release"], "os_major": [10, 11], "device_family": ["windows_pc"]}


def test_filters_use_whitelist_and_parameters(data):
    r = launch_stats.summary(data, NOW, days=7, filters={"os_major": 10})
    assert (r["starts"], r["clean"], r["crashes"]) == (1, 1, 0)
    assert r["crash_free"] == {"value": 1.0, "numerator": 1, "denominator": 1}
    assert r["groups"] == [] and r["other"] is None
    r = launch_stats.summary(data, NOW, days=7, filters={"build_id": "1442", "os_major": "11"})
    assert (r["starts"], r["clean"], r["crashes"]) == (17, 2, 13)
    empty = launch_stats.summary(data, NOW, days=7, filters={"platform": "ios"})
    assert empty["starts"] == 0 and empty["crash_free"] == {"value": None, "numerator": 0, "denominator": 0}
    assert empty["affected_installations"] == 0
    injected = launch_stats.summary(data, NOW, days=7, filters={"build_id": "1' OR '1'='1"})
    assert injected["starts"] == 0
    with pytest.raises(ValueError):
        launch_stats.summary(data, NOW, days=7, filters={"fingerprint": A})
    with pytest.raises(ValueError):
        launch_stats.summary(data, NOW, days=7, filters={"build_id; DROP TABLE x": "1"})
    with pytest.raises(ValueError):
        launch_stats.summary(data, NOW, days=14, filters={})


def test_thirty_days_mixes_archive_and_raw_and_marks_unavailable(data):
    raw(data, "i1", NOW - 10 * DAY)                                              # без исхода, старше 7 суток — неизвестно
    raw(data, "i3", T - 9 * DAY, "crash", A)                                     # предыдущее окно семидневки
    archived(data, T - 20 * DAY, starts=10, clean=7, crashes=0, unknown=3)
    archived(data, T - 20 * DAY, starts=4, clean=0, crashes=4, unknown=0, category="native", fingerprint=D, crash_installs=3)
    r = launch_stats.summary(data, NOW, days=30, filters={})
    assert (r["starts"], r["clean"], r["crashes"], r["pending"], r["unknown"]) == (34, 10, 18, 2, 4)
    assert r["crash_free"] == {"value": 10 / 28, "numerator": 10, "denominator": 28}
    assert r["affected_installations"] is None                                   # в окне архивные дни: «н/д»
    assert len(r["daily"]) == 30 and day(r, -20)["starts"] == 14 and day(r, -20)["unknown"] == 3
    assert [g["fingerprint"] for g in r["groups"]] == [A]
    assert r["groups"][0]["events"] == 6 and r["groups"][0]["installations"] == 5
    # B: 2, C: 6 (2 установки), D: 4 события при 3 установках (нижняя граница) — всё меньше порога
    assert r["other"] == {"events": 12, "groups": 3}
    assert r["new_fingerprints"] == r["groups"] and r["new_fingerprints_comparable"] is True
    # семидневка: A уже был в предыдущем окне — новых нет
    week = launch_stats.summary(data, NOW, days=7, filters={})
    assert week["new_fingerprints"] == [] and week["affected_installations"] == 6
    assert week["unknown"] == 0 and week["pending"] == 2
    # 90 суток: предыдущее окно глубже хранения агрегатов — сравнивать нечего
    assert launch_stats.summary(data, NOW, days=90, filters={})["new_fingerprints_comparable"] is False


def test_pending_becomes_unknown_after_seven_days(con):
    with tx(con):
        raw(con, "i1", NOW - 7 * DAY + HOUR)
        raw(con, "i1", NOW - 7 * DAY - HOUR)
    r = launch_stats.summary(con, NOW, days=30, filters={})
    assert (r["pending"], r["unknown"]) == (1, 1)
    assert r["crash_free"]["value"] is None


def test_group_thresholds_are_inclusive(con):
    with tx(con):
        for i in range(5):                       # 5 событий и ровно 3 установки — группа показывается
            raw(con, f"i{i % 3}", T - DAY + i * HOUR, "crash", A)
        for i in range(4):                       # 4 события при 4 установках — в «прочее»
            raw(con, f"j{i}", T - DAY + i * HOUR, "crash", B)
    r = launch_stats.summary(con, NOW, days=7, filters={})
    assert [(g["fingerprint"], g["events"], g["installations"]) for g in r["groups"]] == [(A, 5, 3)]
    assert r["other"] == {"events": 4, "groups": 1}
