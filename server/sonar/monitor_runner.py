"""Фоновый сбор системных и HTTP-метрик."""
from __future__ import annotations

import asyncio
import logging
import time
from contextlib import closing
from pathlib import Path

from . import monitoring
from .monitor_resources import ResourceSampler

log = logging.getLogger("sonar.monitor")
INTERVAL_S = 30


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


async def _deliver(app, alerts: list[dict], confirm) -> None:
    """Отправляет предупреждения и запоминает только доставленные. Недоставленное вернётся на следующей итерации."""
    callback = getattr(app.state, "on_monitor_alert", None)
    for alert in alerts:
        if callback is not None:
            try:
                await callback(alert)
            except Exception as error:
                log.warning("Не удалось отправить предупреждение %s (%s), повтор на следующей итерации",
                            alert["kind"], type(error).__name__)
                continue
        await asyncio.to_thread(confirm, alert)
