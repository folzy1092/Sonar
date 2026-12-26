"""Синк через настоящий сервер (SERVER_PROMPT этап 3, API.md §5–6): два устройства одного аккаунта, правила
`MemoryServer` / хаба ПК — повтор op_id, «побеждает позднее» у настроек, страницы pull, прослушивания."""
import hashlib
import json

import pytest
from fastapi.testclient import TestClient

from sonar import sync
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows 10 (Folzy)", "platform": "windows"}
PHONE = {"id": "phone-1", "name": "iPhone 15 Pro", "platform": "ios"}
TRACK = {"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker", "artists": [], "album": None, "duration_ms": 1000,
         "cover_url": None, "url": None, "explicit": False, "available": True}


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def h(token):
    return {"Authorization": f"Bearer {token}"}


@pytest.fixture
def devices(client):
    pc = client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    phone = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass", "device": PHONE}).json()["session"]
    return pc, phone


def op(op_id, kind, key, value, ts=1):
    return {"op_id": op_id, "type": kind, "key": key, "value": value, "client_ts": ts}


def test_like_on_pc_arrives_on_phone(client, devices):
    pc, phone = devices
    r = client.post("/api/sync/push", headers=h(pc),
                    json={"ops": [op("pc:like:sc:1:1", "like", "sc:1", {"kind": "track", "added_at": 5, "track": TRACK})]})
    assert r.json()["applied"] == ["pc:like:sc:1:1"]
    got = client.get("/api/sync/pull?since=0", headers=h(phone)).json()
    assert [(c["type"], c["key"], c["value"]["track"]["title"]) for c in got["changes"]] == [("like", "sc:1", "zombie")]
    assert got["more"] is False and got["rev"] >= got["changes"][0]["rev"]
    # снятие лайка на телефоне — на ПК приходит удаление
    client.post("/api/sync/push", headers=h(phone), json={"ops": [op("ph:like:sc:1:2", "like", "sc:1", None, 9)]})
    back = client.get(f"/api/sync/pull?since={got['rev']}", headers=h(pc)).json()
    assert back["changes"][0]["value"] is None
    assert client.get(f"/api/sync/pull?since={back['rev']}", headers=h(pc)).json()["changes"] == []


def test_repeat_op_not_applied_twice(client, devices):
    pc, _ = devices
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("a", "like", "sc:1", {"kind": "track", "added_at": 1})]})
    rev = client.get("/api/sync/pull", headers=h(pc)).json()["rev"]
    r = client.post("/api/sync/push", headers=h(pc), json={"ops": [op("a", "like", "sc:1", None)]}).json()
    assert r["applied"] == ["a"] and r["rev"] == rev  # повтор подтверждён, но не применён
    assert client.get("/api/sync/pull", headers=h(pc)).json()["changes"][0]["value"] is not None


def test_later_setting_wins_and_loser_gets_winner(client, devices):
    pc, phone = devices
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("p1", "setting", "theme", "dark", 200)]})
    since = client.get("/api/sync/pull", headers=h(phone)).json()["rev"]
    r = client.post("/api/sync/push", headers=h(phone), json={"ops": [op("f1", "setting", "theme", "light", 100)]}).json()
    assert r["applied"] == ["f1"]
    again = client.get(f"/api/sync/pull?since={since}", headers=h(phone)).json()["changes"]
    assert again == [{"type": "setting", "key": "theme", "value": "dark", "rev": again[0]["rev"]}]


def test_users_do_not_see_each_other(client, devices):
    pc, _ = devices
    other = client.post("/api/auth/register", json={"login": "nova", "password": "secret-pass", "device": PC}).json()["session"]
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("x", "like", "sc:1", {"kind": "track", "added_at": 1})]})
    assert client.get("/api/sync/pull", headers=h(other)).json()["changes"] == []
    # одинаковый op_id у разных аккаунтов — не «повтор»
    client.post("/api/sync/push", headers=h(other), json={"ops": [op("x", "like", "sc:9", {"kind": "track", "added_at": 1})]})
    assert [c["key"] for c in client.get("/api/sync/pull", headers=h(other)).json()["changes"]] == ["sc:9"]


