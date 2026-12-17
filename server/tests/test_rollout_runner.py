"""Фоновый запуск сторожа выпуска: доставка алертов, повтор после сбоя, режим off, настройка из окружения."""
import asyncio
import logging
from types import SimpleNamespace

import pytest

from sonar import build_pauses, config, monitor_runner, rollout_guard
from sonar.db import connect
from test_rollout_guard import DAY, H, NOW, add_build, fill


@pytest.fixture
def db_path(tmp_path):
    path = tmp_path / "rollout.db"
    con = connect(path)
    add_build(con, build=100, published_at=NOW - 10 * DAY, version="1.0.0")
    cand = add_build(con, build=200, published_at=NOW - 3 * DAY, version="1.1.0")
    fill(con, 100, 40, 0)
    fill(con, 200, 40, 20)
    con.close()
    return path, cand


def make_app(callback=None):
    state = SimpleNamespace() if callback is None else SimpleNamespace(on_rollout_alert=callback)
    return SimpleNamespace(state=state)


def run_pass(app, path, mode, now=NOW):
    asyncio.run(monitor_runner.rollout_guard_pass(app, path, mode, now))


def test_alert_is_delivered_once(db_path):
    path, cand = db_path
    received = []

    async def callback(alert):
        received.append(alert)

    app = make_app(callback)
    run_pass(app, path, "warn")
    run_pass(app, path, "warn", NOW + H)
    assert [(a["build_id"], a["kind"]) for a in received] == [(cand, "would_pause")]


def test_failed_callback_is_retried_without_duplicate_after_success(db_path):
    path, cand = db_path
    attempts = []

    async def failing(alert):
        attempts.append("fail")
        raise RuntimeError("telegram down")

    async def working(alert):
        attempts.append("ok")

    run_pass(make_app(failing), path, "warn")
    run_pass(make_app(working), path, "warn", NOW + H)
    run_pass(make_app(working), path, "warn", NOW + 2 * H)
    assert attempts == ["fail", "ok"]


def test_auto_pause_is_redelivered_until_confirmed(db_path):
    path, cand = db_path
    kinds = []

    async def failing(alert):
        kinds.append(alert["kind"])
        raise RuntimeError("telegram down")

    async def working(alert):
        kinds.append(alert["kind"])

    run_pass(make_app(failing), path, "auto")
    run_pass(make_app(working), path, "auto", NOW + H)
    run_pass(make_app(working), path, "auto", NOW + 2 * H)
    assert kinds == ["pause", "pause"]
    con = connect(path)
    assert build_pauses.active(con, cand) is not None
    con.close()


def test_without_callback_alert_is_confirmed_immediately(db_path):
    path, cand = db_path
    run_pass(make_app(), path, "warn")
    con = connect(path)
    assert con.execute("SELECT COUNT(*) FROM rollout_alerts WHERE build_id = ? AND kind = 'would_pause'", (cand,)).fetchone()[0] == 1
    con.close()


def test_off_mode_does_not_evaluate(db_path, monkeypatch):
    path, _ = db_path
    calls = []
    monkeypatch.setattr(rollout_guard, "evaluate", lambda *a, **k: calls.append(a) or [])
    asyncio.run(asyncio.wait_for(monitor_runner.rollout_guard_loop(make_app(), path, "off"), timeout=5))
    assert calls == []


def test_evaluation_failure_does_not_raise_or_leak_data(db_path, caplog):
    path, _ = db_path
    with caplog.at_level(logging.WARNING, logger="sonar.monitor"):
        run_pass(make_app(), path, "bogus")
    assert "ValueError" in caplog.text and "bogus" not in caplog.text


@pytest.mark.parametrize("raw, expected", [
    ("", "warn"), ("off", "off"), ("warn", "warn"), ("auto", "auto"), (" AUTO ", "auto"), ("pause", "warn"),
])
def test_config_mode(monkeypatch, tmp_path, raw, expected):
    monkeypatch.setenv("SONAR_ROLLOUT_GUARD", raw)
    assert config.load(tmp_path / "missing.env").rollout_guard_mode == expected


def test_config_unknown_mode_logs_warning(monkeypatch, tmp_path, caplog):
    monkeypatch.setenv("SONAR_ROLLOUT_GUARD", "pause")
    with caplog.at_level(logging.WARNING, logger="sonar.config"):
        config.load(tmp_path / "missing.env")
    assert "SONAR_ROLLOUT_GUARD" in caplog.text
