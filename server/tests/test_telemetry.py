"""Суточные сводки для обучения Mix и сведения (telemetry.py, api/telemetry.py, админка): приём, проверка схемы,
повтор дня, чистка 30 дней, CSV."""
import csv
import io
import json
import re
from datetime import datetime, timedelta, timezone
from html import unescape

import pytest
from fastapi.testclient import TestClient

from sonar import telemetry
from sonar.admin.auth import FACTORY_LOGIN, AdminAuth
from sonar.api import auth as api_auth
from sonar.api import telemetry as api_telemetry
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import QUIET
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
DAY_MS = 86_400_000


def today(shift=0) -> str:
    return (datetime.now(timezone.utc).date() + timedelta(days=shift)).isoformat()


def summary(**over):
    body = {
        "v": 1, "platform": "windows", "app_version": "0.6.387", "day": today(-1),
        "mix": {"modes": {"normal": {"served": 10, "skipped": 3, "finished": 6}},
                "tracks": [{"mode": "normal", "outcome": "skip", "bpm": 120.5, "key": "8A", "genre": "hip-hop", "source": "sc"},
                           {"mode": "normal", "outcome": "finish", "bpm": None, "key": None, "genre": None, "source": "ym"}]},
        "blend": [{"kind": "crossfade", "len_s": 8, "beatmatch": True, "bpm_a": 120.0, "bpm_b": 124.0, "key_a": "8A",
                   "key_b": "9A", "pitch_shift": -0.5, "rating": 1, "fallback": False}],
    }
    body.update(over)
    return body


