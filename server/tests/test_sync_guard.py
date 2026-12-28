"""Защита лайков: восстановление из копии базы и отказ применять массовое удаление в `sync.push`."""
import json
import logging
import sqlite3

import pytest
from fastapi.testclient import TestClient

from sonar import sync
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import connect, kv_get, now_ms
from sonar.web import create_app

UID = "u_1"
PC = {"id": "pc-1", "name": "Windows 10 (Folzy)", "platform": "windows"}


def add_user(con, uid=UID, n=1):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, n, uid, uid, uid, now_ms()))


def like_value(i):
    return {"kind": "track", "added_at": 1, "track": {"ref": f"sc:{i}", "title": f"t{i}"}}


def op(op_id, key, value, kind="like", ts=1):
    return sync.Op(op_id, kind, key, value, ts)


def add_likes(con, n, uid=UID):
    sync.push(con, uid, [op(f"add:{uid}:{i}", f"sc:{i}", like_value(i)) for i in range(n)])


def deletes(a, b, tag):
    return [op(f"{tag}:{i}", f"sc:{i}", None) for i in range(a, b)]


def live_likes(con, uid=UID):
    return {r["key"] for r in con.execute("SELECT key FROM sync_rows WHERE user_id = ? AND type = 'like'"
                                          " AND value_json IS NOT NULL", (uid,))}


def row(con, key, uid=UID):
    return con.execute("SELECT value_json, rev FROM sync_rows WHERE user_id = ? AND type = 'like' AND key = ?",
                       (uid, key)).fetchone()


@pytest.fixture
def user(con):
    add_user(con)
    return con


# ---- restore_likes ----

@pytest.fixture
def backup(con):
    """Копия базы: 10 лайков + настройка; в живой базе 7 из них снято, 3 живы."""
    add_user(con)
    add_likes(con, 10)
    sync.push(con, UID, [op("s", "theme", "dark", kind="setting")])
    src = connect(":memory:")
    for r in con.execute("SELECT * FROM users"):
        src.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                    (r["id"], r["number"], r["login"], r["username"], r["display_name"], r["created_at"]))
    for r in con.execute("SELECT * FROM sync_rows"):
        src.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,?,?)",
                    tuple(r))
    sync.push(con, UID, deletes(0, 7, "del"))
    yield src
    src.close()


def snapshot_rows(con):
    return [tuple(r) for r in con.execute("SELECT * FROM sync_rows ORDER BY user_id, type, key")]


def test_restore_dry_run_counts_and_writes_nothing(con, backup):
    before, rev = snapshot_rows(con), sync.current_rev(con)
    got = sync.restore_likes(con, UID, backup, apply=False)
    assert got == {"backup": 10, "live_now": 3, "restore": 7, "keep": 3}
    assert snapshot_rows(con) == before and sync.current_rev(con) == rev


def test_restore_apply_returns_tombstones_with_new_rev_and_keeps_live(con, backup):
    rev0 = sync.current_rev(con)
    live_before = {k: row(con, k) for k in ("sc:7", "sc:8", "sc:9")}
    got = sync.restore_likes(con, UID, backup, apply=True)
    assert got == {"backup": 10, "live_now": 3, "restore": 7, "keep": 3}
    assert live_likes(con) == {f"sc:{i}" for i in range(10)}
    for i in range(7):
        r = row(con, f"sc:{i}")
        assert json.loads(r["value_json"]) == like_value(i) and r["rev"] > rev0
    for k, was in live_before.items():
        assert tuple(row(con, k)) == tuple(was)          # живые не тронуты
    assert con.execute("SELECT value_json FROM sync_rows WHERE type = 'setting'").fetchone()[0] == '"dark"'
    # клиент получает восстановленное обычным pull
    pulled = sync.pull(con, UID, rev0)
    assert sorted(c["key"] for c in pulled.changes) == [f"sc:{i}" for i in range(7)]
    assert all(c["value"] is not None for c in pulled.changes)
    again = sync.restore_likes(con, UID, backup, apply=True)
    assert again["restore"] == 0 and again["keep"] == 10 and again["live_now"] == 10


def test_restore_unknown_user_is_value_error(con, backup):
    add_user(con, "u_2", 2)
    with pytest.raises(ValueError, match="в бэкапе нет лайков этого пользователя"):
        sync.restore_likes(con, "u_2", backup, apply=True)


# ---- защита push ----

def test_mass_delete_is_blocked_but_confirmed_and_rev_bumped(user, caplog):
    con = user
    add_likes(con, 100)
    revs = {k: row(con, k)["rev"] for k in (f"sc:{i}" for i in range(100))}
    ops = deletes(0, 60, "d") + [op("new", "sc:500", like_value(500)), op("pl", "p1", {"name": "x"}, kind="playlist")]
    with caplog.at_level(logging.WARNING, logger="sonar.sync"):
        rev, applied = sync.push(con, UID, ops)
    assert applied == [o.op_id for o in ops]
    assert live_likes(con) == {f"sc:{i}" for i in range(100)} | {"sc:500"}      # лайки живы, добавление применено
    assert all(row(con, f"sc:{i}")["rev"] > revs[f"sc:{i}"] for i in range(60))
    assert json.loads(row(con, "sc:0")["value_json"]) == like_value(0)
    assert row(con, "p1") is None and con.execute("SELECT 1 FROM sync_rows WHERE type = 'playlist'").fetchone()
    assert any("60" in r.getMessage() and UID in r.getMessage() for r in caplog.records)
    # клиент забирает лайки обратно обычным pull
    assert len(sync.pull(con, UID, rev - 61).changes) >= 60
    # подтверждённые op_id повтором не применяются
    sync.push(con, UID, ops[:60])
    assert len(live_likes(con)) == 101


