"""Фоновый сбор системных и HTTP-метрик."""
from __future__ import annotations

import asyncio
import logging
import sqlite3
import time
from contextlib import closing
from pathlib import Path

from . import monitoring, rollout_guard
from .monitor_resources import ResourceSampler

log = logging.getLogger("sonar.monitor")
INTERVAL_S = 30
ROLLOUT_INTERVAL_S = 10 * 60


async def monitor_loop(app, db_path: Path, traffic: monitoring.Traffic, data_dir: Path) -> None:
    resources = ResourceSampler(db_path, data_dir / "support_files", data_dir)

    def collect(now, requests):
        sample = resources.sample()
        with closing(monitoring.open_existing(db_path)) as con:
            monitoring.record_sample(con, now, sample, requests)
            # Переход сохраняется только после отправки (confirm): сбой отправки не теряет предупреждение.
            return monitoring.evaluate_alerts(con, now, persist=False)

    def confirm(alert):
        with closing(monitoring.open_existing(db_path)) as con:
            monitoring.confirm_alert(con, alert)

    while True:
        started = time.monotonic()
        slot_time = int(time.time())  # интервал замера определяет начало итерации, а не момент записи
        try:
            alerts = await asyncio.to_thread(collect, slot_time, traffic.drain())
            await _deliver(app, alerts, confirm)
        except Exception as error:
            log.warning("Сбой фонового сбора метрик (%s)", type(error).__name__)
        await asyncio.sleep(max(0.1, INTERVAL_S - (time.monotonic() - started)))


async def rollout_guard_loop(app, db_path: Path, mode: str) -> None:
    """Сторож выпуска раз в `ROLLOUT_INTERVAL_S`; режим `off` — ничего не считает (docs/RELIABILITY_7.md п. 4)."""
    if mode == "off":
        return
    while True:
        started = time.monotonic()
        await rollout_guard_pass(app, db_path, mode, int(time.time() * 1000))
        await asyncio.sleep(max(0.1, ROLLOUT_INTERVAL_S - (time.monotonic() - started)))


def _open_rows(db_path: Path):
    """Своё соединение сторожа: `rollout_guard` и `builds` читают строки по именам колонок."""
    con = monitoring.open_existing(db_path)
    con.row_factory = sqlite3.Row
    return con


async def rollout_guard_pass(app, db_path: Path, mode: str, now_ms: int) -> None:
    """Один проход: расчёт в потоке со своим соединением и доставка. Сбой не роняет цикл и не пишет данные в лог."""
    def evaluate():
        with closing(_open_rows(db_path)) as con:
            return rollout_guard.evaluate(con, now_ms, mode)

    def confirm(alert):
        with closing(_open_rows(db_path)) as con:
            rollout_guard.confirm(con, alert)

    try:
        alerts = await asyncio.to_thread(evaluate)
        await _deliver(app, alerts, confirm, hook="on_rollout_alert")
    except Exception as error:
        log.warning("Сбой сторожа выпуска (%s)", type(error).__name__)


async def _deliver(app, alerts: list[dict], confirm, hook: str = "on_monitor_alert") -> None:
    """Отправляет предупреждения и запоминает только доставленные. Недоставленное вернётся на следующей итерации."""
    callback = getattr(app.state, hook, None)
    for alert in alerts:
        if callback is not None:
            try:
                await callback(alert)
            except Exception as error:
                log.warning("Не удалось отправить предупреждение %s (%s), повтор на следующей итерации",
                            alert["kind"], type(error).__name__)
                continue
        try:
            await asyncio.to_thread(confirm, alert)
        except Exception as error:
            log.warning("Не удалось запомнить предупреждение %s (%s)", alert["kind"], type(error).__name__)