@pytest.fixture
def site(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    monkeypatch.setattr(api_telemetry, "_limit", api_telemetry.Limiter(limit=10, window_s=3600))
    telemetry.reset_seen()
    app = create_app(con, Settings(data_dir=tmp_path))
    return TestClient(app, base_url="http://testserver")


def register(c, login="mira"):
    token = c.post("/api/auth/register", json={"login": login, "password": "secret-pass", "device": PC}).json()["session"]
    return {"Authorization": f"Bearer {token}"}


def rows(con):
    return con.execute("SELECT * FROM telemetry_daily ORDER BY id").fetchall()


DIAG = "/api/telemetry/daily/blend-diagnostics"
LEGACY = "/api/telemetry/daily"


def register_ios(c):
    phone = {"id": "phone-fixture", "name": "Synthetic iPhone", "platform": "ios"}
    r = c.post("/api/auth/register", json={"login": "qaphone", "password": "secret-pass", "device": phone})
    assert r.status_code == 200
    token = r.json()["session"]
    return {"Authorization": f"Bearer {token}"}


def blend_diagnostic():
    b = summary(platform="ios", mix={})
    b["blend"][0].update(b_clock_stall=True)
    return b


def test_blend_diagnostic_only_accepted_by_new_path_and_ios_session(site, con):
    ios = register_ios(site)
    windows = register(site)
    body = blend_diagnostic()
    assert DIAG in QUIET
    assert site.post(DIAG, json=body).status_code == 401
    assert site.post(LEGACY, headers=ios, json=body).status_code == 422  # оригинальный контракт по-прежнему строгий
    assert site.post(DIAG, headers=windows, json=body).status_code == 422
    assert site.post(DIAG, headers=ios, json={**body, "platform": "android"}).status_code == 422
    for fields in ({"fallback": True}, {"b_clock_stall": "true"}, {"b_clock_stall": 1}, {"track_id": "synthetic"}):
        bad = {**body, "blend": [{**body["blend"][0], **fields}]}
        assert site.post(DIAG, headers=ios, json=bad).status_code == 422
    assert rows(con) == []
    assert site.post(DIAG, headers=ios, json=body).status_code == 204
    (row,) = rows(con)
    assert row.keys() == ["id", "day", "platform", "app_version", "received_at", "payload"]
    assert row["received_at"] % DAY_MS == 0
    assert json.loads(row["payload"])["blend"][0]["b_clock_stall"] is True
    assert not any(x in row["payload"] for x in ("phone-fixture", "qaphone", "track_id"))


def test_blend_diagnostic_shares_daily_dedup_and_limiter_both_ways(site, con, monkeypatch):
    h = register_ios(site)
    body = blend_diagnostic()
    legacy = summary(platform="ios", mix={})
    assert site.post(DIAG, headers=h, json=body).status_code == 204
    assert site.post(LEGACY, headers=h, json=legacy).status_code == 204
    assert site.post(LEGACY, headers=h, json={**legacy, "day": today(-2)}).status_code == 204
    assert site.post(DIAG, headers=h, json={**body, "day": today(-2)}).status_code == 204
    assert len(rows(con)) == 2
    assert json.loads(rows(con)[0]["payload"])["blend"][0]["b_clock_stall"] is True
    assert "b_clock_stall" not in json.loads(rows(con)[1]["payload"])["blend"][0]
    monkeypatch.setattr(api_telemetry, "_limit", api_telemetry.Limiter(limit=1, window_s=3600))
    assert site.post(LEGACY, headers=h, json={**legacy, "day": today(-3)}).status_code == 204
    assert site.post(DIAG, headers=h, json={**body, "day": today(-4)}).status_code == 429


def test_valid_summary_is_stored_without_user(site, con):
    h = register(site)
    r = site.post("/api/telemetry/daily", headers=h, json=summary())
    assert r.status_code == 204 and r.content == b""
    (row,) = rows(con)
    assert row.keys() == ["id", "day", "platform", "app_version", "received_at", "payload"], "ни user_id, ни IP, ни User-Agent"
    assert (row["day"], row["platform"], row["app_version"]) == (today(-1), "windows", "0.6.387")
    assert " " not in row["payload"].replace("hip-hop", "") and json.loads(row["payload"])["blend"][0]["kind"] == "crossfade"
    assert "testclient" not in json.dumps([list(r) for r in rows(con)]) and "mira" not in row["payload"]


def test_requires_session(site, con):
    assert site.post("/api/telemetry/daily", json=summary()).status_code == 401
    assert site.post("/api/telemetry/daily", headers={"Authorization": "Bearer nope"}, json=summary()).status_code == 401
    assert rows(con) == []


def mutate(path_value):
    def make():
        b = summary()
        path_value(b)
        return b
    return make


BAD = {
    "bpm zero": lambda b: b["mix"]["tracks"][0].update(bpm=0),
    "bpm_a zero": lambda b: b["blend"][0].update(bpm_a=0),
    "extra top": lambda b: b.update(login="mira"),
    "extra in track": lambda b: b["mix"]["tracks"][0].update(title="Song"),
    "extra in blend": lambda b: b["blend"][0].update(track_id="x"),
    "platform": lambda b: b.update(platform="linux"),
    "version": lambda b: b.update(app_version="x" * 33),
    "day format": lambda b: b.update(day="12.12.2026"),
    "day future": lambda b: b.update(day=today(3)),
    "day old": lambda b: b.update(day=today(-8)),
    "v": lambda b: b.update(v=2),
    "tracks too long": lambda b: b["mix"].update(tracks=b["mix"]["tracks"][:1] * 501),
    "blend too long": lambda b: b.update(blend=b["blend"][:1] * 301),
    "modes too many": lambda b: b["mix"].update(modes={f"m{i}": {"served": 1, "skipped": 0, "finished": 0} for i in range(17)}),
    "mode key": lambda b: b["mix"]["modes"].update({"Bad Key": {"served": 1, "skipped": 0, "finished": 0}}),
    "negative count": lambda b: b["mix"]["modes"]["normal"].update(served=-1),
    "outcome": lambda b: b["mix"]["tracks"][0].update(outcome="love"),
    "source": lambda b: b["mix"]["tracks"][0].update(source="tidal"),
    "camelot": lambda b: b["mix"]["tracks"][0].update(key="13A"),
    "camelot blend": lambda b: b["blend"][0].update(key_a="8C"),
    "genre long": lambda b: b["mix"]["tracks"][0].update(genre="g" * 33),
    "len_s": lambda b: b["blend"][0].update(len_s=121),
    "pitch": lambda b: b["blend"][0].update(pitch_shift=13),
    "rating": lambda b: b["blend"][0].update(rating=0),
    "beatmatch type": lambda b: b["blend"][0].update(beatmatch="yes"),
    "kind": lambda b: b["blend"][0].update(kind="Cross Fade"),
}


@pytest.mark.parametrize("name", list(BAD))
def test_invalid_summary_is_422(site, con, name):
    h = register(site)
    body = summary()
    BAD[name](body)
    r = site.post("/api/telemetry/daily", headers=h, json=body)
    assert r.status_code == 422 and r.json()["error"]["code"] == "invalid_summary", r.text
    assert rows(con) == []


def test_not_json_is_400(site):
    h = register(site)
    assert site.post("/api/telemetry/daily", headers={**h, "content-type": "application/json"}, content=b"{").status_code == 400


def test_body_over_256_kb_is_413(site, con):
    h = register(site)
    big = summary()
    big["mix"]["tracks"][0]["genre"] = "я" * telemetry.BODY_MAX
    assert site.post("/api/telemetry/daily", headers=h, json=big).status_code == 413
    assert rows(con) == []


def test_body_over_256_kb_in_chunks_is_413(site, con):
    h = register(site)
    big = json.dumps(summary(app_version="0.6.387", mix={"tracks": [dict(summary()["mix"]["tracks"][0], genre="я" * 20)] * 500}))
    pad = " " * (telemetry.BODY_MAX + 10)

    def chunks():                     # без Content-Length: клиент шлёт по кускам
        yield big[:50].encode()
        for _ in range(4):
            yield pad.encode()[: len(pad) // 4 + 1]
        yield big[50:].encode()
    r = site.post("/api/telemetry/daily", headers={**h, "content-type": "application/json"}, content=chunks())
    assert r.status_code == 413 and rows(con) == []


def test_null_mix_and_blend_are_empty(site, con):
    h = register(site)
    assert site.post("/api/telemetry/daily", headers=h, json=summary(mix=None, blend=None)).status_code == 204
    b = summary()
    b["mix"].update(modes=None, tracks=None)
    assert site.post("/api/telemetry/daily", headers=h, json=b).status_code == 204
    assert len(rows(con)) == 1 and json.loads(rows(con)[0]["payload"])["mix"] == {"modes": {}, "tracks": []}


def test_edge_values_pass(site, con):
    h = register(site)
    b = summary(day=today(-7))
    b["blend"][0].update(len_s=0, pitch_shift=12, rating=-1, fallback=True, bpm_a=None, key_b="12B")
    b["mix"]["tracks"] = b["mix"]["tracks"][:1] * 500
    b["blend"] = b["blend"][:1] * 300
    assert site.post("/api/telemetry/daily", headers=h, json=b).status_code == 204 and len(rows(con)) == 1


def test_same_day_from_same_account_is_not_written_twice(site, con):
    h = register(site)
    assert site.post("/api/telemetry/daily", headers=h, json=summary()).status_code == 204
    assert site.post("/api/telemetry/daily", headers=h, json=summary(app_version="0.6.388")).status_code == 204
    assert len(rows(con)) == 1
    assert site.post("/api/telemetry/daily", headers=h, json=summary(day=today(-2))).status_code == 204
    assert len(rows(con)) == 2, "другой день — пишем"
    other = register(site, "lev")
    assert site.post("/api/telemetry/daily", headers=other, json=summary()).status_code == 204
    assert len(rows(con)) == 3, "другой аккаунт — пишем"


def test_seen_is_hmac_in_memory_and_forgets_old_days(site):
    telemetry.reset_seen()
    telemetry.remember("u_1", "d_1", today(-1))
    assert telemetry.seen("u_1", "d_1", today(-1)) and not telemetry.seen("u_2", "d_1", today(-1))
    assert not telemetry.seen("u_1", "d_2", today(-1)), "другое устройство того же аккаунта — другая сводка"
    assert all(isinstance(k, bytes) and len(k) == 32 for k in telemetry._seen), "в памяти только HMAC"
    assert not any(b"u_1" in k for k in telemetry._seen)
    telemetry.remember("u_1", "d_1", today(-9))
    telemetry.forget_old()
    assert telemetry.seen("u_1", "d_1", today(-1)) and not telemetry.seen("u_1", "d_1", today(-9))


def test_pc_and_iphone_of_one_account_both_write(site, con):
    h = register(site)
    login = site.post("/api/auth/login", json={"login": "mira", "password": "secret-pass",
                                               "device": {"id": "phone-1", "name": "iPhone", "platform": "ios"}})
    assert login.status_code == 200, login.text
    phone = {"Authorization": f"Bearer {login.json()['session']}"}
    assert site.post("/api/telemetry/daily", headers=h, json=summary()).status_code == 204
    assert site.post("/api/telemetry/daily", headers=phone, json=summary(platform="ios")).status_code == 204
    assert site.post("/api/telemetry/daily", headers=phone, json=summary(platform="ios")).status_code == 204
    assert [r["platform"] for r in rows(con)] == ["windows", "ios"]


def test_received_at_is_rounded_to_utc_day(con):
    s = telemetry.Summary.model_validate(summary())
    now = 1_800_000_123_456
    telemetry.store(con, s, now)
    assert rows(con)[0]["received_at"] == now - now % DAY_MS


def test_telemetry_requests_not_in_access_log(site, caplog):
    import logging
    assert "/api/telemetry/daily" in QUIET
    h = register(site)
    with caplog.at_level(logging.INFO, logger="sonar.web"):
        assert site.post("/api/telemetry/daily", headers=h, json=summary()).status_code == 204
        assert site.post("/api/telemetry/daily", headers=h, json={"x": 1}).status_code == 422
        site.get("/api/status")      # обычный запрос в журнале есть — значит, журнал в тесте включён
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("HTTP")]
    assert len(lines) == 1 and "/api/status" in lines[0], lines      # ни приёма, ни отказа сводки (там IP и User-Agent)


def test_empty_summary_is_accepted_but_not_stored(site, con):
    h = register(site)
    assert site.post("/api/telemetry/daily", headers=h, json=summary(mix={}, blend=[])).status_code == 204
    assert rows(con) == []


def test_rate_limit_per_account(site, con):
    h = register(site)
    for i in range(10):
        assert site.post("/api/telemetry/daily", headers=h, json=summary(day=today(-1))).status_code == 204
    r = site.post("/api/telemetry/daily", headers=h, json=summary())
    assert r.status_code == 429 and r.headers["retry-after"] == "3600"
    assert site.post("/api/telemetry/daily", headers=register(site, "lev"), json=summary()).status_code == 204


def test_prune_removes_older_than_30_days(con):
    s = telemetry.Summary.model_validate(summary())
    now = now_ms()
    telemetry.store(con, s, now - 31 * DAY_MS)
    telemetry.store(con, s, now - telemetry.RETENTION_DAYS * DAY_MS - 1000)
    fresh = telemetry.store(con, s, now - 29 * DAY_MS)
    assert telemetry.RETENTION_DAYS == 30
    assert telemetry.prune(con, now) == 2
    assert [r["id"] for r in rows(con)] == [fresh]


def test_prune_loop_prunes_telemetry(con, monkeypatch):
    import asyncio
    from sonar import __main__ as main_mod
    s = telemetry.Summary.model_validate(summary())
    telemetry.store(con, s, now_ms() - 40 * DAY_MS)

    async def go():
        t = asyncio.create_task(main_mod.prune_loop(con, every_s=0.01))
        await asyncio.sleep(0.05)
        t.cancel()
    asyncio.run(go())
    assert rows(con) == []


# ---- CSV ----

def test_csv_columns_content_and_formula_escape(con):
    b = summary()
    b["mix"]["tracks"][0]["genre"] = "=cmd"
    telemetry.store(con, telemetry.Summary.model_validate(b))
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="old")), now_ms() - 31 * DAY_MS)
    mix = telemetry.mix_csv(con).splitlines()
    assert mix[0] == "day,platform,app_version,row,mode,outcome,bpm,key,genre,source,served,skipped,finished"
    assert f"{today(-1)},windows,0.6.387,track,normal,skip,120.5,8A,'=cmd,sc,,," in mix
    assert f"{today(-1)},windows,0.6.387,track,normal,finish,,,,ym,,," in mix
    assert f"{today(-1)},windows,0.6.387,mode,normal,,,,,,10,3,6" in mix
    assert len(mix) == 4 and "old" not in "".join(mix), "старше 30 дней в выгрузку не идёт"
    blend = telemetry.blend_csv(con).splitlines()
    assert blend[0] == "day,platform,app_version,kind,len_s,beatmatch,bpm_a,bpm_b,key_a,key_b,pitch_shift,rating,fallback"
    assert blend[1] == f"{today(-1)},windows,0.6.387,crossfade,8.0,1,120.0,124.0,8A,9A,-0.5,1,0", "отрицательное число — не формула"
    assert len(blend) == 2


