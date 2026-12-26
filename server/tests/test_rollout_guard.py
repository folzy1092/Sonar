"""Сторож выпуска: границы порогов, база, повторы, режимы, перезапуск. Время — фиктивные часы `NOW` (мс)."""
import sqlite3
import uuid

import pytest

from sonar import build_pauses, builds, rollout_guard as guard
from sonar.db import connect

H = 3_600_000
DAY = 24 * H
NOW = 100 * DAY
START = NOW - 2 * H          # внутри окна [NOW - 24 ч, NOW)


def add_build(con, platform="ios", channel="release", build=None, published_at=NOW - 3 * DAY, version="1.0.0",
              tag=None, revoked=0):
    tag = tag or f"{platform}-{channel}-{build}-{version}-{published_at}"
    cur = con.execute(
        "INSERT INTO builds (platform, channel, tag, version, build, notes_json, file, size, sha256, published_at, "
        "published_by, revoked) VALUES (?, ?, ?, ?, ?, '{}', 'f', 1, 'x', ?, 'folzy', ?)",
        (platform, channel, tag, version, build, published_at, revoked))
    return cur.lastrowid


def observe(con, build_id, inst, outcome, *, platform="ios", channel="release", started=START):
    """Одно наблюдение: `start` и, если задан, исход `clean` / `crash`."""
    obs = str(uuid.uuid4())
    row = lambda kind: (str(uuid.uuid4()), obs, inst, kind, started, started, platform, "1.0.0", str(build_id), channel,
                        17, "iphone", "managed" if kind == "crash" else None, "f" * 64 if kind == "crash" else None, started)
    cols = ("event_id, observation_id, installation_id, kind, occurred_at, observation_started_at, platform, app_version, "
            "build_id, channel, os_major, device_family, category, fingerprint, received_at")
    sql = f"INSERT INTO telemetry_launch_events ({cols}) VALUES ({','.join('?' * 15)})"
    con.execute(sql, row("start"))
    if outcome:
        con.execute(sql, row(outcome))
    return obs


def fill(con, build_number, total, crashes, *, prefix=None, **kw):
    """`total` наблюдений от разных установок, из них `crashes` со сбоем."""
    prefix = prefix or f"i{build_number}-{kw.get('platform', 'ios')}-{kw.get('channel', 'release')}"
    for i in range(total):
        observe(con, build_number, f"{prefix}-{i}", "crash" if i < crashes else "clean", **kw)


def stage(con, cand=(), base=()):
    """База (старше) и кандидат на iOS release: (всего, сбоев)."""
    base_id = add_build(con, build=100, published_at=NOW - 10 * DAY, version="1.0.0")
    cand_id = add_build(con, build=200, published_at=NOW - 3 * DAY, version="1.1.0")
    if base:
        fill(con, 100, *base)
    if cand:
        fill(con, 200, *cand)
    return base_id, cand_id


def kinds(alerts):
    return [(a["build_id"], a["kind"]) for a in alerts]


# --- сопоставление номера сборки ---

def test_telemetry_build_id_per_platform(con):
    ios = builds.get(con, add_build(con, build=751))
    assert guard.telemetry_build_id(ios) == "751"
    win_with_build = builds.get(con, add_build(con, platform="windows", build=42, version="0.5.1+99"))
    assert guard.telemetry_build_id(win_with_build) == "42"
    win_from_version = builds.get(con, add_build(con, platform="windows", version="0.5.1+99"))
    assert guard.telemetry_build_id(win_from_version) == "99"
    win_without = builds.get(con, add_build(con, platform="windows", version="0.4.354"))
    assert guard.telemetry_build_id(win_without) is None
    assert guard.telemetry_build_id(builds.get(con, add_build(con, build=None))) is None


def test_windows_events_match_build_or_version_number(con):
    b = builds.get(con, add_build(con, platform="windows", build=42, version="0.5.1+99"))
    observe(con, 42, "a", "clean", platform="windows")
    observe(con, 99, "b", "crash", platform="windows")
    s = guard.sample(con, b, NOW - DAY, NOW)
    assert (s["observations"], s["crashes"]) == (2, 1)


# --- sample ---

