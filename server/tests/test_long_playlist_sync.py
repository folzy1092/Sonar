"""Q9. Синтетическая медиатека с повторами пакетов и восстановлением со снимка."""
import json

import pytest

from sonar import sync
from sonar.api.sync import BODY_MAX


@pytest.mark.parametrize("size", [500, 2000, 5001])
def test_playlist_survives_partial_sync_and_replay(con, size):
    uid = "listener"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, banned)"
                " VALUES (?,1,'listener','listener','Listener',1,0)", (uid,))
    sync.push(con, uid, [sync.Op("header", "playlist", "pl", {"name": "Микс"}, 1)])
    expected = {}
    for start in range(0, size, sync.PUSH_MAX):
        batch = []
        for i in range(start, min(start + sync.PUSH_MAX, size)):
            key = f"item-{i}"
            ref = f"sc:{i + 1}"
            value = {"playlist_id": "pl", "position": i, "ref": ref, "added_at": i,
                     "track": {"ref": ref, "title": f"Трек {i + 1}", "artist": "Исполнитель"}}
            expected[key] = value
            batch.append({"op_id": f"add-{i}", "key": key, "type": "playlist_item", "value": value, "client_ts": i})
        body = json.dumps({"ops": batch}).encode()
        assert len(body) <= BODY_MAX
        ops = sync.parse_ops(json.loads(body))
        result = sync.push(con, uid, ops)
        # Ответ потерян. Повтор после разрыва на границе 500/1000/1500 не меняет ревизию.
        assert sync.push(con, uid, ops) == result
        assert result[1] == [op.op_id for op in ops]
    moved = {**expected[f"item-{size - 1}"], "position": -1}
    expected[f"item-{size - 1}"] = moved
    sync.push(con, uid, [sync.Op("other-device", "playlist_item", f"item-{size - 1}", moved, size + 1)])

    for snapshot in (False, True):
        restored = {}
        cursor = 0
        while True:
            if snapshot:
                page = sync.snapshot_page(con, uid, cursor, budget=64 * 1024)
                changes, more, nxt = page["changes"], page["more"], page["next"]
            else:
                pull = sync.pull(con, uid, cursor, budget=64 * 1024)
                changes, more, nxt = pull.changes, pull.more, pull.rev
            for row in changes:
                if row["type"] == "playlist_item":
                    assert row["key"] not in restored
                    restored[row["key"]] = row["value"]
            if not more:
                break
            assert nxt > cursor
            cursor = nxt
        assert restored == expected
