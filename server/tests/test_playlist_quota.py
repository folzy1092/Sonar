"""SVC-02, Q1/Q3/Q6/Q9. Лимит обычного списка включается только внутри этих тестов."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Barrier
import json
import os
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import db, playlist_quota, sessions, subs, sync
from sonar.config import Settings
from sonar.web import create_app


def item(key, position, pid="p", *, op_id=None, added_at=1):
    return {"op_id": op_id or "add-" + key, "type": "playlist_item", "key": key, "client_ts": 1,
            "value": {"playlist_id": pid, "ref": "sc:1", "position": position, "added_at": added_at}}


def seed(con, count, pid="p"):
    with db.tx(con):
        sync.put(con, "u", "playlist", pid, {"name": "List"}, 1)
        for pos in range(1, count + 1):
            key = f"{pid}-{pos}"
            sync.put(con, "u", "playlist_item", key, item(key, pos, pid)["value"], 1)


def device(con, directory, device_id):
    client = TestClient(create_app(con, Settings(data_dir=directory)), base_url="http://testserver")
    token = sessions.create(con, "u", sessions.DeviceInfo(device_id, device_id, "windows"))
    client.headers["Authorization"] = f"Bearer {token}"
    return client


def push(client, *ops):
    r = client.post("/api/sync/push", json={"ops": list(ops)})
    assert r.is_success, r.text
    return r.json()


@pytest.fixture
def library(tmp_path):
    with closing(db.connect(tmp_path / "library.db")) as con:
        con.execute("INSERT INTO users (id,number,login,username,display_name,created_at)"
                    " VALUES ('u',1,'listener','listener','Listener',1)")
        yield con


@pytest.mark.parametrize("enabled", [False, True])
def test_two_devices_at_499_preserve_pending_item_and_independent_settings(library, tmp_path, monkeypatch, enabled):
    monkeypatch.setattr(playlist_quota, "ENABLED", enabled)
    seed(library, 499)
    start = Barrier(2, timeout=10)
    with closing(db.connect(tmp_path / "library.db")) as other:
        clients = [device(c, tmp_path, f"device-{i}") for i, c in enumerate((library, other))]

        def submit(i):
            setting = {"type": "setting", "key": f"theme-{i}", "op_id": f"s{i}", "client_ts": 1, "value": "light"}
            start.wait()
            return push(clients[i], item(f"new-{i}", 500), setting)

        with ThreadPoolExecutor(2) as pool:
            results = list(pool.map(submit, range(2)))
        assert all(f"s{i}" in result["applied"] for i, result in enumerate(results))
        winners = [i for i, result in enumerate(results) if f"add-new-{i}" in result["applied"]]
        assert len(winners) == (1 if enabled else 2)
        rows = clients[0].get("/api/sync/snapshot").json()["changes"]
        assert sum(c["type"] == "playlist_item" for c in rows) == (500 if enabled else 501)
        if not enabled:
            assert all(set(result) == {"rev", "applied"} for result in results)
            return
        winner, = winners
        loser = 1 - winner
        rejected = results[loser]["rejected"]
        assert rejected == [{"op_id": f"add-new-{loser}", "code": "playlist_capacity", "playlist_id": "p",
                             "key": f"new-{loser}", "limit": 500}]
        again = push(clients[winner], item(f"new-{winner}", 500))
        assert again["applied"] == [f"add-new-{winner}"] and "rejected" not in again
        pending = item(f"new-{loser}", 500)
        assert push(clients[loser], pending)["rejected"] == rejected
        # Место освобождается в этой же пачке. Добавление намеренно стоит раньше удаления.
        removed = dict(item("p-1", 1), value=None, op_id="remove")
        assert push(clients[loser], pending, removed)["applied"] == [pending["op_id"], "remove"]
        keys = [c["key"] for c in clients[0].get("/api/sync/snapshot").json()["changes"]
                if c["type"] == "playlist_item"]
        assert len(keys) == 500 and "p-1" not in keys and {"new-0", "new-1"} <= set(keys)


@pytest.mark.parametrize("count", [0, 1, 499, 500, 501, 2000])
def test_free_access_uses_saved_entry_order_before_filtering(library, monkeypatch, count):
    seed(library, count)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    access = playlist_quota.access(library, "u", "p")
    assert access.playable_ids == tuple(f"p-{i}" for i in range(1, min(count, 500) + 1))
    assert access.remaining == max(0, 500 - count)
    assert len(access.ordered_ids) == count


def test_expiry_renewal_and_rollback_keep_ids_and_recheck_capacity(library, tmp_path, monkeypatch):
    seed(library, 1999)
    client = device(library, tmp_path, "pc")
    start = 1_900_000_000_000
    clock = start
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=start)

    def access():
        return playlist_quota.access(library, "u", "p")

    assert access().remaining == 1
    assert push(client, item("last", 2000))["applied"] == ["add-last"]
    assert push(client, item("extra", 2001))["rejected"][0]["limit"] == 2000
    initial = access()
    assert len(initial.playable_ids) == 2000
    before = client.get("/api/sync/snapshot").json()
    clock = start + subs.DAY_MS
    assert client.get("/api/me").json()["subscription"]["deep"] is False
    expired = access()
    assert expired.playable_ids == initial.ordered_ids[:500] and expired.remaining == 0
    assert expired.ordered_ids == initial.ordered_ids and expired.revision == initial.revision
    assert push(client, item("extra", 0))["rejected"][0]["limit"] == 500
    monkeypatch.setattr(playlist_quota, "ENABLED", False)
    assert access().playable_ids == initial.ordered_ids
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    assert access() == expired
    subs.grant(library, "u", "ping", 1, now=clock)
    assert client.get("/api/me").json()["subscription"]["deep"] is True
    assert access() == initial
    assert client.get("/api/sync/snapshot").json() == before


def test_reorder_delete_and_same_ref_in_other_contexts(library, tmp_path, monkeypatch):
    seed(library, 503)
    seed(library, 7, "other")
    sync.put(library, "u", "like", "sc:1", {"kind": "track"}, 1)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)

    def access(pid="p"):
        return playlist_quota.access(library, "u", pid)

    initial = access()
    assert push(client, item("new", -1))["rejected"]
    assert access() == initial
    # Перемещение существующего вхождения, обновление метаданных и одинаковые позиции.
    assert push(client, item("p-501", 0, op_id="move"))["applied"] == ["move"]
    assert access().playable_ids == ("p-501", *initial.playable_ids[:499])
    push(client, item("p-499", 1, added_at=0, op_id="update"))
    assert access().playable_ids[:3] == ("p-501", "p-499", "p-1")
    prior = access().playable_ids
    push(client, dict(item("p-503", 503), value=None, op_id="delete-locked"))
    assert access().playable_ids == prior
    push(client, dict(item("p-236", 236), value=None, op_id="delete-open"))
    assert access().playable_ids[-1] == "p-500" and access().remaining == 0
    assert access("other").playable_ids[-1] == "other-7"
    assert library.execute("SELECT value_json FROM sync_rows WHERE type='like' AND key='sc:1'").fetchone()[0]


@pytest.mark.parametrize("scope", ["owner", "member", "smart", "folder", "external", "room", "unknown", "dev"])
def test_other_scopes_do_not_inherit_personal_limit(library, tmp_path, monkeypatch, scope):
    seed(library, 500)
    if scope in ("owner", "member"):
        library.execute("INSERT INTO playlist_collab VALUES ('p','u',?,1)", (scope,))
    elif scope == "dev":
        library.execute("UPDATE users SET dev=1 WHERE id='u'")
    else:
        meta = None if scope == "unknown" else {"name": "Other", "kind": scope}
        sync.put(library, "u", "playlist", "p", meta, 2)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    assert push(client, item("new", 0))["applied"] == ["add-new"]
    access = playlist_quota.access(library, "u", "p")
    assert access.limit is None and len(access.playable_ids) == 501


def test_legacy_deep_list_is_not_truncated(library, tmp_path, monkeypatch):
    seed(library, 5001)
    client = device(library, tmp_path, "pc")
    subs.grant(library, "u", "ping", 1)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    old = playlist_quota.access(library, "u", "p")
    assert len(old.playable_ids) == 5001 and old.remaining == 0
    assert push(client, item("extra", 5002))["rejected"][0]["limit"] == 2000
    assert len(client.get("/api/sync/snapshot").json()["changes"]) == 5002


def test_free_capacity_default_is_off_and_client_cannot_request_it(library, tmp_path):
    assert playlist_quota.ENABLED is False
    seed(library, 500)
    client = device(library, tmp_path, "pc")
    body = {"ops": [item("late", -1)], "playlist_limits": True}
    r = client.post("/api/sync/push", json=body)
    assert r.is_success and r.json()["applied"] == ["add-late"]
    assert set(r.json()) == {"rev", "applied"}
    assert playlist_quota.access(library, "u", "p").playable_ids[0] == "late"


def test_insert_at_start_and_reindex_by_position_added_at_and_id(library, tmp_path, monkeypatch):
    seed(library, 499)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    assert push(client, item("new", -1))["applied"] == ["add-new"]
    assert playlist_quota.access(library, "u", "p").playable_ids == (
        "new", *(f"p-{i}" for i in range(1, 500)))
    # Равные дробные позиции упорядочиваются по времени и ID, без привязки к порядку push.
    edits = [item("p-499", -1.5, op_id="move-b"), item("p-498", -1.5, op_id="move-a"),
             item("p-497", -1.5, op_id="move-c", added_at=0)]
    assert push(client, *edits)["applied"] == [o["op_id"] for o in edits]
    assert playlist_quota.access(library, "u", "p").playable_ids[:4] == ("p-497", "p-498", "p-499", "new")
    # Удаление и восстановление в одной пачке не создаёт дополнительного места.
    deleted = dict(item("new", -1), value=None, op_id="remove")
    restored = item("new", -1, op_id="undo")
    result = push(client, deleted, restored, item("extra", -10))
    assert result["applied"] == ["remove", "undo"] and result["rejected"][0]["op_id"] == "add-extra"


def test_rejected_move_does_not_free_an_extra_slot_at_source(library, tmp_path, monkeypatch):
    seed(library, 500)
    seed(library, 500, "dest")
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    before = client.get("/api/sync/snapshot").json()
    result = push(client, item("p-1", 501, "dest", op_id="move"), item("new", 0))
    assert not result["applied"]
    assert [e["playlist_id"] for e in result["rejected"]] == ["dest", "p"]
    assert client.get("/api/sync/snapshot").json() == before


def test_personal_import_uses_remaining_capacity_without_changing_other_collections(library, tmp_path, monkeypatch):
    seed(library, 499)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    meta = {"op_id": "import", "key": "p", "type": "playlist", "client_ts": 2,
            "value": {"name": "Imported", "source_ref": "scpl:1", "hidden": False}}
    like = {"op_id": "like", "key": "sc:1", "type": "like", "client_ts": 2, "value": {"kind": "track"}}
    result = push(client, meta, item("a", 500), item("b", 501), like)
    assert result["applied"] == ["import", "add-a", "like"]
    assert [e["key"] for e in result["rejected"]] == ["b"]
    assert playlist_quota.access(library, "u", "p").remaining == 0


@pytest.mark.parametrize("extra_index", [0, 1, 2])
def test_full_lists_can_exchange_entries_despite_unrelated_addition(library, tmp_path, monkeypatch, extra_index):
    """Q9. Встречные переносы не требуют свободного места. Новая запись требует."""
    seed(library, 500)
    seed(library, 500, "dest")
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    ops = [item("p-1", 500, "dest", op_id="out"), item("dest-500", 1, "p", op_id="in")]
    ops.insert(extra_index, item("extra", 0))
    result = push(client, *ops)
    assert result["applied"] == ["out", "in"]
    assert [e["key"] for e in result["rejected"]] == ["extra"]
    assert push(client, *ops) == result
    assert playlist_quota.access(library, "u", "p").playable_ids == (
        "dest-500", *(f"p-{i}" for i in range(2, 501)))
    assert playlist_quota.access(library, "u", "dest").playable_ids == (
        *(f"dest-{i}" for i in range(1, 500)), "p-1")


@pytest.mark.parametrize(("count", "removed"), [
    (2000, (1,)), (2000, (500,)), (2000, (501,)), (2000, (15, 499, 780)),
    (2000, tuple(range(1, 11))), (501, (40,)), (500, (40,)),
])
def test_t07_delete_after_expiry_and_restore_after_renewal(library, tmp_path, monkeypatch, count, removed):
    seed(library, count)
    client = device(library, tmp_path, "pc")
    clock = 1_900_000_000_000
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=clock)
    original = playlist_quota.access(library, "u", "p")
    clock += subs.DAY_MS
    deletes = [dict(item(f"p-{i}", i), value=None, op_id=f"delete-{i}") for i in removed]
    result = push(client, *deletes)
    assert result["applied"] == [op["op_id"] for op in deletes]
    assert push(client, *deletes) == result
    after = playlist_quota.access(library, "u", "p")
    expected = tuple(f"p-{i}" for i in range(1, count + 1) if i not in removed)
    assert after.ordered_ids == expected and after.playable_ids == expected[:500]
    assert after.remaining == max(0, 500 - len(expected))
    if not after.remaining:
        assert push(client, item("extra", 0))["rejected"][0]["limit"] == 500
        assert playlist_quota.access(library, "u", "p") == after

    subs.grant(library, "u", "ping", 1, now=clock)
    undo = [item(f"p-{i}", i, op_id=f"undo-{i}") for i in reversed(removed)]
    assert push(client, *undo)["applied"] == [op["op_id"] for op in undo]
    assert playlist_quota.access(library, "u", "p").ordered_ids == original.ordered_ids
    clock += subs.DAY_MS
    assert playlist_quota.access(library, "u", "p").playable_ids == original.ordered_ids[:500]


def test_t13_resume_push_after_reordering_on_another_device(library, tmp_path, monkeypatch):
    seed(library, 0)
    pc = device(library, tmp_path, "pc")
    phone = device(library, tmp_path, "phone")
    clock = 1_900_000_000_000
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=clock)
    for end in (500, 1000, 1500, 2000):
        batch = [item(f"p-{i}", i) for i in range(end - 499, end + 1)]
        applied = push(pc, *batch)["applied"]
        assert applied == [op["op_id"] for op in batch]
        if end < 2000:
            # Клиент не получил ответ. Другой уже успел изменить последнюю строку.
            move = item(f"p-{end}", -end, op_id=f"move-{end}")
            revision = push(phone, move)["rev"]
            assert push(pc, *batch) == {"rev": revision, "applied": applied}
    clock += subs.DAY_MS
    access = playlist_quota.access(library, "u", "p")
    moved = (1500, 1000, 500)
    expected = ("p-1500", "p-1000", "p-500", *(f"p-{i}" for i in range(1, 2001) if i not in moved))
    assert access.ordered_ids == expected and access.playable_ids == expected[:500]
    assert pc.get("/api/sync/snapshot").json() == phone.get("/api/sync/snapshot").json()


def test_t18_clients_reconnect_at_free_boundary(library, tmp_path, monkeypatch):
    """Три новые сессии видят один порядок после T13, включая второй экземпляр на №501."""
    clock = 1_900_000_000_000
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=clock)
    pc, phone, tablet = [device(library, tmp_path, side) for side in ("pc", "ios", "android")]
    with db.tx(library):
        sync.put(library, "u", "playlist", "pl_1", {"name": "Set", "hidden": False, "created_at": 1, "updated_at": 1}, 1)

    def row(n, position, ts=1):
        ref = f"sc:{1 if n == 498 else n}"
        # Штатные ключи PlaylistOrder, у второго вхождения собственный суффикс.
        h = 0xcbf29ce484222325
        for byte in f"pl_1|{ref}".encode():
            h = ((h ^ byte) * 0x100000001b3) & 0xffffffffffffffff
        key = f"pi_{h:x}" + ("_r2" if n == 498 else "")
        op = item(key, position, "pl_1", op_id=f"{ts}-{n}")
        op["client_ts"] = ts
        op["value"].update(ref=ref, track={"ref": ref, "artist": "A", "title": ref, "duration_ms": 60000,
                                          "available": True, "explicit": False, "artists": []})
        return op

    for end in (500, 1000, 1500, 2000):
        batch = [row(n, n) for n in range(end - 499, end + 1)]
        received = push(pc, *batch)
        assert received["applied"] == [op["op_id"] for op in batch]
        if end < 2000:
            move = push(phone if end != 1000 else tablet, row(end, -end, 2))
            assert push(pc, *batch) == {"rev": move["rev"], "applied": received["applied"]}
    clock += subs.DAY_MS
    before = playlist_quota.access(library, "u", "pl_1")
    assert len(before.ordered_ids) == 2000 and before.playable_ids == before.ordered_ids[:500]
    assert before.ordered_ids[500] == before.ordered_ids[3] + "_r2"
    output = os.getenv("SONAR_Q18_DIR")
    clients = [device(library, tmp_path, side) for side in ("pc", "ios", "android")]
    cursor = 0
    for phase in ("before", "after"):
        if phase == "after":
            assert push(clients[1], dict(row(1, 1, 3), value=None))["applied"] == ["3-1"]
        access = playlist_quota.access(library, "u", "pl_1")
        if phase == "after":
            assert access.ordered_ids == before.ordered_ids[:3] + before.ordered_ids[4:]
            assert access.playable_ids[-1] == before.ordered_ids[500]
        replies = [c.get("/api/sync/pull", params={"since": cursor}).json() for c in clients]
        assert replies[0] == replies[1] == replies[2] and not replies[0].get("more")
        cursor = replies[0]["rev"]
        if output:
            for name, data in (("rows", replies[0]["changes"]), ("ids", access.ordered_ids)):
                (Path(output) / f"{phase}-{name}.json").write_text(json.dumps(data), encoding="utf-8")


def test_t07_undo_ten_deletions_in_same_free_batch(library, tmp_path, monkeypatch):
    seed(library, 2000)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    original = playlist_quota.access(library, "u", "p")
    deletes = [dict(item(f"p-{i}", i), value=None, op_id=f"delete-{i}") for i in range(1, 11)]
    undo = [item(f"p-{i}", i, op_id=f"undo-{i}") for i in range(10, 0, -1)]
    result = push(client, *deletes, item("extra", 0), *undo)
    assert result["applied"] == [op["op_id"] for op in deletes + undo]
    assert [e["key"] for e in result["rejected"]] == ["extra"]
    restored = playlist_quota.access(library, "u", "p")
    assert restored.ordered_ids == original.ordered_ids
    assert restored.playable_ids == original.playable_ids and restored.remaining == 0


@pytest.mark.parametrize("length", [2, 3])
@pytest.mark.parametrize("extra_index", [0, 1, -1])
def test_full_lists_keep_cycle_when_another_transfer_exceeds_limit(
        library, tmp_path, monkeypatch, length, extra_index):
    ids = ("a", "b", "c")[:length]
    for pid in ids:
        seed(library, 500, pid)
    seed(library, 1, "other")
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    ops = [item(f"{pid}-1", 1, ids[(i + 1) % length]) for i, pid in enumerate(ids)]
    moves = [op["op_id"] for op in ops]
    ops.insert(length if extra_index == -1 else extra_index, item("other-1", 0, "a"))
    result = push(client, *ops)
    assert result["applied"] == moves
    assert [e["key"] for e in result["rejected"]] == ["other-1"]
    assert push(client, *ops) == result
    assert playlist_quota.access(library, "u", "other").ordered_ids == ("other-1",)
    for i, pid in enumerate(ids):
        assert playlist_quota.access(library, "u", pid).ordered_ids == (
            f"{ids[i - 1]}-1", *(f"{pid}-{j}" for j in range(2, 501)))


@pytest.mark.parametrize("size", [500, 501])
@pytest.mark.parametrize("same_batch", [False, True])
def test_late_reorder_keeps_free_slot_and_undo(library, tmp_path, monkeypatch, size, same_batch):
    seed(library, size)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    pc = device(library, tmp_path, "pc")
    phone = device(library, tmp_path, "phone")
    delete = dict(item("p-1", 1, op_id="remove"), value=None)
    move = dict(item("p-1", 77, op_id="move"), move_only=True)
    if not same_batch:
        push(phone, delete)
    ops = ([delete] if same_batch else []) + [move, item("extra", 0)]
    reply = push(pc, *ops)
    assert "move" in reply["applied"]
    assert push(pc, *ops)["rev"] == reply["rev"]
    remaining = playlist_quota.access(library, "u", "p").ordered_ids
    assert "p-1" not in remaining and len(remaining) == 500
    if size == 500:
        assert remaining[0] == "extra" and "rejected" not in reply
    else:
        assert [row["key"] for row in reply["rejected"]] == ["extra"]
        assert push(phone, item("p-1", 1, op_id="undo"))["applied"] == ["undo"]
        restored = playlist_quota.access(library, "u", "p").ordered_ids
        assert restored[0] == "p-1" and len(restored) == size


def test_t07_undo_after_expiry_in_another_request(library, tmp_path, monkeypatch):
    seed(library, 2000)
    seed(library, 500, "other")
    pc = device(library, tmp_path, "pc")
    phone = device(library, tmp_path, "phone")
    clock = 1_900_000_000_000
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=clock)
    original = playlist_quota.access(library, "u", "p").ordered_ids
    clock += subs.DAY_MS
    deletes = [dict(item(f"p-{i}", i), value=None, op_id=f"del-{i}") for i in range(1, 11)]
    push(pc, *deletes)
    assert playlist_quota.access(library, "u", "p").playable_ids == original[10:510]
    undo = [item(f"p-{i}", i, op_id=f"undo-{i}") for i in range(10, 0, -1)]
    for field, value in (("playlist_id", "other"), ("ref", "sc:2"), ("position", 0), ("added_at", 2)):
        changed = dict(undo[0], value={**undo[0]["value"], field: value})
        assert push(phone, changed)["rejected"][0]["key"] == "p-10"
    result = push(phone, item("extra", 0), *undo)
    assert result["applied"] == [op["op_id"] for op in undo]
    assert [e["key"] for e in result["rejected"]] == ["extra"]
    assert push(phone, *undo)["rev"] == result["rev"]
    restored = playlist_quota.access(library, "u", "p")
    assert restored.ordered_ids == original and restored.playable_ids == original[:500]
    assert pc.get("/api/sync/snapshot").json() == phone.get("/api/sync/snapshot").json()


@pytest.mark.parametrize("reset", ["replace", "user", "expired", "repeat", "rollback"])
def test_undo_receipt_lifetime(library, tmp_path, monkeypatch, reset):
    seed(library, 502)
    client = device(library, tmp_path, "pc")
    delete = dict(item("p-1", 1), value=None, op_id="delete")
    push(client, dict(delete, key="p-2", op_id="off"))
    assert not library.execute("SELECT 1 FROM sqlite_master WHERE name='playlist_undo'").fetchone()
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    push(client, delete)
    receipt = "SELECT fingerprint,size,at FROM playlist_undo"
    digest, size, at = library.execute(receipt).fetchone()
    assert len(digest) == 32 and size == 501
    undo = item("p-1", 1.0, op_id="restore")
    if reset == "replace":
        assert client.post("/api/sync/replace", json={"ops": []}).is_success
    elif reset == "user":
        library.execute("DELETE FROM users WHERE id='u'")
    elif reset == "expired":
        monkeypatch.setattr(playlist_quota, "now_ms", lambda: at + sync.OPS_TTL_MS + 1)
        assert push(client, undo)["rejected"]
    elif reset == "repeat":
        push(client, dict(delete, op_id="again"))
        assert tuple(library.execute(receipt).fetchone()) == (digest, size, at)
        assert push(client, undo)["applied"] == ["restore"]
    else:
        monkeypatch.setattr(playlist_quota, "ENABLED", False)
        push(client, dict(undo, op_id="off-restore"), dict(delete, op_id="off-remove"))
        monkeypatch.setattr(playlist_quota, "ENABLED", True)
        assert push(client, undo)["rejected"]
    assert not library.execute(receipt).fetchall()


def test_undo_never_grows_past_previous_size(library, tmp_path, monkeypatch):
    seed(library, 501)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    push(client, *(dict(item(f"p-{i}", i), value=None) for i in (1, 2)))
    assert push(client, item("new", 1))["applied"]
    result = push(client, *(item(f"p-{i}", i, op_id=f"undo-{i}") for i in (1, 2)))
    assert len(result["applied"]) == len(result["rejected"]) == 1
    assert len(playlist_quota.access(library, "u", "p").ordered_ids) == 501


def test_undo_retry_after_transaction_rollback(library, tmp_path, monkeypatch):
    seed(library, 501)
    client = device(library, tmp_path, "pc")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    push(client, dict(item("p-1", 1), value=None, op_id="delete"))
    undo = item("p-1", 1, op_id="undo")
    with pytest.raises(RuntimeError, match="rollback"):
        with db.tx(library):
            assert push(client, undo)["applied"] == ["undo"]
            raise RuntimeError("rollback")
    assert len(playlist_quota.access(library, "u", "p").ordered_ids) == 500
    assert push(client, undo)["applied"] == ["undo"]
    assert len(playlist_quota.access(library, "u", "p").ordered_ids) == 501


@pytest.mark.parametrize("count,competing", [(502, False), (501, False), (501, True)])
@pytest.mark.parametrize("order", [(1, 2), (2, 1)])
def test_separate_deletes_share_only_their_playlist_ceiling(
        library, tmp_path, monkeypatch, count, competing, order):
    seed(library, count)
    seed(library, 500, "other")
    pc = device(library, tmp_path, "pc")
    phone = device(library, tmp_path, "phone")
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    for i in (1, 2):
        push(pc, dict(item(f"p-{i}", i), value=None, op_id=f"del-{i}"))
    push(phone, dict(item("other-1", 1, "other"), value=None, op_id="other-del"))
    push(phone, item("replacement", 1, "other"))
    assert push(phone, item("other-1", 1, "other", op_id="other-undo"))["rejected"]
    if competing:
        assert push(phone, item("new", 1))["applied"]
    for index, i in enumerate(order):
        op = item(f"p-{i}", i, op_id=f"undo-{i}")
        result = push(pc, op)
        if competing and index == 1:
            assert result["rejected"][0]["key"] == op["key"]
        else:
            assert result["applied"] == [op["op_id"]]
    ids = playlist_quota.access(library, "u", "p").ordered_ids
    assert len(ids) == count
    if competing:
        assert "new" in ids and f"p-{order[1]}" not in ids
    else:
        assert ids == tuple(f"p-{i}" for i in range(1, count + 1))


@pytest.mark.parametrize("count", [501, 2000])
def test_expiry_between_delete_and_undo(library, tmp_path, monkeypatch, count):
    seed(library, count)
    pc, phone = device(library, tmp_path, "pc"), device(library, tmp_path, "phone")
    clock = 1_900_000_000_000
    monkeypatch.setattr(subs, "now_ms", lambda: clock)
    monkeypatch.setattr(playlist_quota, "ENABLED", True)
    subs.grant(library, "u", "ping", 1, now=clock)
    initial = playlist_quota.access(library, "u", "p")
    assert initial.limit == 2000
    assert push(pc, dict(item("p-499", 499), value=None, op_id="delete"))["applied"] == ["delete"]
    clock += subs.DAY_MS
    assert push(phone, item("extra", 0))["rejected"][0]["limit"] == 500
    assert push(phone, item("p-499", 499, op_id="undo"))["applied"] == ["undo"]
    restored = playlist_quota.access(library, "u", "p")
    assert restored.ordered_ids == initial.ordered_ids
    assert restored.playable_ids == initial.ordered_ids[:500]
    assert restored.remaining == 0


@pytest.mark.parametrize("enabled", [False, True])
def test_android_set_copy_keeps_both_occurrences_across_retry_and_delete(library, tmp_path, monkeypatch, enabled):
    """G03. Ключи PlaylistOrder.itemId для pl_1 и двух ref, повтор с суффиксом второго вхождения."""
    monkeypatch.setattr(playlist_quota, "ENABLED", enabled)
    writer = device(library, tmp_path, "a")
    reader = device(library, tmp_path, "b")
    a, b = "pi_3b27cfa0e90d7434", "pi_3b27d2a0e90d794d"
    repeated = a + "_r2"
    header = dict(type="playlist", key="pl_1", op_id="list", value={"name": "Set"}, client_ts=1)
    rows = [item(key, place, "pl_1") for place, key in enumerate((a, b, repeated))]
    rows[1]["value"]["ref"] = "sc:2"
    for row in rows:
        ref = row["value"]["ref"]
        row["value"]["track"] = {"ref": ref, "title": ref, "artist": "A"}

    def snapshot():
        data = reader.get("/api/sync/snapshot").json()["changes"]
        return sorted((c["value"]["position"], c["key"], c["value"]["ref"])
                      for c in data if c["type"] == "playlist_item")

    expected = [(0, a, "sc:1"), (1, b, "sc:2"), (2, repeated, "sc:1")]
    for _ in range(2):
        assert push(writer, header, *rows)["applied"] == [header["op_id"], *(row["op_id"] for row in rows)]
        assert snapshot() == expected
        access = playlist_quota.access(library, "u", "pl_1")
        assert access.playable_ids == (a, b, repeated)
        assert access.remaining == (497 if enabled else None)
    assert push(writer, dict(rows[0], value=None, op_id="remove"))["applied"] == ["remove"]
    assert snapshot() == expected[1:]
    assert playlist_quota.access(library, "u", "pl_1").playable_ids == (b, repeated)