def test_csv_newest_first_and_truncated_marker(con, monkeypatch):
    telemetry.store(con, telemetry.Summary.model_validate(summary(day=today(-3))))
    telemetry.store(con, telemetry.Summary.model_validate(summary(day=today(-1))))
    telemetry.store(con, telemetry.Summary.model_validate(summary(day=today(-1), app_version="second")))
    lines = telemetry.blend_csv(con).splitlines()[1:]
    assert [l.split(",")[2] for l in lines] == ["second", "0.6.387", "0.6.387"]
    assert [l.split(",")[0] for l in lines] == [today(-1), today(-1), today(-3)]
    monkeypatch.setattr(telemetry, "CSV_MAX_LINES", 2)
    cut = telemetry.blend_csv(con).splitlines()
    assert len(cut) == 4 and cut[-1] == "обрезано на 2"
    monkeypatch.setattr(telemetry, "CSV_MAX_LINES", 3)
    assert "обрезано" not in telemetry.blend_csv(con), "ровно по лимиту — не режем"


def test_cell_escapes_strings_only():
    assert telemetry._cell("=cmd") == "'=cmd" and telemetry._cell("@x") == "'@x" and telemetry._cell("-1+2") == "'-1+2"
    assert telemetry._cell(-0.5) == "-0.5" and telemetry._cell(True) == "1" and telemetry._cell(None) == ""