def test_sample_counts_outcomes_and_separates_pending_and_unknown(con):
    b = builds.get(con, add_build(con, build=200))
    fill(con, 200, 5, 2)
    observe(con, 200, "p1", None)                                   # свежий старт без исхода
    observe(con, 200, "u1", None, started=NOW - 9 * DAY)            # старше 7 суток до `until`
    s = guard.sample(con, b, NOW - 10 * DAY, NOW)
    assert s == {"observations": 5, "crashes": 2, "installations": 5, "crashed_installations": 2, "pending": 1, "unknown": 1}


def test_sample_window_is_half_open(con):
    b = builds.get(con, add_build(con, build=200))
    observe(con, 200, "a", "clean", started=NOW - DAY)      # ровно since — входит
    observe(con, 200, "b", "clean", started=NOW)            # ровно until — не входит
    observe(con, 200, "c", "clean", started=NOW - DAY - H)  # раньше окна
    assert guard.sample(con, b, NOW - DAY, NOW)["observations"] == 1


def test_one_looping_installation_counts_at_most_three(con):
    b = builds.get(con, add_build(con, build=200))
    for i in range(50):
        observe(con, 200, "loop", "crash", started=START - i * 60_000)
    observe(con, 200, "other", "clean")
    s = guard.sample(con, b, NOW - DAY, NOW)
    assert s["observations"] == 4 and s["crashes"] == 3
    assert s["installations"] == 2 and s["crashed_installations"] == 1


def test_duplicate_events_are_impossible(con):
    obs = observe(con, 200, "a", "clean")
    with pytest.raises(sqlite3.IntegrityError):      # второй старт того же наблюдения
        con.execute("INSERT INTO telemetry_launch_events (event_id, observation_id, installation_id, kind, occurred_at, "
                    "observation_started_at, platform, app_version, build_id, channel, os_major, device_family, received_at) "
                    "VALUES (?, ?, 'a', 'start', 1, 1, 'ios', '1', '200', 'release', 17, 'iphone', 1)", (str(uuid.uuid4()), obs))
    with pytest.raises(sqlite3.IntegrityError):      # второй исход
        con.execute("INSERT INTO telemetry_launch_events (event_id, observation_id, installation_id, kind, occurred_at, "
                    "observation_started_at, platform, app_version, build_id, channel, os_major, device_family, received_at) "
                    "VALUES (?, ?, 'a', 'crash', 1, 1, 'ios', '1', '200', 'release', 17, 'iphone', 1)", (str(uuid.uuid4()), obs))


def test_sample_isolates_channels_and_platforms(con):
    b = builds.get(con, add_build(con, build=200))
    fill(con, 200, 4, 0)
    fill(con, 200, 30, 30, channel="beta")
    fill(con, 200, 30, 30, platform="android")
    assert guard.sample(con, b, NOW - DAY, NOW)["observations"] == 4


# --- правило: границы порогов ---

@pytest.mark.parametrize("total,kind", [(19, "low_data"), (20, "would_pause")])
def test_observation_threshold(con, total, kind):
    _, cand = stage(con, cand=(total, total), base=(40, 0))          # доля 100 % при нулевой базе
    assert kinds(guard.evaluate(con, NOW, "warn")) == [(cand, kind)]


@pytest.mark.parametrize("crashed_installations,fires", [(2, False), (3, True)])
def test_crashed_installations_threshold(con, crashed_installations, fires):
    stage(con, base=(40, 0))
    # 20 наблюдений, сбои — от `crashed_installations` установок (по 2-3 на каждую), доля выше 10 %
    for i in range(20):
        observe(con, 200, f"c{i % crashed_installations}" if i < 6 else f"ok{i}", "crash" if i < 6 else "clean")
    assert bool(guard.evaluate(con, NOW, "warn")) is fires


@pytest.mark.parametrize("crashes,fires", [(10, True), (9, False)])
def test_zero_base_absolute_threshold(con, crashes, fires):
    stage(con, cand=(100, crashes), base=(30, 0))
    assert bool(guard.evaluate(con, NOW, "auto")) is fires


def test_growth_exactly_five_points_and_double(con):
    stage(con, cand=(100, 10), base=(100, 5))      # 10 % против 5 %: ровно +5 п.п. и ровно ×2
    assert kinds(guard.evaluate(con, NOW, "auto"))[0][1] == "pause"


