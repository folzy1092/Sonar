"""Дашборд: уникальные люди, «открыл vs слушал», DAU/WAU/MAU, сервисы и платформы, подписки и прогноз."""
from sonar import subs
from sonar.admin import dashboard as D
from sonar.events import day_of

DAY = subs.DAY_MS
NOW = 1_795_000_000_000  # фиксированное «сейчас» — тест не зависит от часов


def user(con, uid, created=NOW - 100 * DAY):
    n = con.execute("SELECT COUNT(*) FROM users").fetchone()[0] + 1
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, n, uid, uid, uid, created))


def ev(con, uid, kind, at, platform="windows", ref=None, artist=None, device=None):
    con.execute("INSERT INTO events (user_id, device_id, platform, kind, service, ref, artist, title, at, day)"
                " VALUES (?,?,?,?,?,?,?,?,?,?)",
                (uid, device or f"{uid}-{platform}", platform, kind,
                 {"sc": "soundcloud", "ym": "yandex"}.get(ref.split(":")[0]) if ref else None, ref, artist,
                 ref and f"t{ref}", at, day_of(at)))


def test_open_vs_listen_counts_people_not_events(con):
    for u in ("a", "b", "c"):
        user(con, u)
    today = day_of(NOW)
    ev(con, "a", "open", NOW)
    ev(con, "a", "open", NOW + 1)              # второе открытие того же — всё равно один человек
    play(con, "a", "sc:1", NOW + 2)
    play(con, "a", "sc:2", NOW + 3)
    ev(con, "b", "open", NOW)                  # открыл и ушёл
    play(con, "c", "ym:1", NOW)                # прослушивание без open тоже значит «открыл»
    s = D.summary(con, today, today)
    assert (s["openers"], s["listeners"], s["idle"], s["plays"]) == (3, 2, 1, 3)
    assert s["per_listener"] == 1.5 and s["listen_share"] == 67


def test_period_uniques_not_sum_of_days(con):
    user(con, "a")
    for d in range(5):
        play(con, "a", "sc:1", NOW - d * DAY)
    end = day_of(NOW)
    assert D.summary(con, D.shift(end, -4), end)["listeners"] == 1
    days = D.series(con, D.shift(end, -6), end)
    assert len(days) == 7 and [d["listeners"] for d in days] == [0, 0, 1, 1, 1, 1, 1]


def test_dau_wau_mau(con):
    for u in ("a", "b", "c", "d"):
        user(con, u)
    ev(con, "a", "open", NOW)
    ev(con, "b", "open", NOW - 3 * DAY)
    ev(con, "c", "open", NOW - 20 * DAY)
    ev(con, "d", "open", NOW - 40 * DAY)
    a = D.active(con, day_of(NOW))
    assert (a["dau"], a["wau"], a["mau"], a["stickiness"]) == (1, 2, 3, 33)


def test_services_platforms_and_tops(con):
    for u in ("a", "b"):
        user(con, u)
    t = day_of(NOW)
    play(con, "a", "sc:1", NOW, artist="Kyle")
    play(con, "a", "sc:1", NOW + 1, artist="kyle")
    play(con, "b", "sc:1", NOW + 2, artist="Kyle")
    play(con, "b", "ym:9", NOW + 3, artist="Zemfira")
    ev(con, "a", "open", NOW, platform="windows")
    ev(con, "b", "open", NOW + 4, platform="windows")
    ev(con, "b", "open", NOW + 5, platform="ios")
    sv = {s["key"]: (s["users"], s["plays"]) for s in D.by_service(con, t, t)}
    assert sv["soundcloud"] == (2, 3) and sv["yandex"] == (1, 1) and sv["spotify"] == (0, 0)
    pl = {p["key"]: (p["users"], p["listeners"]) for p in D.by_platform(con, t, t)}
    assert pl["windows"] == (2, 2) and pl["ios"] == (1, 1)
    assert D.top_tracks(con, t, t)[0]["ref"] == "sc:1" and D.top_tracks(con, t, t)[0]["users"] == 2
    top = D.top_artists(con, t, t)
    assert top[0]["users"] == 2 and top[0]["plays"] == 3  # «Kyle» и «kyle» — один исполнитель


