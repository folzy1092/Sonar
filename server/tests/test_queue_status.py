"""X08. Только временные базы, штатные критерии задач и искусственные маркеры."""
from contextlib import closing
import json
import sqlite3
import subprocess
import sys
import time

import pytest

from scripts import queue_status as view
from sonar import db, pay_notify, payments, promo_settlement

NOW = 1_800_000_000_000
DAY = 86_400_000
MARKER = "PRIVATE_TEST_MARKER"


def notice(con, i, delay, *, attempts=0, lease=0, ttl=3000, now=NOW):
    con.execute("""INSERT INTO pay_notify_outbox
                   (dedup_key,message,target_chat,next_at,expires_at,attempts,lease_until)
                   VALUES (?,?,987654321,?,?,?,?)""",
                (f"{MARKER}-{i}", MARKER, now+delay, now+ttl, attempts, now+lease))


def order(con, i, *, checked=None, age=DAY, provider=True, status="pending"):
    con.execute("""INSERT INTO payments
                   (id,plan,months,amount,status,created_at,updated_at,checked_at,provider_id,paid_at)
                   VALUES (?,?,1,123,?,?,?,?,?,?)""",
                (str(i), MARKER, status, NOW-age, NOW, checked, f"{MARKER}-{i}" if provider else None,
                 NOW-age if status == "paid" else None))


def test_outbox_deadlines_leases_and_limit(con):
    notice(con, 1, 0)
    notice(con, 2, -1465, attempts=1)
    notice(con, 3, 1)
    notice(con, 4, -5000, lease=1, attempts=pay_notify.OUTBOX_MAX_ATTEMPTS)
    notice(con, 5, -5000, ttl=0)
    notice(con, 6, -5000, attempts=pay_notify.OUTBOX_MAX_ATTEMPTS)
    snapshot = view.sample(con, NOW)
    assert snapshot["notifications"] == dict(due=2, lag_ms=1465, waiting=1, leased=1, cleanup=2)
    assert MARKER not in repr(snapshot) and '987654321' not in repr(snapshot)
    assert view.sample(con, NOW+1)["notifications"]["cleanup"] == 3
    assert con.execute("SELECT count(*) FROM pay_notify_outbox").fetchone()[0] == 6


def test_reconciliation_uses_worker_cutoffs_and_not_batch_size(con):
    order(con, 1, checked=NOW-payments.STALE_MS)
    order(con, 2, checked=NOW-payments.STALE_MS-1)
    order(con, 3, age=100)
    order(con, 4, age=payments.STALE_HORIZON_MS)
    order(con, 5, provider=False)
    order(con, 6, status="paid")
    current = view.sample(con, NOW)["reconciliation"]
    assert current == dict(due=len(payments.stale_pending(con, NOW)), waiting=1, lag_ms=100)
    assert current["due"] == 2
    for i in range(60):
        order(con, 10+i)
    assert len(payments.stale_pending(con, NOW)) == 50
    assert view.sample(con, NOW)["reconciliation"]["due"] == 62


def test_promo_window_matches_sweep(con):
    con.execute("""INSERT INTO promo_campaigns VALUES
      (1,'test','test','active','fixed',1,1,1,1,1,0,1,'[]','[]','[]','[]',0)""")
    for i, (status, age, checked, state, until) in enumerate([
        ('paid', 10*DAY, NOW-DAY-5, 'used', 0),
        ('paid', 180*DAY, NOW-DAY-7, 'used', 0),
        ('paid', 20*DAY, NOW-DAY, 'used', 0),
        ('canceled', 40*DAY, NOW-DAY-3, 'released', NOW-30*DAY+1),
        ('canceled', 40*DAY, NOW-DAY-7, 'released', NOW-30*DAY),
    ]):
        order(con, i, checked=checked, age=age, status=status)
        con.execute("""INSERT INTO promo_reservations
            (order_id,request_id,user_id,campaign_id,list_amount,amount,discount,state,expires_at)
            VALUES (?,?,?,1,124,123,1,?,?)""", (str(i), str(i), MARKER, state, until))
    row = view.sample(con, NOW)["after_checkout"]
    assert row == dict(due=len(promo_settlement.due_after_checkout(con, NOW)), waiting=1, lag_ms=5)
    assert row["due"] == 2