def test_growth_just_below_five_points(con):
    stage(con, cand=(200, 19), base=(200, 10))     # 9.5 % против 5 %: +4.5 п.п.
    assert guard.evaluate(con, NOW, "auto") == []


def test_growth_just_below_double(con):
    stage(con, cand=(100, 14), base=(100, 8))      # +6 п.п., но 14 % < 2 × 8 %
    assert guard.evaluate(con, NOW, "auto") == []


def test_growth_needs_both_conditions_in_exact_arithmetic(con):
    stage(con, cand=(1000, 100), base=(1000, 50))  # ровно +5.0 п.п. и ×2 без ошибок округления
    assert kinds(guard.evaluate(con, NOW, "auto"))[0][1] == "pause"


def test_normal_crash_rate_is_silent(con):
    stage(con, cand=(100, 4), base=(100, 4))
    assert guard.evaluate(con, NOW, "auto") == []


def test_small_baseline_only_low_data_even_in_auto(con):
    base_id, cand_id = stage(con, cand=(40, 20), base=(19, 0))
    alerts = guard.evaluate(con, NOW, "auto")
    assert kinds(alerts) == [(cand_id, "low_data")]
    assert alerts[0]["baseline"]["window"] == "same"
    assert build_pauses.active(con, cand_id) is None


def test_no_baseline_only_low_data(con):
    cand_id = add_build(con, build=200)
    fill(con, 200, 30, 6)
    assert kinds(guard.evaluate(con, NOW, "auto")) == [(cand_id, "low_data")]
    assert build_pauses.active(con, cand_id) is None


def test_no_baseline_below_ten_percent_is_silent(con):
    add_build(con, build=200)
    fill(con, 200, 40, 3)         # 7.5 %
    assert guard.evaluate(con, NOW, "auto") == []


def test_pending_outcomes_are_not_success(con):
    stage(con, base=(40, 0))
    fill(con, 200, 10, 3)                                 # 30 % среди известных, но их всего 10
    for i in range(30):
        observe(con, 200, f"p{i}", None)                  # 30 ожидающих не набирают знаменатель
    alerts = guard.evaluate(con, NOW, "auto")
    assert [a["kind"] for a in alerts] == ["low_data"]    # полного правила нет, автопаузы нет
    s = guard.sample(con, builds.get(con, 2), NOW - DAY, NOW)
    assert s["observations"] == 10 and s["pending"] == 30


def test_looping_client_does_not_trigger(con):
    stage(con, base=(40, 0))
    fill(con, 200, 25, 0)
    for i in range(100):
        observe(con, 200, "loop", "crash", started=START - i * 1000)
    assert guard.evaluate(con, NOW, "auto") == []        # сбоев всего от 1 установки и ≤ 3 наблюдений


def test_baseline_skips_revoked_and_paused_builds(con):
    old = add_build(con, build=50, published_at=NOW - 12 * DAY)
    revoked = add_build(con, build=90, published_at=NOW - 11 * DAY, revoked=1)
    paused = add_build(con, build=100, published_at=NOW - 10 * DAY)
    cand = add_build(con, build=200, published_at=NOW - 3 * DAY)
    build_pauses.pause(con, paused, by="owner", reason={}, now=NOW - 5 * DAY)
    fill(con, 50, 40, 0)
    fill(con, 90, 40, 20)
    fill(con, 100, 40, 20)
    fill(con, 200, 30, 6)
    alerts = guard.evaluate(con, NOW, "auto")
    assert kinds(alerts) == [(cand, "pause")]
    assert alerts[0]["baseline"]["build_id"] == old


def test_channels_and_platforms_are_independent(con):
    # плохая бета и плохой Android не служат базой и не мешают кандидату iOS release
    stage(con, base=(40, 0))
    add_build(con, channel="beta", build=150, published_at=NOW - 5 * DAY)
    fill(con, 150, 40, 20, channel="beta")
    add_build(con, platform="android", build=300, published_at=NOW - 2 * DAY)
    fill(con, 300, 40, 20, platform="android")
    fill(con, 200, 40, 2)
    alerts = guard.evaluate(con, NOW, "auto")
    assert sorted((a["platform"], a["channel"], a["kind"]) for a in alerts) == [("android", "release", "low_data"),
                                                                              ("ios", "beta", "low_data")]