def test_registrations_by_local_day(con):
    user(con, "a", created=NOW)
    user(con, "b", created=NOW - 2 * DAY)
    end = day_of(NOW)
    assert D.summary(con, end, end)["registrations"] == 1
    assert sum(d["registrations"] for d in D.series(con, D.shift(end, -6), end)) == 2


def test_empty_db_gives_zeroes_and_no_forecast(con):
    t = day_of(NOW)
    d = D.build(con, D.shift(t, -29), t, now=NOW)
    assert d["period"]["openers"] == 0 and d["period"]["per_listener"] is None
    assert d["top_tracks"] == [] and d["forecast"] is None
    assert d["subs"]["active"] == 0 and d["subs"]["revenue"] == {}


# ---- подписки ----

def test_grant_chains_and_kinds(con):
    user(con, "a")
    subs.grant(con, "a", "echo", 30, 190, now=NOW)
    subs.grant(con, "a", "echo", 30, 190, now=NOW + DAY)       # продление до конца — встаёт в очередь
    rows = subs.history(con, "a")
    assert [r["kind"] for r in rows] == ["renew", "new"]
    assert rows[0]["started_at"] == rows[1]["ends_at"]
    act = subs.active(con, "a", NOW + 2 * DAY)
    assert act.plan == "echo" and act.ends_at == NOW + 60 * DAY


def test_subscription_summary(con):
    for u in ("a", "b", "c"):
        user(con, u)
    subs.grant(con, "a", "ping", 30, 100, now=NOW - 25 * DAY)   # кончится через 5 дней
    subs.grant(con, "b", "fleet", 30, 380, now=NOW - DAY)
    subs.grant(con, "c", "pod", 10, 0, now=NOW - 20 * DAY)      # уже кончилась
    t = day_of(NOW)
    s = D.subscriptions(con, D.shift(t, -29), t, now=NOW)
    assert s["active"] == 2 and {p["plan"]: p["users"] for p in s["by_plan"]} == {"ping": 1, "echo": 0, "pod": 0, "fleet": 1}
    assert s["new"] == 3 and s["renew"] == 0 and s["expiring_7d"] == 1
    assert s["revenue"] == {"RUB": 480}


def test_renew_rate_counts_only_decided(con):
    for u in ("a", "b", "c", "d"):
        user(con, u)
    # a: кончилась 40 дней назад и продлил; b: кончилась 40 дней назад, не продлил;
    # c: кончилась 2 дня назад, ещё думает — не считаем; d: продлил заранее, период кончился вчера — считаем.
    subs.grant(con, "a", "ping", 30, 100, now=NOW - 70 * DAY)
    subs.grant(con, "a", "ping", 30, 100, now=NOW - 39 * DAY)
    subs.grant(con, "b", "ping", 30, 100, now=NOW - 70 * DAY)
    subs.grant(con, "c", "ping", 30, 100, now=NOW - 32 * DAY)
    subs.grant(con, "d", "ping", 30, 100, now=NOW - 31 * DAY)
    subs.grant(con, "d", "ping", 30, 100, now=NOW - 5 * DAY)
    renewed, due = D.renew_rate(con, NOW)
    # «a» первый период и «d» первый период — продлены; «a» второй (кончился 9 дней назад) — не продлён и решён.
    assert (renewed, due) == (2, 4)