def test_small_delete_is_applied(user):
    con = user
    add_likes(con, 100)
    sync.push(con, UID, deletes(0, 3, "d"))
    assert live_likes(con) == {f"sc:{i}" for i in range(3, 100)}
    assert row(con, "sc:0")["value_json"] is None


def test_deletes_over_min_but_small_share_are_applied(user):
    con = user
    add_likes(con, 300)
    sync.push(con, UID, deletes(0, 55, "d"))      # 55 > 50, но 55 < 20% от 300
    assert len(live_likes(con)) == 245


def test_window_sums_up_deletes_from_several_pushes(user):
    con = user
    add_likes(con, 100)
    sync.push(con, UID, deletes(0, 45, "a"))
    assert len(live_likes(con)) == 55
    assert json.loads(kv_get(con, f"massdel:{UID}"))[0][1] == 45
    sync.push(con, UID, deletes(45, 90, "b"))     # 45 + 45 = 90 > 50 и > 20% — блок
    assert len(live_likes(con)) == 55
    assert json.loads(kv_get(con, f"massdel:{UID}"))[0][1] == 45   # заблокированные в счёт окна не идут


def test_old_window_entries_are_forgotten(user, monkeypatch):
    con = user
    add_likes(con, 100)
    sync.push(con, UID, deletes(0, 45, "a"))
    stale = now_ms() + sync.MASS_DELETE_WINDOW_MS + 1
    monkeypatch.setattr(sync, "now_ms", lambda: stale)
    sync.push(con, UID, deletes(45, 90, "b"))
    assert len(live_likes(con)) == 10


def test_allow_mass_delete_bypasses_guard(user):
    con = user
    add_likes(con, 100)
    sync.push(con, UID, deletes(0, 60, "d"), allow_mass_delete=True)
    assert live_likes(con) == {f"sc:{i}" for i in range(60, 100)}


def test_other_user_not_affected(con):
    add_user(con)
    add_user(con, "u_2", 2)
    add_likes(con, 100)
    add_likes(con, 100, "u_2")
    sync.push(con, UID, deletes(0, 60, "d"))
    assert len(live_likes(con, "u_2")) == 100
    sync.push(con, "u_2", deletes(0, 3, "d"), )
    assert len(live_likes(con, "u_2")) == 97


# ---- через API ----

@pytest.fixture
def client(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def body_op(op_id, key, value):
    return {"op_id": op_id, "type": "like", "key": key, "value": value, "client_ts": 1}


def test_api_flag_allow_mass_delete(client, con):
    token = client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}
                        ).json()["session"]
    hd = {"Authorization": f"Bearer {token}"}
    likes = [body_op(f"a{i}", f"sc:{i}", like_value(i)) for i in range(100)]
    client.post("/api/sync/push", headers=hd, json={"ops": likes})

    def count():
        return sum(c["type"] == "like" for c in client.get("/api/sync/snapshot", headers=hd).json()["changes"])

    assert count() == 100
    r = client.post("/api/sync/push", headers=hd,
                    json={"ops": [body_op(f"d{i}", f"sc:{i}", None) for i in range(60)]}).json()
    assert len(r["applied"]) == 60 and count() == 100          # без флага — заблокировано
    # не строго true — не обход
    client.post("/api/sync/push", headers=hd, json={"allow_mass_delete": "true",
                                                    "ops": [body_op(f"e{i}", f"sc:{i}", None) for i in range(60)]})
    assert count() == 100
    client.post("/api/sync/push", headers=hd, json={"allow_mass_delete": True,
                                                    "ops": [body_op(f"f{i}", f"sc:{i}", None) for i in range(60)]})
    assert count() == 40


# ---- восстановление всей базы ----

def test_changes_after_database_restore_reach_devices_that_were_ahead(user, tmp_path, monkeypatch):
    con = user
    add_likes(con, 3)
    path = tmp_path / "copy.db"
    with sqlite3.connect(path) as copy:
        con.backup(copy)
    copy.close()
    # после копии телефон успел забрать ещё 40 правок — его курсор впереди восстановленной базы
    sync.push(con, UID, [op(f"later:{i}", f"sc:{i}", like_value(i)) for i in range(100, 140)])
    cursor = sync.pull(con, UID, 0).rev

    restore_time = now_ms() + 60_000        # базу вернули через минуту после последней правки
    monkeypatch.setattr(sync, "now_ms", lambda: restore_time)
    restored = connect(path)
    try:
        sync.push(restored, UID, [op("after", "sc:500", like_value(500))])
        assert [c["key"] for c in sync.pull(restored, UID, cursor).changes] == ["sc:500"]
    finally:
        restored.close()


def test_rev_grows_even_when_clock_goes_back(user, monkeypatch):
    con = user
    now = now_ms()
    monkeypatch.setattr(sync, "now_ms", lambda: now)
    first = sync.next_rev(con)
    monkeypatch.setattr(sync, "now_ms", lambda: now - 60_000)
    assert sync.next_rev(con) == first + 1
