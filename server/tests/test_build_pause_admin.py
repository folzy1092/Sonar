"""Пауза выпуска в админке и боте: видна владельцу, ставится и снимается вручную с журналом (RELIABILITY_7 п. 4)."""
import asyncio
import json
from types import SimpleNamespace

import pytest

from sonar import build_pauses, builds
from sonar.bot import publishing as P
from test_builds import gh, pub  # noqa: F401  (фикстура и выпуск сборки)
from test_staff import csrf, helper, site  # noqa: F401  (владелец и помощник)

PAGE = "/admin/builds?p=windows&c=dev"
SAMPLE = {"observations": 40, "crashes": 9, "installations": 31, "crashed_installations": 7, "pending": 3, "unknown": 2}
BASELINE = {"observations": 120, "crashes": 4, "installations": 80, "crashed_installations": 4, "pending": 0, "unknown": 1,
            "build_id": 1, "version": "0.1.9"}


@pytest.fixture
def web(site, gh):  # noqa: F811
    site.app.state.github = gh
    return site


def build(web, tmp_path, gh, tag="windows-v0.1.10"):  # noqa: F811
    return pub(web.con, tmp_path, gh, tag, "dev")


def act(client, build_id, action, token=None):
    token = csrf(client.get(PAGE).text) if token is None else token
    return client.post(f"/admin/builds/{build_id}/{action}", data={"csrf": token, "p": "windows", "c": "dev"},
                       follow_redirects=False)


def audit_rows(con, action):
    return con.execute("SELECT admin, target, detail FROM admin_audit WHERE action = ?", (action,)).fetchall()


def test_owner_pauses_and_resumes_with_audit(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    r = act(web.owner, b.id, "pause")
    assert "m=build_paused" in r.headers["location"] and builds.is_paused(web.con, b.id)
    paused = build_pauses.active(web.con, b.id)
    assert paused["reason"] == {"rule": "manual"} and paused["paused_by"].isdigit()
    page = web.owner.get(PAGE).text
    assert "На паузе" in page and "Возобновить" in page and "Файлы на GitHub пауза не скрывает" in page
    assert "Причина: вручную" in page and "администратор folzy" in page
    r = act(web.owner, b.id, "resume")
    assert "m=build_resumed" in r.headers["location"] and not builds.is_paused(web.con, b.id)
    page = web.owner.get(PAGE).text
    assert "Поставить на паузу" in page and "Файлы на GitHub пауза не скрывает" not in page
    [pause_row] = audit_rows(web.con, "build_pause")
    [resume_row] = audit_rows(web.con, "build_resume")
    assert pause_row["admin"] == "folzy" and pause_row["target"] == b.tag and json.loads(pause_row["detail"])["build_id"] == b.id
    assert resume_row["target"] == b.tag


def test_repeated_press_is_not_an_error_and_not_logged_twice(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    assert "m=resume_already" in act(web.owner, b.id, "resume").headers["location"]       # паузы не было
    act(web.owner, b.id, "pause")
    assert "m=pause_already" in act(web.owner, b.id, "pause").headers["location"]
    act(web.owner, b.id, "resume")
    assert "m=resume_already" in act(web.owner, b.id, "resume").headers["location"]
    assert len(audit_rows(web.con, "build_pause")) == 1 and len(audit_rows(web.con, "build_resume")) == 1


def test_missing_csrf_or_unknown_build_is_refused(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    r = web.owner.post(f"/admin/builds/{b.id}/pause", data={"p": "windows", "c": "dev"}, follow_redirects=False)
    assert "e=csrf" in r.headers["location"] and not builds.is_paused(web.con, b.id)
    r = act(web.owner, b.id, "pause", token="wrong")
    assert "e=csrf" in r.headers["location"] and not builds.is_paused(web.con, b.id)
    assert "e=no_build" in act(web.owner, 9999, "pause").headers["location"]
    assert audit_rows(web.con, "build_pause") == []


def test_helper_without_owner_right_is_refused(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    mira = helper(web)
    token = csrf(mira.get("/admin/").text)
    r = mira.post(f"/admin/builds/{b.id}/pause", data={"csrf": token}, follow_redirects=False)
    assert r.status_code == 403 and not builds.is_paused(web.con, b.id)
    build_pauses.pause(web.con, b.id, by="auto", reason={"rule": "manual"}, now=1)
    r = mira.post(f"/admin/builds/{b.id}/resume", data={"csrf": token}, follow_redirects=False)
    assert r.status_code == 403 and builds.is_paused(web.con, b.id)
    assert audit_rows(web.con, "build_resume") == []


def test_page_shows_auto_pause_reason_and_sample(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    reason = {"rule": "crash_rate_growth", "since": 1, "until": 2, "sample": SAMPLE, "baseline": BASELINE, "thresholds": {}}
    build_pauses.pause(web.con, b.id, by="auto", reason=reason, now=1_700_000_000_000)
    page = web.owner.get(PAGE).text
    assert "На паузе" in page and "сторож выпуска (авто)" in page
    assert "Сбоев 9 из 40 наблюдений (7 из 31 установок)" in page
    assert "База — версия 0.1.9: сбоев 4 из 120" in page and "Ожидают исхода: 3, исход неизвестен: 2" in page
    web.con.execute("UPDATE build_pauses SET resumed_at = 5 WHERE build_id = ?", (b.id,))
    build_pauses.pause(web.con, b.id, by="auto", reason={**reason, "baseline": None}, now=2_000_000_000_000)
    assert "Базы нет" in web.owner.get(PAGE).text


def test_refusal_from_builds_is_shown_as_message(web, tmp_path, gh):  # noqa: F811
    b = build(web, tmp_path, gh)
    act(web.owner, b.id, "pause")
    r = web.owner.post(f"/admin/builds/{b.id}/promote", data={"csrf": csrf(web.owner.get(PAGE).text), "target": "release",
                                                             "p": "windows", "c": "dev"}, follow_redirects=False)
    assert "e=paused" in r.headers["location"]
    assert "Сборка на паузе" in web.owner.get(r.headers["location"]).text


def test_bot_branch_marks_paused_build(con, tmp_path, gh):  # noqa: F811
    a = pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    other = pub(con, tmp_path, gh, "windows-v0.1.11", "dev")
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con))
    assert "на паузе" not in P._branch(ctx, "windows", "dev", 0).html
    build_pauses.pause(con, a.id, by="auto", reason={"rule": "crash_rate_growth"}, now=1)
    html = P._branch(ctx, "windows", "dev", 0).html
    line = next(x for x in html.splitlines() if a.tag in x)
    assert "на паузе" in line and "на паузе" not in next(x for x in html.splitlines() if other.tag in x)


def test_bot_shows_refusal_text_for_paused_build(con, tmp_path, gh):  # noqa: F811
    b = pub(con, tmp_path, gh, "windows-v0.1.10", "dev")
    build_pauses.pause(con, b.id, by="auto", reason={"rule": "crash_rate_growth"}, now=1)
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con), settings=SimpleNamespace(data_dir=tmp_path))
    screen = asyncio.run(P._promote(ctx, SimpleNamespace(from_user=SimpleNamespace(id=1)), b.id, "release"))
    assert builds.PAUSED_MESSAGE in screen.html and "paused" not in screen.html.replace(builds.PAUSED_MESSAGE, "")