def test_old_builds_are_not_evaluated(con):
    stage(con, base=(40, 0))
    con.execute("UPDATE builds SET published_at = ? WHERE build = 200", (NOW - 15 * DAY,))
    fill(con, 200, 40, 20)
    assert guard.evaluate(con, NOW, "auto") == []


# --- режимы ---

def test_off_mode_does_nothing(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    assert guard.evaluate(con, NOW, "off") == []
    assert build_pauses.active(con, cand) is None


def test_warn_mode_never_pauses(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    assert kinds(guard.evaluate(con, NOW, "warn")) == [(cand, "would_pause")]
    assert build_pauses.active(con, cand) is None


def test_auto_mode_pauses_with_reason(con):
    base, cand = stage(con, cand=(40, 20), base=(40, 0))
    alerts = guard.evaluate(con, NOW, "auto")
    assert kinds(alerts) == [(cand, "pause")]
    a = alerts[0]
    assert (a["platform"], a["channel"], a["version"], a["at"]) == ("ios", "release", "1.1.0", NOW)
    assert a["sample"]["observations"] == 40 and a["baseline"]["build_id"] == base
    paused = build_pauses.active(con, cand)
    assert paused["paused_by"] == "auto" and paused["paused_at"] == NOW
    assert paused["reason"]["sample"] == a["sample"] and paused["reason"]["baseline"] == a["baseline"]
    assert paused["reason"]["thresholds"] == guard.THRESHOLDS


def test_unknown_mode_is_rejected(con):
    with pytest.raises(ValueError):
        guard.evaluate(con, NOW, "loud")


# --- повторы, возобновление, перезапуск ---

def test_repeated_evaluate_confirmed_gives_no_alert_and_one_pause(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    [alert] = guard.evaluate(con, NOW, "auto")
    guard.confirm(con, alert)
    assert guard.evaluate(con, NOW + H, "auto") == []
    assert con.execute("SELECT COUNT(*) FROM build_pauses WHERE build_id = ?", (cand,)).fetchone()[0] == 1
    assert con.execute("SELECT COUNT(*) FROM rollout_alerts").fetchone()[0] == 1


def test_unconfirmed_alert_is_returned_again_without_new_pause(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    first = guard.evaluate(con, NOW, "auto")
    second = guard.evaluate(con, NOW + H, "auto")
    assert kinds(first) == kinds(second) == [(cand, "pause")]
    assert second[0]["at"] == NOW                                # время паузы, а не нового расчёта
    assert con.execute("SELECT COUNT(*) FROM build_pauses").fetchone()[0] == 1


def test_confirm_is_idempotent(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    [alert] = guard.evaluate(con, NOW, "warn")
    guard.confirm(con, alert)
    guard.confirm(con, alert)
    assert con.execute("SELECT COUNT(*) FROM rollout_alerts").fetchone()[0] == 1


def test_guard_does_not_pause_again_after_manual_resume(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    [alert] = guard.evaluate(con, NOW, "auto")
    guard.confirm(con, alert)
    assert build_pauses.resume(con, cand, by="owner", now=NOW + H)
    alerts = guard.evaluate(con, NOW + 2 * H, "auto")
    assert build_pauses.active(con, cand) is None
    assert [a["kind"] for a in alerts] == ["would_pause"]   # только уведомление
    assert build_pauses.was_resumed(con, cand)


def test_guard_never_resumes(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    guard.evaluate(con, NOW, "auto")
    con.execute("DELETE FROM telemetry_launch_events")       # статистика пропала
    guard.evaluate(con, NOW + H, "auto")
    guard.evaluate(con, NOW + H, "warn")
    assert build_pauses.active(con, cand) is not None


def test_state_survives_restart(tmp_path):
    path = tmp_path / "s.db"
    con = connect(path)
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    [alert] = guard.evaluate(con, NOW, "auto")
    con.close()
    con = connect(path)                                      # перезапуск: всё из БД
    assert build_pauses.active(con, cand)["paused_by"] == "auto"
    assert kinds(guard.evaluate(con, NOW + H, "auto")) == [(cand, "pause")]   # недоставленное вернулось
    guard.confirm(con, alert)
    con.close()
    con = connect(path)
    assert guard.evaluate(con, NOW + 2 * H, "auto") == []
    assert con.execute("SELECT COUNT(*) FROM build_pauses").fetchone()[0] == 1


def test_would_pause_then_pause_are_separate_alerts(con):
    _, cand = stage(con, cand=(40, 20), base=(40, 0))
    [warn] = guard.evaluate(con, NOW, "warn")
    assert warn["kind"] == "would_pause"
    guard.confirm(con, warn)
    assert guard.evaluate(con, NOW + H, "warn") == []
    assert kinds(guard.evaluate(con, NOW + H, "auto")) == [(cand, "pause")]


# --- малая выборка, переход low_data -> would_pause ---

def test_small_candidate_sample_gives_low_data_without_pause(con):
    _, cand = stage(con, cand=(10, 3), base=(40, 0))          # 30 %, 3 установки со сбоем, но наблюдений < 20
    alerts = guard.evaluate(con, NOW, "auto")
    assert kinds(alerts) == [(cand, "low_data")]
    assert build_pauses.active(con, cand) is None


@pytest.mark.parametrize("total,crashes", [(10, 2), (10, 0), (40, 3)])
def test_small_sample_below_conditions_is_silent(con, total, crashes):
    stage(con, cand=(total, crashes), base=(40, 0))           # < 3 установок со сбоем / доля < 10 %
    assert guard.evaluate(con, NOW, "auto") == []


def test_low_data_then_full_rule_gives_second_alert_and_no_repeat(con):
    _, cand = stage(con, cand=(10, 5), base=(40, 0))
    [first] = guard.evaluate(con, NOW, "warn")
    assert first["kind"] == "low_data"
    guard.confirm(con, first)
    assert guard.evaluate(con, NOW + H, "warn") == []          # low_data повторно не приходит
    fill(con, 200, 20, 10, prefix="more")                      # выборка выросла до полного правила
    [second] = guard.evaluate(con, NOW + 2 * H, "warn")
    assert (second["kind"], second["build_id"]) == ("would_pause", cand)
    guard.confirm(con, second)
    assert guard.evaluate(con, NOW + 3 * H, "warn") == []
    kinds_stored = [r[0] for r in con.execute("SELECT kind FROM rollout_alerts ORDER BY kind")]
    assert kinds_stored == ["low_data", "would_pause"]


# --- база: окно ---

def test_baseline_same_window_is_preferred_and_described(con):
    base_id, _ = stage(con, cand=(40, 20), base=(40, 0))
    base = guard.evaluate(con, NOW, "warn")[0]["baseline"]
    assert (base["window"], base["since"], base["until"], base["build_id"]) == ("same", NOW - DAY, NOW, base_id)


def test_baseline_falls_back_to_first_day_after_publication(con):
    base_published = NOW - 10 * DAY
    base_id, cand = stage(con)
    fill(con, 100, 40, 0, started=base_published + 5 * H)     # в окне [NOW-24ч, NOW) базы почти нет
    fill(con, 100, 3, 0, prefix="late")
    fill(con, 200, 40, 20)
    [alert] = guard.evaluate(con, NOW, "auto")
    base = alert["baseline"]
    assert alert["kind"] == "pause"
    assert (base["window"], base["since"], base["until"]) == ("first_day", base_published, base_published + DAY)
    assert (base["observations"], base["crashes"], base["build_id"]) == (40, 0, base_id)


def test_baseline_first_day_too_small_is_insufficient(con):
    stage(con)
    fill(con, 100, 15, 0, started=NOW - 10 * DAY + H)          # первые сутки: 15 < 20
    fill(con, 200, 40, 20)
    [alert] = guard.evaluate(con, NOW, "auto")
    assert alert["kind"] == "low_data" and alert["baseline"]["window"] == "same"


def test_baseline_events_outside_first_day_do_not_count(con):
    stage(con)
    fill(con, 100, 40, 0, started=NOW - 10 * DAY + DAY + H)    # вторые сутки после публикации
    fill(con, 200, 40, 20)
    assert [a["kind"] for a in guard.evaluate(con, NOW, "auto")] == ["low_data"]


# --- исходы: задержанный и лимит по известным ---

def late_outcome(con, obs, kind, received_at):
    row = con.execute("SELECT * FROM telemetry_launch_events WHERE observation_id = ? AND kind = 'start'", (obs,)).fetchone()
    con.execute("INSERT INTO telemetry_launch_events (event_id, observation_id, installation_id, kind, occurred_at, "
                "observation_started_at, platform, app_version, build_id, channel, os_major, device_family, category, "
                "fingerprint, received_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (str(uuid.uuid4()), obs, row["installation_id"], kind, received_at, row["observation_started_at"],
                 row["platform"], row["app_version"], row["build_id"], row["channel"], row["os_major"],
                 row["device_family"], "managed", "f" * 64, received_at))


def test_delayed_crash_is_counted_in_next_evaluate(con):
    base_id, cand = stage(con, base=(40, 0))
    fill(con, 200, 25, 0)
    pending = [observe(con, 200, f"d{i}", None) for i in range(5)]     # старты без исхода
    first = guard.evaluate(con, NOW, "warn")
    assert first == []                                                  # 5 ожидающих — не успех, не сбой
    b = builds.get(con, cand)
    assert guard.sample(con, b, NOW - DAY, NOW)["pending"] == 5
    for obs in pending:                                                 # сбои дошли позже старта
        late_outcome(con, obs, "crash", NOW + 30 * 60_000)
    alerts = guard.evaluate(con, NOW + H, "warn")
    assert kinds(alerts) == [(cand, "would_pause")]
    assert alerts[0]["sample"]["crashes"] == 5 and alerts[0]["sample"]["pending"] == 0


def test_installation_limit_applies_among_known_outcomes(con):
    b = builds.get(con, add_build(con, build=200))
    for i in range(4):                                                  # первые 4 старта установки — без исхода
        observe(con, 200, "slow", None, started=START - 60 * 60_000 + i * 1000)
    for i in range(5):                                                  # потом 5 с известным исходом
        observe(con, 200, "slow", "crash", started=START + i * 1000)
    s = guard.sample(con, b, NOW - DAY, NOW)
    assert s["observations"] == 3 and s["crashes"] == 3                 # 3 известных, а не «первые три старта»
    assert s["pending"] == 4 and s["unknown"] == 0                      # ожидающие — без лимита


# --- build_pauses ---

def test_build_pauses_lifecycle(con):
    assert build_pauses.active(con, 7) is None and not build_pauses.was_resumed(con, 7)
    assert build_pauses.pause(con, 7, by="auto", reason={"a": 1}, now=10) is True
    assert build_pauses.pause(con, 7, by="owner", reason={"b": 2}, now=11) is False
    assert build_pauses.active(con, 7) == {"paused_at": 10, "paused_by": "auto", "reason": {"a": 1}}
    assert build_pauses.resume(con, 7, by="owner", now=12) is True
    assert build_pauses.resume(con, 7, by="owner", now=13) is False
    assert build_pauses.active(con, 7) is None and build_pauses.was_resumed(con, 7)
    assert build_pauses.pause(con, 7, by="owner", reason={}, now=14) is True      # после возобновления можно снова


@pytest.mark.parametrize("offset", [0, 1000])
def test_recent_baseline_never_extends_past_evaluation_time(con, offset):
    # Часы клиента могут опережать сервер. Начало ровно в now войдёт только в следующий расчёт.
    add_build(con, build=100, published_at=NOW - 6 * H)
    candidate = add_build(con, build=200, published_at=NOW - 3 * H, version="1.1.0")
    fill(con, 100, 19, 0)
    observe(con, 100, "early-clock", "clean", started=NOW + offset)
    fill(con, 200, 20, 8)
    [alert] = guard.evaluate(con, NOW, "warn")
    assert alert["kind"] == "low_data"
    assert alert["baseline"]["observations"] == 19
    assert alert["baseline"]["until"] == NOW
    [next_alert] = guard.evaluate(con, NOW + offset + 1, "warn")
    assert next_alert["kind"] == "would_pause"
    assert next_alert["baseline"]["observations"] == 20
    assert build_pauses.active(con, candidate) is None