def test_pull_pages_by_size(con, client, devices, monkeypatch):
    pc, _ = devices
    big = "x" * 500
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op(f"o{i}", "like", f"sc:{i}", {"pad": big}) for i in range(5)]})
    monkeypatch.setattr(sync, "PULL_BUDGET", 1200)
    since, seen = 0, []
    for _ in range(10):
        p = sync.pull(con, con.execute("SELECT id FROM users").fetchone()[0], since, sync.PULL_BUDGET)
        seen += [c["key"] for c in p.changes]
        since = p.rev
        if not p.more:
            break
    assert seen == [f"sc:{i}" for i in range(5)]


def test_pull_max_bytes_small_pages_and_gzip(client, devices):
    pc, _ = devices
    big = "x" * 3000
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op(f"m{i}", "like", f"sc:{i}", {"pad": big}) for i in range(10)]})
    r = client.get("/api/sync/pull", params={"since": 0, "max_bytes": 1}, headers={**h(pc), "Accept-Encoding": "gzip"})
    body = r.json()
    assert body["more"] is True
    assert 1 < len(body["changes"]) < 10, "порция не меньше PULL_MIN и не всё сразу"
    assert r.headers.get("content-encoding") == "gzip"
    full = client.get("/api/sync/pull", params={"since": 0}, headers=h(pc)).json()
    assert len(full["changes"]) == 10 and full["more"] is False


def test_diag_payload_not_gzipped(client):
    r = client.get("/api/diag/payload", params={"kb": 8}, headers={"Accept-Encoding": "gzip"})
    assert r.status_code == 200 and "content-encoding" not in r.headers


def test_bad_push_is_400(client, devices):
    pc, _ = devices
    for bad in ({"ops": "x"}, {"ops": [op("a", "hack", "k", 1)]}, {"ops": [{"op_id": "a", "type": "like", "key": "k"}]},
                {"ops": [op(str(i), "like", "k", 1) for i in range(501)]}):
        r = client.post("/api/sync/push", headers=h(pc), json=bad)
        assert r.status_code == 400, bad
    assert client.post("/api/sync/push", json={"ops": []}).status_code == 401
    r = client.post("/api/sync/push", headers={**h(pc), "content-length": str(5 * 1024 * 1024)}, content=b"{}")
    assert r.status_code in (400, 413)


def test_profile_images_get_their_own_row_limit(client, devices):
    """Фон профиля в WebP — сотни КБ: строка синка для него больше общих 64 КБ, но не безразмерная."""
    pc, _ = devices
    big = "data:image/webp;base64," + "A" * (300 * 1024)
    ok = client.post("/api/sync/push", headers=h(pc), json={"ops": [op("bg", "setting", "profile.background", big)]})
    assert ok.status_code == 200 and ok.json()["applied"] == ["bg"]
    same_size_elsewhere = client.post("/api/sync/push", headers=h(pc),
                                      json={"ops": [op("x", "setting", "profile.bio", big)]})
    assert same_size_elsewhere.status_code == 400
    huge = "data:image/webp;base64," + "A" * (1100 * 1024)
    r = client.post("/api/sync/push", headers=h(pc), json={"ops": [op("bg2", "setting", "profile.background", huge)]})
    assert r.status_code == 400


def test_snapshot_and_replace(client, devices):
    pc, phone = devices
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("a", "like", "sc:1", {"kind": "track", "added_at": 1}),
                                                              op("b", "like", "sc:2", {"kind": "track", "added_at": 2})]})
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("c", "like", "sc:2", None)]})
    snap = client.get("/api/sync/snapshot", headers=h(phone)).json()
    assert [c["key"] for c in snap["changes"]] == ["sc:1"]  # удалённое в снимок не идёт
    r = client.post("/api/sync/replace", headers=h(phone), json={"ops": [op("r", "setting", "theme", "dark", 5)]})
    assert r.status_code == 200
    after = client.get("/api/sync/snapshot", headers=h(pc)).json()["changes"]
    assert [(c["type"], c["key"]) for c in after] == [("setting", "theme")]


