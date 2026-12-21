"""Тестовый режим Q. В публичный push эта политика не передаётся."""
import json
from pathlib import Path

import pytest

from sonar import sync
from sonar.collection_policy import CollectionPolicy, Trial
from test_sync_guard import UID, add_user, like_value


def test_shared_vectors():
    data = json.loads((Path(__file__).parents[2] / "shared/playlist-access-v1.json").read_text())
    assert data["version"] == CollectionPolicy.version
    for v in data["cases"]:
        policy = CollectionPolicy(v["tier"])
        ids = [str(i) for i in range(1, v["size"] + 1) if i not in v.get("remove", [])]
        assert policy.space(len(ids)) == v["space"]
        allowed = policy.playable(ids)
        assert allowed == set(ids[:v["playable"]])
        if "promoted" in v:
            assert sorted(int(i) for i in allowed if int(i) > 500) == v["promoted"]


def item(i, pid="pl"):
    return sync.Op(f"add-{pid}-{i}", "playlist_item", f"{pid}-{i}",
                   {"playlist_id": pid, "position": i, "ref": f"sc:{i}"}, 1)


def seeded(con, size):
    add_user(con)
    sync.push(con, UID, [sync.Op("header", "playlist", "pl", {"name": "Микс"}, 1)])
    for start in range(0, size, 500):
        sync.push(con, UID, [item(i) for i in range(start, min(size, start + 500))])


@pytest.mark.parametrize("mode,limit", [("free", 500), ("deep", 2000)])
def test_last_slot_retry_replace_and_unrelated_changes(con, mode, limit):
    seeded(con, limit - 1)
    trial = Trial(CollectionPolicy(mode))
    last = item(limit - 1)
    rev, accepted = sync.push(con, UID, [last], trial=trial)
    assert accepted == [last.op_id]
    assert sync.push(con, UID, [last], trial=trial) == (rev, accepted)
    other = item(limit)
    setting = sync.Op("theme", "setting", "theme", "light", 1)
    _, accepted = sync.push(con, UID, [other, setting], trial=trial)
    assert accepted == ["theme"]
    assert trial.rejected == {other.op_id: "playlist_item_limit"}
    remove = sync.Op("remove", "playlist_item", "pl-1", None, 2)
    _, accepted = sync.push(con, UID, [other, remove], trial=trial)
    assert accepted == [other.op_id, "remove"] and trial.rejected == {}
    assert sum(row["type"] == "playlist_item" for row in sync.snapshot(con, UID)["changes"]) == limit


def test_excess_group_is_not_truncated_and_rollback_keeps_originals(con):
    seeded(con, 473)
    trial = Trial(CollectionPolicy("free"))
    additions = [item(i) for i in range(473, 573)]
    assert sync.push(con, UID, additions, trial=trial)[1] == []
    assert len(trial.rejected) == 100
    assert len(sync.push(con, UID, additions[:27], trial=trial)[1]) == 27
    assert len(sync.push(con, UID, additions)[1]) == 100
    before = sync.snapshot(con, UID)
    assert not sync.push(con, UID, [item(600)], trial=trial)[1]
    assert sync.snapshot(con, UID) == before


def test_playlist_headers_and_track_likes_are_independent(con):
    seeded(con, 0)
    trial = Trial(CollectionPolicy("free"))
    headers = [sync.Op(f"list-{i}", "playlist", f"pl-{i}", {"name": "Микс"}, 1) for i in range(1, 6)]
    sync.push(con, UID, headers[:4], trial=trial)
    likes = [sync.Op(f"like-{i}", "like", f"sc:{i}", like_value(i), 1) for i in range(501)]
    sync.push(con, UID, likes[:500], trial=trial)
    album = sync.Op("album", "like", "ymalb:1", {"kind": "album"}, 1)
    _, accepted = sync.push(con, UID, [headers[-1], item(0, "pl-5"), likes[-1], album, item(0)], trial=trial)
    assert accepted == ["album", "add-pl-0"]
    assert trial.rejected == {"list-5": "playlist_limit", "add-pl-5-0": "playlist_limit", "like-500": "like_limit"}
    deep = Trial(CollectionPolicy("deep"))
    assert len(sync.push(con, UID, [headers[-1], likes[-1]], trial=deep)[1]) == 2


def test_two_devices_compete_for_last_slot(tmp_path):
    from concurrent.futures import ThreadPoolExecutor
    from threading import Barrier

    from sonar.db import connect

    path = tmp_path / "two-devices.db"
    first = connect(path)
    seeded(first, 499)
    second = connect(path)
    start = Barrier(2)

    def submit(db, number):
        trial = Trial(CollectionPolicy("free"))
        start.wait(timeout=5)
        _, applied = sync.push(db, UID, [item(number)], trial=trial)
        return applied, trial.rejected

    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(submit, [first, second], [500, 501]))
        assert sorted(len(ids) for ids, _ in results) == [0, 1]
        assert [reason for _, errors in results for reason in errors.values()] == ["playlist_item_limit"]
        assert sum(r["type"] == "playlist_item" for r in sync.snapshot(second, UID)["changes"]) == 500
    finally:
        first.close()
        second.close()