def _admin(con, tmp_path, *, change_password=True):
    password = AdminAuth(con).ensure_factory()
    c = TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")
    csrf = lambda html: re.search(r'name="csrf" value="([^"]+)"', html).group(1)  # noqa: E731
    page = c.get("/admin/login")
    c.post("/admin/login", data={"login": FACTORY_LOGIN, "password": password, "csrf": csrf(page.text)}, follow_redirects=False)
    if change_password:
        new = "river-sonar-42"
        page = c.get("/admin/password")
        c.post("/admin/password", data={"csrf": csrf(page.text), "old": password, "new": new, "again": new}, follow_redirects=False)
    return c


def test_admin_downloads(con, tmp_path):
    b = summary()
    b["mix"]["tracks"][0]["genre"] = "=cmd"
    telemetry.store(con, telemetry.Summary.model_validate(b))
    c = _admin(con, tmp_path)
    anon = TestClient(c.app, base_url="http://testserver")
    assert anon.get("/admin/telemetry/mix.csv", follow_redirects=False).headers["location"] == "/admin/login"
    r = c.get("/admin/telemetry/mix.csv")
    assert r.status_code == 200 and r.headers["content-type"].startswith("text/csv")
    assert "attachment" in r.headers["content-disposition"] and "sonar-mix-" in r.headers["content-disposition"]
    assert r.text.startswith("﻿day,platform,app_version,row,mode") and "'=cmd" in r.text
    r = c.get("/admin/telemetry/blend.csv")
    assert r.status_code == 200 and "sonar-blend-" in r.headers["content-disposition"] and "crossfade" in r.text
    assert c.get("/admin/telemetry/other.csv").status_code == 404
    page = c.get("/admin/audit").text
    assert "/telemetry/mix.csv" in page and "/telemetry/blend.csv" in page