def _push_image(client, token, key="profile.avatar", size=20000, ch="A"):
    value = "data:image/webp;base64," + ch * size
    client.post("/api/sync/push", headers=h(token), json={"ops": [op(f"img-{key}", "setting", key, value, 1)]})
    raw = json.dumps(value, ensure_ascii=False)
    return value, raw, hashlib.sha256(raw.encode()).hexdigest()


def test_pull_blob_stub_only_with_flag(client, devices):
    pc, phone = devices
    value, raw, sha = _push_image(client, pc)
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("small", "setting", "profile.banner", "data:image/png;base64,AAAA")]})
    stub = client.get("/api/sync/pull?blobs=1", headers=h(phone)).json()["changes"]
    by_key = {c["key"]: c["value"] for c in stub}
    assert by_key["profile.avatar"] == {"$blob": sha, "bytes": len(raw.encode())}
    assert by_key["profile.banner"] == "data:image/png;base64,AAAA"  # мелкая — как была
    old = client.get("/api/sync/pull", headers=h(phone)).json()["changes"]
    assert {c["key"]: c["value"] for c in old}["profile.avatar"] == value


def test_blob_budget_counts_stub_not_image(client, devices):
    pc, phone = devices
    _push_image(client, pc, size=200_000)
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("l", "like", "sc:1", {"kind": "track", "added_at": 1})]})
    r = client.get("/api/sync/pull", params={"blobs": 1, "max_bytes": 8192}, headers=h(phone)).json()
    assert len(r["changes"]) == 2 and r["more"] is False
    r = client.get("/api/sync/pull", params={"max_bytes": 8192}, headers=h(phone)).json()
    assert len(r["changes"]) == 1 and r["more"] is True


def test_blob_full_and_range(client, devices):
    pc, _ = devices
    _, raw, sha = _push_image(client, pc, size=1000)
    r = client.get(f"/api/sync/blob/{sha}", headers={**h(pc), "Accept-Encoding": "gzip"})
    assert r.status_code == 200 and r.content == raw.encode()
    assert r.headers["etag"] == f'"{sha}"' and r.headers["accept-ranges"] == "bytes"
    assert r.headers["cache-control"] == "private, max-age=31536000, immutable"
    assert r.headers["content-type"].startswith("application/json")
    assert r.headers.get("content-encoding") in (None, "identity")
    total = len(raw.encode())
    a = client.get(f"/api/sync/blob/{sha}", headers={**h(pc), "Range": "bytes=0-399"})
    b = client.get(f"/api/sync/blob/{sha}", headers={**h(pc), "Range": "bytes=400-"})
    assert a.status_code == b.status_code == 206
    assert a.headers["content-range"] == f"bytes 0-399/{total}" and b.headers["content-range"] == f"bytes 400-{total - 1}/{total}"
    assert a.content + b.content == raw.encode()
    for bad in ("bytes=5000-", "bytes=10-2", "lines=0-1", "bytes=x-y"):
        assert client.get(f"/api/sync/blob/{sha}", headers={**h(pc), "Range": bad}).status_code == 416, bad


def test_blob_is_private(client, devices):
    pc, _ = devices
    _, _, sha = _push_image(client, pc)
    other = client.post("/api/auth/register", json={"login": "nova", "password": "secret-pass", "device": PC}).json()["session"]
    assert client.get(f"/api/sync/blob/{sha}", headers=h(other)).status_code == 404
    assert client.get(f"/api/sync/blob/{'0' * 64}", headers=h(pc)).status_code == 404
    assert client.get(f"/api/sync/blob/{sha}").status_code == 401


def test_snapshot_pages_assemble_fully(client, devices):
    pc, phone = devices
    big = "x" * 3000
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op(f"s{i}", "like", f"sc:{i}", {"pad": big}) for i in range(10)]})
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("gone", "like", "sc:3", None)]})
    _push_image(client, pc, size=50_000)
    keys, after, pages = [], 0, 0
    while True:
        p = client.get("/api/sync/snapshot", params={"after": after, "max_bytes": 1, "blobs": 1}, headers=h(phone)).json()
        assert set(p) == {"rev", "changes", "next", "more"}
        keys += [c["key"] for c in p["changes"]]
        pages += 1
        after = p["next"]
        if not p["more"]:
            break
        assert pages < 20
    assert pages > 1
    assert sorted(keys) == sorted([f"sc:{i}" for i in range(10) if i != 3] + ["profile.avatar"])
    whole = client.get("/api/sync/snapshot", headers=h(phone)).json()
    assert set(whole) == {"rev", "changes"} and len(whole["changes"]) == len(keys)