def test_forecast_formula(con):
    # 10 действующих, 4 из них кончатся за 30 дней; продлений 1 из 2; новых: 6 за последние 30 дней, 4 — за прошлые.
    for i in range(20):
        user(con, f"u{i}")
    for i in range(4):   # прошлые 30–60 дней — новые, у двоих периоды по 10 дней уже кончились (одного продлили)
        subs.grant(con, f"u{i}", "ping", 10 if i < 2 else 90, 100, now=NOW - 50 * DAY)
    subs.grant(con, "u0", "ping", 90, 100, now=NOW - 40 * DAY)  # продлил u0 ровно в конец периода
    for i in range(4, 10):  # последние 30 дней — 6 новых
        subs.grant(con, f"u{i}", "ping", 30 if i < 7 else 60, 100, now=NOW - 20 * DAY)
    f = D.forecast(con, NOW)
    assert f["active"] == 9 and f["new_last"] == 6 and f["new_prev"] == 4
    assert f["renewed"] == 1 and f["due"] == 2 and f["renew_rate"] == 50
    assert f["expiring"] == 3            # u4–u6 (30 дней с NOW−20 кончатся через 10)
    assert f["new_next"] == 8            # тренд: 2·6 − 4
    assert f["estimate"] == round(9 - 3 + 3 * 0.5 + 8)
    assert f["low"] <= f["estimate"] <= f["high"]
    assert f["revenue"] == round((3 * 0.5 + 8) * 100)


def test_forecast_unknown_rate_gives_wide_range(con):
    user(con, "a")
    subs.grant(con, "a", "ping", 20, 0, now=NOW - 5 * DAY)
    f = D.forecast(con, NOW)
    assert f["renew_rate"] is None and f["revenue"] is None
    # 1 действует и кончится; новых 1 и 0 → тренд 2. Вилка: никто не продлит и 1 новый … все продлят и 2 новых.
    assert (f["low"], f["estimate"], f["high"]) == (1, 2, 3)


# ---- динамика ----

def test_compare_with_previous_period(con):
    for u in ("a", "b", "c"):
        user(con, u)
    end = day_of(NOW)
    play(con, "a", "sc:1", NOW - 10 * DAY)                    # прошлые 7 дней: 1 слушатель
    for u in ("a", "b", "c"):
        play(con, u, "sc:1", NOW - DAY)                       # эти 7 дней: 3
    rows = {r["key"]: r for r in D.compare(con, D.shift(end, -6), end)["rows"]}
    assert (rows["listeners"]["now"], rows["listeners"]["before"], rows["listeners"]["delta"]) == (3, 1, 200)
    assert rows["registrations"]["delta"] is None             # прошлого не было — не «+∞%»


def test_pace_linear_trend():
    series = [{"listeners": v} for v in (1, 2, 3, 4, 5, 6, 7, 8, 9, 10)]
    p = D.pace(series, "listeners", ahead=30)
    assert p["now"] == 7.0 and p["per_week"] == 7.0 and p["later"] == 37.0
    assert D.pace(series[:5], "listeners") is None            # меньше недели — тренд не строим
    assert D.pace([{"listeners": 0}] * 10, "listeners") is None
    assert D.pace([{"listeners": v} for v in (9, 8, 7, 6, 5, 4, 3, 2, 1, 0)], "listeners")["later"] == 0  # не ниже нуля


def test_milestone_date_and_progress(con):
    for i in range(20):
        user(con, f"u{i}", created=NOW - (i % 10) * DAY)       # 20 человек, все за последние 10 дней
    end = day_of(NOW)
    m = D.milestone(con, D.shift(end, -9), end, now=NOW)
    assert (m["total"], m["target"], m["progress"]) == (20, 25, 67)
    assert m["per_day"] == 2.0 and m["days"] == 3 and m["date"] == day_of(NOW + 3 * DAY)
    quiet = D.milestone(con, D.shift(end, -40), D.shift(end, -30), now=NOW)
    assert quiet["date"] is None


# ---- §5а: дашборд из того, что сервер уже знает (plays, сессии, снимки плеера) ----

def play(con, uid, ref, at, artist="Kyle"):
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)", (uid, ref, artist, at, 1000))


