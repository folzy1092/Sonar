"""X08. Локальный срез очередей из SQLite. Не запускает сервер, миграции или обработчики."""
from __future__ import annotations

import argparse
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar import pay_notify, payments  # noqa: E402

DAY_MS = 86_400_000
LABELS = {
    "notifications": "Повторы уведомлений об оплате",
    "reconciliation": "Сверка ожидающих заказов",
    "after_checkout": "Сверка после оформления со скидкой",
    "webhooks": "Вебхуки в памяти процесса",
}

# Как в pay_notify.retry_pending. Учитываем очередь всех направлений до проверки получателя.
# Занятая запись остаётся в работе до конца аренды, даже если это последняя попытка.
_NOTIFICATIONS = """
WITH work AS (
    SELECT next_at, CASE
        WHEN lease_until > :now THEN 'leased'
        WHEN expires_at <= :now OR attempts >= :attempts THEN 'cleanup'
        WHEN next_at > :now THEN 'waiting'
        ELSE 'due' END AS phase
    FROM pay_notify_outbox
)
SELECT count(*) FILTER (WHERE phase='due') AS due,
       coalesce(:now-min(next_at) FILTER (WHERE phase='due'), 0) AS lag_ms,
       count(*) FILTER (WHERE phase='waiting') AS waiting,
       count(*) FILTER (WHERE phase='leased') AS leased,
       count(*) FILTER (WHERE phase='cleanup') AS cleanup
FROM work
"""

# В отличие от рабочего цикла считаем все строки, в том числе за пределами первой партии.
# Если сверки ещё не было, отсчитываем ожидание от создания заказа, а не от эпохи Unix.
_CHECKS = """
SELECT count(*) FILTER (WHERE due) AS due,
       coalesce(:now-min(ready_at) FILTER (WHERE due), 0) AS lag_ms,
       count(*) FILTER (WHERE NOT due) AS waiting
FROM (
    SELECT coalesce(p.checked_at,0) < :now-:interval AS due,
           CASE WHEN coalesce(p.checked_at,0)=0 THEN p.created_at
                ELSE p.checked_at+:interval END AS ready_at
    FROM payments p
"""
# payments.stale_pending и promo_settlement.due_after_checkout.
_RECONCILIATION = _CHECKS + """
    WHERE p.status='pending' AND p.provider_id IS NOT NULL AND p.created_at > :horizon
)
"""
_AFTER_CHECKOUT = _CHECKS + """
    JOIN promo_reservations r ON r.order_id=p.id
    WHERE p.provider_id IS NOT NULL AND (
        (r.state='used' AND p.status IN ('paid','disputed')
         AND (p.paid_at > :paid OR EXISTS (
            SELECT 1 FROM subscriptions s WHERE s.id=p.sub_id AND s.ends_at > :now
         )))
        OR (r.state='released' AND r.expires_at > :released
            AND p.status IN ('created','pending','canceled'))
    )
)
"""


def sample(con: sqlite3.Connection, now: int) -> dict:
    def read(sql, **values):
        try:
            cursor = con.execute(sql, {"now": now, **values})
            row = cursor.fetchone()
        except sqlite3.Error:
            return None
        if not row or any(type(x) is not int or x < 0 for x in row):
            return None
        return {col[0]: n for col, n in zip(cursor.description, row)}

    return {
        "notifications": read(_NOTIFICATIONS, attempts=pay_notify.OUTBOX_MAX_ATTEMPTS),
        "reconciliation": read(_RECONCILIATION, interval=payments.STALE_MS, horizon=now-payments.STALE_HORIZON_MS),
        "after_checkout": read(_AFTER_CHECKOUT, interval=DAY_MS, paid=now-180*DAY_MS, released=now-30*DAY_MS),
        "webhooks": None,  # webhooks.Webhooks.pending существует только в работающем процессе.
    }


def inspect_file(path: Path) -> dict:
    try:
        uri = path.resolve(strict=True).as_uri() + "?mode=ro"
        with closing(sqlite3.connect(uri, uri=True, timeout=1)) as con:
            con.execute("PRAGMA query_only=ON")
            con.execute("PRAGMA trusted_schema=OFF")
            con.execute("BEGIN")
            return sample(con, time.time_ns() // 1_000_000)
    except (OSError, ValueError, sqlite3.Error):
        return dict.fromkeys(LABELS)


def render(queues: dict) -> str:
    lines = []
    for key, label in LABELS.items():
        entry = queues[key]
        if entry is None:
            lines.append(f"{label} — Нет данных")
            continue
        info = (f"готово {entry['due']}, отставание {entry['lag_ms']} мс, "
                f"ожидают срока {entry['waiting']}")
        if key == "notifications":
            info += f", занято {entry['leased']}, к очистке {entry['cleanup']}"
        lines.append(f"{label} — {info}")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", type=Path, help="локальная база SQLite")
    parser.add_argument("--json", action="store_true", help="печатать числа и null для недоступных источников")
    args = parser.parse_args()
    queues = inspect_file(args.database)
    print(json.dumps(queues) if args.json else render(queues))
    return 0 if any(row is not None for row in queues.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