def test_blend_diagnostic_export_is_explicit_and_old_csv_bytes_do_not_change(con, tmp_path):
    body = blend_diagnostic()
    first = body["blend"][0]
    body["blend"] = [first, {**first, "b_clock_stall": False}, {**first, "b_clock_stall": None}]
    telemetry.store(con, telemetry.parse(json.dumps(body).encode(), blend_diagnostics=True))
    assert "b_clock_stall" not in json.loads(rows(con)[0]["payload"])["blend"][2]
    c = _admin(con, tmp_path)
    path = "/admin/telemetry/blend.csv"
    diag = path + "?schema=diagnostic"
    anon = TestClient(c.app, base_url="http://testserver")
    assert anon.get(diag, follow_redirects=False).headers["location"] == "/admin/login"
    old_header = "day,platform,app_version,kind,len_s,beatmatch,bpm_a,bpm_b,key_a,key_b,pitch_shift,rating,fallback"
    old_row = f"{today(-1)},ios,0.6.387,crossfade,8.0,1,120.0,124.0,8A,9A,-0.5,1,0"
    assert c.get(path).content == ("\ufeff" + old_header + "\r\n" + (old_row + "\r\n") * 3).encode()
    new = c.get(diag)
    assert new.status_code == 200 and "sonar-blend-diagnostic-" in new.headers["content-disposition"]
    parsed = list(csv.DictReader(io.StringIO(new.text.lstrip("\ufeff"))))
    assert [r["b_clock_stall"] for r in parsed] == ["1", "0", ""]
    assert c.get(diag + "&view=text").content == new.content
    view = c.get("/admin/telemetry/blend/preview").text
    assert diag in view and "Это не замер тишины и не диагноз" in view