def session(con, uid, platform, seen, version="0.3.12"):
    con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, app_version, created_at,"
                " last_seen_at) VALUES (?,?,?,?,?,?,?,?,?)",
                (f"s_{uid}_{platform}", uid, f"h_{uid}_{platform}", f"d_{uid}_{platform}", "dev", platform, version, seen, seen))


def setting(con, uid, key, value):
    import json
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?, 'setting', ?, ?, 1, 0)",
                (uid, key, json.dumps(value)))


def test_without_events_plays_and_sessions_fill_the_dashboard(con):
    for u in ("a", "b", "c"):
        user(con, u)
    t = day_of(NOW)
    play(con, "a", "sc:1", NOW)
    play(con, "a", "sc:1", NOW + 1)
    play(con, "b", "ym:2", NOW - 3 * DAY, artist="Zemfira")
    session(con, "a", "windows", NOW)
    session(con, "c", "ios", NOW)                      # зашёл, ничего не слушал
    s = D.summary(con, t, t)
    assert (s["openers"], s["listeners"], s["idle"], s["plays"]) == (2, 1, 1, 2)
    a = D.active(con, t)
    assert (a["dau"], a["wau"]) == (2, 3)
    days = D.series(con, D.shift(t, -6), t)
    assert days[-1]["plays"] == 2 and days[-4]["listeners"] == 1
    pl = {p["key"]: (p["users"], p["listeners"]) for p in D.by_platform(con, t, t)}
    assert pl["windows"] == (1, 1) and pl["ios"] == (1, 0)
    assert D.by_service(con, D.shift(t, -6), t)[0] == {"key": "soundcloud", "users": 1, "plays": 2}


def test_play_events_do_not_count_as_plays(con):
    user(con, "a")
    t = day_of(NOW)
    ev(con, "a", "play", NOW, ref="sc:1")      # клиенты play не шлют; старое событие — только «открыл»
    play(con, "a", "sc:1", NOW)
    s = D.summary(con, t, t)
    assert (s["openers"], s["plays"]) == (1, 1)


def test_compare_ignores_last_seen_snapshots(con):
    """Пять человек каждый день открывают, трое слушают: последний заход в сессиях не должен давать «рост»."""
    for u in "abcde":
        user(con, u)
        for d in range(60):
            ev(con, u, "open", NOW - d * DAY)
        session(con, u, "windows", NOW)
    for u in "abc":
        for d in range(60):
            play(con, u, "sc:1", NOW - d * DAY)
    t = day_of(NOW)
    rows = {r["key"]: r for r in D.compare(con, D.shift(t, -29), t)["rows"]}
    assert rows["openers"]["now"] == rows["openers"]["before"] == 5 and rows["openers"]["delta"] == 0
    days = D.series(con, D.shift(t, -6), t)
    assert {d["openers"] for d in days} == {5}, "без скачка в последний день"


def test_versions_sort_numerically(con):
    for u in ("a", "b"):
        user(con, u)
    session(con, "a", "windows", NOW, "0.3.9")
    session(con, "b", "windows", NOW, "0.3.12")
    assert [v["version"] for v in D.versions(con, NOW)] == ["0.3.12", "0.3.9"]


def test_top_tracks_take_titles_from_library(con):
    import json
    user(con, "a")
    t = day_of(NOW)
    play(con, "a", "sc:7", NOW)
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES ('a', 'like', 'sc:7', ?, 1, 0)",
                (json.dumps({"track": {"ref": "sc:7", "title": "cold room", "artist": "kyle"}}),))
    top = D.top_tracks(con, t, t)
    assert top[0]["title"] == "cold room" and top[0]["users"] == 1
    play(con, "a", "ym:404", NOW + 1, artist="")
    assert {x["ref"]: x["title"] for x in D.top_tracks(con, t, t)}["ym:404"] == "ym:404"   # нечего показать — ссылка
    assert [x["artist"] for x in D.top_artists(con, t, t)] == ["Kyle"]                      # без исполнителя — мимо