def test_plays_once_with_artist(con, client, devices):
    pc, _ = devices
    client.post("/api/sync/push", headers=h(pc), json={"ops": [op("a", "like", "sc:1", {"kind": "track", "added_at": 1, "track": TRACK})]})
    now = now_ms()
    batch = {"plays": [{"ref": "sc:1", "played_at": now, "listened_ms": 90_000, "context": "favorites"},
                       {"ref": "sc:2", "played_at": now, "listened_ms": 1000, "context": None},
                       {"ref": "sc:3", "played_at": 5, "listened_ms": 1000},          # до 2020 — мусор
                       {"ref": "sc:4", "played_at": now, "listened_ms": -1}, "junk"]}
    assert client.post("/api/plays", headers=h(pc), json=batch).json() == {"accepted": 2}
    assert client.post("/api/plays", headers=h(pc), json=batch).json() == {"accepted": 0}  # повтор пачки
    rows = dict(con.execute("SELECT ref, artist FROM plays").fetchall())
    assert rows == {"sc:1": "cowboyclicker", "sc:2": ""}


def test_player_state(client, devices):
    pc, phone = devices
    assert client.get("/api/player/state", headers=h(phone)).status_code == 404
    state = {"device_id": "pc-1", "ref": "sc:1", "is_playing": True, "position_ms": 41000, "queue": ["sc:1"],
             "queue_index": 0, "shuffle": False, "repeat": "off", "client_ts": 1}
    assert client.put("/api/player/state", headers=h(pc), json=state).status_code == 204
    assert client.get("/api/player/state", headers=h(phone)).json() == state




@pytest.mark.parametrize("path", ["sync/push", "sync/replace", "plays", "player/state"])
def test_old_request_after_device_relogin_does_not_write(client, devices, con, monkeypatch, path):
    from sonar import sessions
    from sonar.api import sync as api_sync

    pc, phone = devices
    seeded = [op("keep", "playlist_item", "item", {"playlist_id": "list", "ref": "sc:1", "position": 0})]
    assert client.post("/api/sync/push", headers=h(phone), json={"ops": seeded}).is_success
    before = client.get("/api/sync/snapshot", headers=h(phone)).json()
    uid = sessions.by_token(con, pc).user_id
    reader = "small_body" if path == "player/state" else "body"
    read = getattr(api_sync, reader)

    async def read_then_relogin(request):
        data = await read(request)
        sessions.create(con, uid, sessions.DeviceInfo.parse(PC))
        return data

    monkeypatch.setattr(api_sync, reader, read_then_relogin)
    payload = {
        "sync/push": {"ops": [op("late", "playlist_item", "item", None)]},
        "sync/replace": {"ops": []},
        "plays": {"plays": [{"ref": "sc:1", "played_at": now_ms(), "listened_ms": 1000}]},
        "player/state": {"ref": "sc:1", "queue": ["sc:1"], "queue_index": 0, "is_playing": True},
    }[path]
    send = client.put if path == "player/state" else client.post
    response = send("/api/" + path, headers=h(pc), json=payload)
    assert response.status_code == 401
    assert client.get("/api/sync/snapshot", headers=h(phone)).json() == before
    assert con.execute("SELECT count(*) FROM sync_ops").fetchone()[0] == 1
    assert con.execute("SELECT count(*) FROM plays").fetchone()[0] == 0
    assert con.execute("SELECT count(*) FROM player_state").fetchone()[0] == 0