@pytest.mark.parametrize(("kind", "label"), [
    ("mix", "Открыть Mix CSV текстом"),
    ("blend", "Открыть Сведение CSV текстом"),
])
def test_admin_telemetry_csv_inline_is_same_export(con, tmp_path, monkeypatch, kind, label):
    data = summary()
    data["mix"]["tracks"][0]["genre"] = 'электро, "live"'
    telemetry.store(con, telemetry.Summary.model_validate(data))
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="after_cap", day=today(-2))))
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="outside_retention", day=today())),
                    now_ms() - 31 * DAY_MS)
    monkeypatch.setattr(telemetry, "CSV_MAX_LINES", 1)
    c = _admin(con, tmp_path)
    path = f"/admin/telemetry/{kind}.csv"

    download = c.get(path)
    inline = c.get(path, params={"view": "text"})
    assert download.status_code == inline.status_code == 200
    assert download.headers["content-type"] == "text/csv; charset=utf-8"
    assert download.headers["content-disposition"].startswith("attachment; filename=")
    assert inline.headers["content-type"] == "text/plain; charset=utf-8"
    assert inline.headers["content-disposition"] == "inline"
    assert inline.headers["cache-control"] == "no-store"
    assert inline.headers["x-content-type-options"] == "nosniff"
    assert inline.headers["content-security-policy"] == c.get("/admin/audit").headers["content-security-policy"]
    assert inline.content == download.content
    assert inline.content.startswith(bytes.fromhex("efbbbf"))
    assert inline.text.endswith("обрезано на 1\r\n")
    assert "after_cap" not in inline.text and "outside_retention" not in inline.text
    if kind == "mix":
        assert 'электро, ""live""' in inline.text

    journal = c.get("/admin/audit").text
    assert f'href="{path}?view=text">{label}</a>' in journal
    assert f'href="{path}" download' in journal
    assert f'href="/admin/telemetry/{kind}/preview"' in journal


