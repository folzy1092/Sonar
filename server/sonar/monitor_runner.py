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

    def collect(requests):
        sample = resources.sample()
        now = int(time.time())
        with closing(monitoring.open_existing(db_path)) as con:
            monitoring.record_sample(con, now, sample, requests)
            return monitoring.evaluate_alerts(con, now)

    while True:
        started = time.monotonic()
        try:
            alerts = await asyncio.to_thread(collect, traffic.drain())
            callback = getattr(app.state, "on_monitor_alert", None)
            if callback is not None:
                for alert in alerts:
                    await callback(alert)
        except Exception as error:
            log.warning("Сбой фонового сбора метрик (%s)", type(error).__name__)
        await asyncio.sleep(max(0.1, INTERVAL_S - (time.monotonic() - started)))