def test_empty_and_unknown_are_different(con):
    con.execute("DROP TABLE pay_notify_outbox")
    result = view.sample(con, NOW)
    assert result["notifications"] is None
    assert result["webhooks"] is None  # только память другого процесса
    assert result["reconciliation"] == dict(due=0, waiting=0, lag_ms=0)
    assert 'Нет данных' in view.render(result)
    assert 'готово 0' in view.render(result)


def cli(path, *args):
    result = subprocess.run([sys.executable, "-B", view.__file__, str(path), *args],
                            text=True, capture_output=True, timeout=10)
    assert MARKER not in result.stdout + result.stderr
    assert not result.stderr
    return result


@pytest.mark.parametrize("case", ["missing", "invalid", "old_schema"])
def test_unavailable_data_no_create_or_error_details(tmp_path, case):
    path = tmp_path / f"{MARKER}?mode=rwc.sqlite"
    if case == "invalid":
        path.write_text(MARKER)
    if case == "old_schema":
        with closing(sqlite3.connect(path)) as con:
            con.execute("CREATE TABLE earlier(id)")
    before = path.read_bytes() if path.exists() else None
    result = cli(path, "--json")
    assert result.returncode == 1
    assert all(v is None for v in json.loads(result.stdout).values())
    assert (path.read_bytes() if path.exists() else None) == before


def test_cli_read_only_wal_snapshot(tmp_path):
    path = tmp_path / f"test ? # {MARKER}.sqlite"
    with closing(db.connect(path)) as writer:
        now = time.time_ns() // 1_000_000
        notice(writer, 1, -5, ttl=DAY, now=now)
        writer.execute("BEGIN")
        notice(writer, 2, -10, ttl=DAY, now=now)
        before = path.read_bytes()
        wal = path.with_name(path.name+"-wal")
        before_wal = wal.read_bytes()
        result = cli(path, "--json")
        assert result.returncode == 0
        seen = json.loads(result.stdout)
        assert seen["notifications"]["due"] + seen["notifications"]["waiting"] == 1
        assert seen["webhooks"] is None
        assert path.read_bytes() == before and wal.read_bytes() == before_wal
        assert writer.in_transaction
        writer.rollback()


def test_queries_are_aggregate_only_and_isolated(con):
    notice(con, 1, -10)
    order(con, 1)
    forbidden = []

    def check(action, table, column, *_):
        if action == sqlite3.SQLITE_READ and column in {
            'user_id', 'message', 'dedup_key', 'target_chat', 'target_thread', 'checkout_url', 'amount',
        }:
            forbidden.append(column)
            return sqlite3.SQLITE_DENY
        if action not in {sqlite3.SQLITE_SELECT, sqlite3.SQLITE_READ, sqlite3.SQLITE_FUNCTION}:
            forbidden.append(action)
            return sqlite3.SQLITE_DENY
        if table == "promo_reservations":
            return sqlite3.SQLITE_DENY  # имитируем недоступную ветку
        return sqlite3.SQLITE_OK

    con.set_authorizer(check)
    try:
        result = view.sample(con, NOW)
    finally:
        con.set_authorizer(None)
    assert not forbidden
    assert result["after_checkout"] is None
    assert result["reconciliation"]["due"] == result["notifications"]["due"] == 1


def test_report_stays_useful_with_partial_schema(tmp_path):
    path = tmp_path / f"{MARKER}.sqlite"
    with closing(sqlite3.connect(path)) as con:
        con.execute("CREATE TABLE pay_notify_outbox(next_at, expires_at, attempts, lease_until)")
    result = cli(path)
    assert result.returncode == 0
    assert "готово 0" in result.stdout and "Нет данных" in result.stdout
    assert result.stdout.count("отставание 0 мс") == 1