def test_admin_telemetry_csv_inline_keeps_guard(con, tmp_path):
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="not_a_public_row")))
    factory = _admin(con, tmp_path, change_password=False)
    anon = TestClient(factory.app, base_url="http://testserver")
    for kind in ("mix", "blend"):
        path = f"/admin/telemetry/{kind}.csv?view=text"
        for client, dest in ((anon, "/admin/login"), (factory, "/admin/password")):
            r = client.get(path, follow_redirects=False)
            assert r.status_code == 303 and r.headers["location"] == dest
            assert r.headers["cache-control"] == "no-store"
            assert "not_a_public_row" not in r.text


def test_admin_telemetry_csv_inline_rejects_unexpected_kind_or_mode(con, tmp_path):
    c = _admin(con, tmp_path)
    for path in ("/other.csv?view=text", "/mix.csv?view=html", "/mix.csv?view=",
                 "/blend.csv?view=TEXT", "/blend.csv?view=text&view=text"):
        r = c.get("/admin/telemetry" + path)
        assert r.status_code == 404 and r.content == b""
        assert r.headers["cache-control"] == "no-store"


def _preview_rows(response):
    body = response.text.split("<tbody>", 1)[1].split("</tbody>", 1)[0]
    return [[unescape(cell) for cell in re.findall(r"<td>(.*?)</td>", row, re.S)]
            for row in re.findall(r"<tr>(.*?)</tr>", body, re.S)]


def test_admin_telemetry_preview_requires_same_session_as_csv(con, tmp_path):
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="not_a_public_row")))
    factory = _admin(con, tmp_path, change_password=False)
    anon = TestClient(factory.app, base_url="http://testserver")
    for kind in ("mix", "blend"):
        path = f"/admin/telemetry/{kind}/preview"
        for client, dest in ((anon, "/admin/login"), (factory, "/admin/password")):
            r = client.get(path, follow_redirects=False)
            assert r.status_code == 303 and r.headers["location"] == dest
            assert r.headers["cache-control"] == "no-store"
            assert "not_a_public_row" not in r.text


def test_admin_telemetry_preview_matches_csv_with_safe_html(con, tmp_path):
    data = summary()
    data["mix"]["tracks"][0]["genre"] = "<b>тег</b>"
    data["mix"]["tracks"][1]["genre"] = "=fixture"
    row_id = telemetry.store(con, telemetry.Summary.model_validate(data))
    # Чужие поля из хранилища не должны попасть в выдачу, даже если они уже оказались в записи.
    payload = json.loads(rows(con)[0]["payload"])
    payload["not_projected"] = "private_top_fixture"
    payload["mix"]["tracks"][0]["not_projected"] = "private_track_fixture"
    payload["blend"][0]["not_projected"] = "private_blend_fixture"
    con.execute("UPDATE telemetry_daily SET payload = ? WHERE id = ?", (json.dumps(payload), row_id))
    con.commit()
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="outside_retention")),
                    now_ms() - 31 * DAY_MS)
    c = _admin(con, tmp_path)
    journal = c.get("/admin/audit")
    for kind in ("mix", "blend"):
        path = f"/admin/telemetry/{kind}/preview"
        assert f'href="{path}"' in journal.text
        assert f'href="/admin/telemetry/{kind}.csv" download' in journal.text
        r = c.get(path)
        assert r.status_code == 200 and r.headers["content-type"].startswith("text/html")
        assert "content-disposition" not in r.headers
        assert r.headers["cache-control"] == "no-store"
        assert r.headers["referrer-policy"] == "no-referrer"
        assert "default-src 'none'" in r.headers["content-security-policy"]
        assert "script-src" not in r.headers["content-security-policy"] and "<script" not in r.text
        assert "outside_retention" not in r.text and "private_" not in r.text
        export = c.get(f"/admin/telemetry/{kind}.csv")
        expected = list(csv.reader(io.StringIO(export.text.lstrip("\ufeff"))))
        assert _preview_rows(r) == expected[1:]
        if kind == "mix":
            assert "&lt;b&gt;тег&lt;/b&gt;" in r.text and "<b>тег</b>" not in r.text


