"""Строки синхронизации и курсор должны соответствовать одному снимку SQLite."""
import sqlite3
from contextlib import closing

import pytest

from sonar import sync
from sonar.db import connect, tx


@pytest.mark.parametrize("read", ["pull", "snapshot", "snapshot_page"])
def test_concurrent_delete_is_delivered_on_next_pull(tmp_path, read):
    path = tmp_path / "sync.db"
    with closing(connect(path)) as reader, closing(connect(path)) as writer:
        writer.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                       " VALUES ('u', 1, 'user1', 'user1', 'User', 1)")
        like = {"kind": "track"}
        initial, _ = sync.push(writer, "u", [sync.Op("add", "like", "sc:1", like, 1)])
        deleted = None

        def delete_during_read(cursor, values):
            nonlocal deleted
            row = sqlite3.Row(cursor, values)
            # Второе соединение фиксирует удаление после чтения строки, без таймеров и потоков.
            if deleted is None and "value_json" in row.keys():
                deleted, _ = sync.push(writer, "u", [sync.Op("remove", "like", "sc:1", None, 2)])
            return row

        reader.row_factory = delete_during_read
        if read == "pull":
            page = sync.pull(reader, "u", 0)
            rev, changes = page.rev, page.changes
        else:
            page = sync.snapshot(reader, "u") if read == "snapshot" else sync.snapshot_page(reader, "u", 0, 8192)
            rev, changes = page["rev"], page["changes"]

        assert deleted is not None and deleted > initial
        assert changes == [{"type": "like", "key": "sc:1", "value": like, "rev": initial}]
        assert rev == initial
        assert not reader.in_transaction
        followup = sync.pull(reader, "u", rev)
        assert followup.changes == [{"type": "like", "key": "sc:1", "value": None, "rev": deleted}]
        assert sync.pull(reader, "u", followup.rev).changes == []


def test_read_failure_releases_only_its_own_transaction(con, monkeypatch):
    def fail(_con):
        raise sqlite3.OperationalError("read failed")

    monkeypatch.setattr(sync, "current_rev", fail)
    with pytest.raises(sqlite3.OperationalError, match="read failed"):
        sync.pull(con, "u", 0)
    assert not con.in_transaction
    with tx(con):
        with pytest.raises(sqlite3.OperationalError, match="read failed"):
            sync.snapshot(con, "u")
        assert con.in_transaction