def test_snapshot_restarts_from_first_revision_after_edits_and_late_retry(client, devices):
    pc, phone = devices

    def item(i):
        return op(f"add-{i}", "playlist_item", f"id-{i}",
                  {"playlist_id": "list", "position": 10_000 + i, "ref": "sc:1", "added_at": 1})

    def push(token, ops):
        response = client.post("/api/sync/push", headers=h(token), json={"ops": ops})
        assert response.is_success and response.json()["applied"] == [o["op_id"] for o in ops]
        return response.json()["rev"]

    # Одинаковый размер полей даёт границы ровно 500, 1 000 и 1 500 записей.
    budget = 500 * (len(json.dumps(item(1)["value"])) + sync.CHANGE_OVERHEAD)
    for start in range(1, 2001, 500):
        initial = push(pc, [item(i) for i in range(start, start + 500)])
    after, rows = 0, {}
    for page_no in range(1, 7):
        def page():
            return client.get("/api/sync/snapshot", headers=h(phone),
                              params={"after": after, "max_bytes": budget}).json()

        result = page()
        if page_no == 1:
            first_rev = result["rev"]
            assert first_rev == initial
        if page_no <= 3:
            assert result["more"] and len(result["changes"]) == 500
            assert page() == result  # ответ потерялся, запросили с прежнего курсора
        for change in result["changes"]:
            rows[change["key"]] = change["value"]
        after = result["next"]
        if not result["more"]:
            break
        if page_no <= 3:
            index = page_no * 500
            moved = item(index)
            moved["value"]["position"] = -index
            moved["op_id"] = f"move-{index}"
            latest = push(pc, [moved, op(f"del-{index}", "playlist_item", f"id-{index - 1}", None)])
            assert push(phone, [item(index), item(index - 1)]) == latest
    assert not result["more"]
    # Как SyncEngine.takeAll, догоняем от первой страницы. Последняя уже не содержит удалённых строк.
    delta = client.get("/api/sync/pull", headers=h(phone), params={"since": first_rev}).json()
    assert not delta["more"] and len(delta["changes"]) == 6
    for change in delta["changes"]:
        if change["value"] is None:
            rows.pop(change["key"])
        else:
            rows[change["key"]] = change["value"]
    expected = client.get("/api/sync/snapshot", headers=h(pc)).json()
    assert delta["rev"] == expected["rev"]
    assert rows == {change["key"]: change["value"] for change in expected["changes"]}
    assert len(rows) == 1997
    assert sorted(rows, key=lambda key: rows[key]["position"])[:3] == ["id-1500", "id-1000", "id-500"]


def test_sync_accepts_full_mobile_operation_id_on_retry_and_keeps_neighbor(client, devices):
    pc, phone = devices
    device = "d" * 64
    key = "i" * 200
    op_id = f"{device}:playlist_item:{key}:{2**63 - 1}"
    rows = [op("setting:1", "setting", "theme", "dark"),
            op(op_id, "playlist_item", key, {"playlist_id": "p1", "ref": "sc:1", "position": 37})]
    first = client.post("/api/sync/push", headers=h(phone), json={"ops": rows})
    assert first.status_code == 200 and first.json()["applied"] == ["setting:1", op_id]
    replay = client.post("/api/sync/push", headers=h(phone), json={"ops": rows})
    assert replay.json() == first.json()
    pulled = client.get("/api/sync/pull", headers=h(pc)).json()
    assert [(c["key"], c["value"]) for c in pulled["changes"]] == [(r["key"], r["value"]) for r in rows]


@pytest.mark.parametrize("invalid", [
    {"type": ["like"]}, {"type": {}}, {"client_ts": 2**63}, {"client_ts": -(2**63) - 1},
    {"key": "k" * 201}, {"op_id": "d" * 301},
])
def test_malformed_sync_row_rejects_entire_batch_then_allows_retry(client, devices, invalid):
    pc, phone = devices
    first = op("a", "setting", "theme", "dark")
    second = op("b", "setting", "size", 100)
    response = client.post("/api/sync/push", headers=h(pc), json={"ops": [first, {**second, **invalid}]})
    assert response.status_code == 400
    assert client.get("/api/sync/pull", headers=h(phone)).json()["changes"] == []
    retry = client.post("/api/sync/push", headers=h(pc), json={"ops": [first, second]})
    assert retry.json()["applied"] == ["a", "b"]
    assert len(client.get("/api/sync/pull", headers=h(phone)).json()["changes"]) == 2