def test_admin_blend_preview_explains_planned_length_without_changing_csv(con, tmp_path):
    data = summary()
    data["blend"][0].update(kind="smooth", len_s=32, fallback=True)
    telemetry.store(con, telemetry.Summary.model_validate(data))
    c = _admin(con, tmp_path)
    r = c.get("/admin/telemetry/blend/preview")
    assert r.status_code == 200
    assert "длительность по плану, не время слышимого наложения" in r.text
    assert "<code>fallback=1</code>" in r.text
    assert "длительность по плану" not in c.get("/admin/telemetry/mix/preview").text

    export = c.get("/admin/telemetry/blend.csv")
    assert export.content == ("\ufeff" + telemetry.blend_csv(con)).encode("utf-8")
    header, row = list(csv.reader(io.StringIO(export.text.lstrip("\ufeff"))))
    assert _preview_rows(r) == [row]
    assert row[header.index("kind")] == "smooth"
    assert float(row[header.index("len_s")]) == 32
    assert row[header.index("fallback")] == "1"


@pytest.mark.parametrize("kind", ["mix", "blend"])
def test_admin_telemetry_preview_is_paginated_and_bounded(con, tmp_path, kind):
    data = summary()
    total = telemetry.PREVIEW_PAGE_SIZE * telemetry.PREVIEW_MAX_PAGES + 1
    data["mix"] = {"tracks": [dict(data["mix"]["tracks"][0], mode=f"sample_{i}") for i in range(total)]}
    data["blend"] = [dict(data["blend"][0], kind=f"sample_{i}") for i in range(total)]
    telemetry.store(con, telemetry.Summary.model_validate(data))
    c = _admin(con, tmp_path)
    path = f"/admin/telemetry/{kind}/preview"
    # На первой, второй и последней страницах разные строки, а размер ответа не растёт.
    for page in (1, 2, telemetry.PREVIEW_MAX_PAGES):
        r = c.get(path, params={"page": page})
        assert r.status_code == 200 and len(r.content) < 32 * 1024
        records = _preview_rows(r)
        first = (page - 1) * telemetry.PREVIEW_PAGE_SIZE
        field = 4 if kind == "mix" else 3
        assert [row[field] for row in records] == [f"sample_{i}" for i in range(first, first + telemetry.PREVIEW_PAGE_SIZE)]
        assert (f'href="{path}?page={page + 1}"' in r.text) == (page < telemetry.PREVIEW_MAX_PAGES)
        assert (f'href="{path}?page={page - 1}"' in r.text) == (page > 1)
    for invalid in ("0", "-1", "abc", str(telemetry.PREVIEW_MAX_PAGES + 1), "9" * 60):
        r = c.get(path, params={"page": invalid})
        assert r.status_code == 404 and r.headers["cache-control"] == "no-store"
    assert c.get("/admin/telemetry/other/preview").status_code == 404
    assert f"sample_{total - 1}" in c.get(f"/admin/telemetry/{kind}.csv").text, "лимит просмотра не режет CSV"


def test_admin_telemetry_preview_has_independent_summary_limit(con, tmp_path, monkeypatch):
    telemetry.store(con, telemetry.Summary.model_validate(summary(app_version="older_in_window")))
    telemetry.store(con, telemetry.Summary.model_validate(
        summary(app_version="newest", day=today(), mix={"tracks": []})))
    monkeypatch.setattr(telemetry, "PREVIEW_MAX_SUMMARIES", 1)
    c = _admin(con, tmp_path)
    blend = c.get("/admin/telemetry/blend/preview")
    assert [row[2] for row in _preview_rows(blend)] == ["newest"]
    mix = c.get("/admin/telemetry/mix/preview")
    assert mix.status_code == 200 and "На этой странице нет данных." in mix.text
    for kind in ("mix", "blend"):
        assert "older_in_window" in c.get(f"/admin/telemetry/{kind}.csv").text


def test_mac_daily_telemetry(site, con):
    device = {**PC, "platform": "macos", "name": "Mac"}
    session = site.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": device}).json()["session"]
    h = {"Authorization": f"Bearer {session}"}
    assert site.post(LEGACY, headers=h, json=summary(platform="macos")).status_code == 204
    assert rows(con)[0]["platform"] == "macos"