def test_heatmap_by_weekday_and_hour(con):
    from datetime import datetime
    from sonar.events import tz
    user(con, "a")
    play(con, "a", "sc:1", NOW)
    play(con, "a", "sc:2", NOW + 60_000)
    t = day_of(NOW)
    when = datetime.fromtimestamp(NOW / 1000, tz())
    grid = D.heatmap(con, t, t)
    assert grid[when.weekday()][when.hour] == 2 and sum(map(sum, grid)) == 2


def test_now_listening_respects_privacy(con):
    import json
    for u in ("a", "b"):
        user(con, u)
    state = json.dumps({"ref": "sc:1", "is_playing": True, "track": {"title": "zombie", "artist": "cowboyclicker"}})
    for u in ("a", "b"):
        con.execute("INSERT INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?, 1, ?, ?)",
                    (u, NOW - 10_000, state))
    setting(con, "b", "privacy.now_playing", "nobody")
    live = D.now_listening(con, NOW)
    shown = [x for x in live if not x["hidden"]]
    assert len(live) == 2 and [x["username"] for x in shown] == ["a"] and shown[0]["title"] == "zombie"
    hidden = [x for x in live if x["hidden"]][0]
    assert hidden["username"] is None and hidden["title"] is None
    assert D.now_listening(con, NOW + D.LIVE_MS + 60_000) == []          # снимок устарел — уже не слушает
    setting(con, "a", "privacy.now_playing", "friends")
    assert [x["username"] for x in D.now_listening(con, NOW) if not x["hidden"]] == ["a"]
    assert all(x["hidden"] for x in D.now_listening(con, NOW, owner=False)), "помощнику — только «всем»"


def test_versions_and_connected_services(con):
    for u in ("a", "b", "c"):
        user(con, u)
    session(con, "a", "windows", NOW, "0.3.12")
    session(con, "b", "windows", NOW, "0.3.9")
    session(con, "c", "windows", NOW - 40 * DAY, "0.2.0")          # давно не заходил — не в счёт
    v = {(x["platform"], x["version"]): x["users"] for x in D.versions(con, NOW)}
    assert v == {("windows", "0.3.12"): 1, ("windows", "0.3.9"): 1}
    con.execute("INSERT INTO service_accounts (user_id, service, credentials, connected_at) VALUES ('a', 'yandex', x'00', 0)")
    conn = {x["key"]: x["users"] for x in D.connected_services(con)}
    assert conn["yandex"] == 1 and conn["soundcloud"] == 0


def test_dashboard_page_renders_new_panels(con):
    t = day_of(NOW)
    d = D.build(con, t, t, now=NOW)
    assert d["now_listening"] == [] and d["heatmap"] == [[0] * 24 for _ in range(7)] and d["period_artists"] == []


def test_live_window_matches_oauth_now():
    from sonar.now_playing import STALE_MS
    assert D.LIVE_MS == STALE_MS


def test_gift_campaign_does_not_inflate_paid_forecast(con):
    for uid in ("paid", "gift", "extended"):
        user(con, uid)
    subs.grant(con, "paid", "ping", 30, 100, now=NOW - 20 * DAY)
    subs.grant(con, "extended", "ping", 30, 100, now=NOW - 40 * DAY)
    first = D.forecast(con, NOW)
    subs.grant(con, "gift", "ping", 30, 0, source="gift_campaign", now=NOW - DAY)
    subs.grant(con, "extended", "ping", 30, 0, source="gift_campaign", now=NOW - 10 * DAY)
    f = D.forecast(con, NOW)
    assert f["active"] == 3 and f["expiring"] == 3
    assert f["new_last"] == first["new_last"] and f["new_next"] == first["new_next"]
    assert f["renewed"] == 0 and f["due"] == 0
    assert f["revenue"] == round((0.5 + f["new_next"]) * 100)
    assert D.subscriptions(con, D.shift(day_of(NOW), -29), day_of(NOW), NOW)["revenue"] == {"RUB": 100}
