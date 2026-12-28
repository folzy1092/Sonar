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


@pytest.mark.parametrize("reverse", [False, True])
def test_reconnect_after_lost_push_ack_and_truncated_pull_preserves_item_ids(client, devices, monkeypatch, reverse):
    """SVC-01. Обрыв ответа между страницами, перемещение уже прочитанного дубля с другого устройства."""
    first, second = devices[::-1] if reverse else devices
    monkeypatch.setattr(sync, "PULL_BUDGET", 300)

    def row(name, position, ts=1):
        value = {"playlist_id": "p", "ref": "sc:1", "position": position, "added_at": 1}
        return op(f"{ts}-{name}", "playlist_item", name, value, ts)

    def send(token, batch):
        response = client.post("/api/sync/push", headers=h(token), json={"ops": batch})
        assert response.status_code == 200
        assert response.json()["applied"] == [entry["op_id"] for entry in batch]
        return response.json()["rev"]

    def read(token, cursor):
        response = client.get("/api/sync/pull", params={"since": cursor}, headers=h(token))
        assert response.status_code == 200
        return response.content

    def accept(rows, payload):
        page = json.loads(payload)
        for change in page["changes"]:
            if change["type"] == "playlist_item":
                if change["value"] is None:
                    rows.pop(change["key"], None)
                else:
                    rows[change["key"]] = change["value"]["position"]
        return page["rev"], page["more"]

    batch = [op("list", "playlist", "p", {"name": "List"})] + [row(str(i), i) for i in range(12)]
    send(first, batch)  # отправитель не успел зафиксировать подтверждение
    partial, cursor = {}, 0
    while "1" not in partial:
        cursor, more = accept(partial, read(second, cursor))
        assert more and cursor > 0
    wire = read(second, cursor)
    saved = partial.copy()
    with pytest.raises(json.JSONDecodeError):
        accept(partial, wire[:len(wire) // 2])
    assert partial == saved
    revision = send(second, [row("1", 20, 2), op("remove", "playlist_item", "0", None, 2), row("new", -1, 2)])
    assert send(first, batch) == revision
    for token, rows, since in [(first, {}, 0), (second, partial, cursor)]:
        for _ in range(20):
            prev = since
            since, more = accept(rows, read(token, since))
            assert since > prev
            if not more:
                break
        assert not more and since == revision
        assert sorted(rows, key=rows.get) == ["new", *map(str, range(2, 12)), "1"]
        assert json.loads(read(token, since))["changes"] == []


def test_device_with_clock_ahead_does_not_lock_a_setting(client, devices, con):
    pc, phone = devices
    now = now_ms()
    ahead = now + 400 * 86_400_000

    def push(token, op_id, value, ts):
        client.post("/api/sync/push", headers=h(token), json={"ops": [op(op_id, "setting", "audio.quality", value, ts)]})

    def stored():
        return json.loads(con.execute("SELECT value_json FROM sync_rows WHERE key = 'audio.quality'").fetchone()[0])

    push(pc, "a", "low", ahead)
    push(phone, "b", "high", now + 1000)
    assert stored() == "high"
    # строка, записанная из будущего раньше, тоже уступает
    con.execute("UPDATE sync_rows SET client_ts = ? WHERE key = 'audio.quality'", (ahead,))
    push(phone, "c", "best", now + 2000)
    assert stored() == "best"
    # обычный порядок прежний: более раннее изменение проигрывает
    push(pc, "d", "low", now - 60_000)
    assert stored() == "best"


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


def test_plays_without_artist_read_library_once(con, client, devices):
    """Пачка без исполнителей не перечитывает библиотеку на каждое прослушивание: иначе офлайн-история
    при большой медиатеке надолго занимает сервер."""
    pc, _ = devices
    cards = [{**TRACK, "ref": f"sc:{i}", "artist": f"artist {i}"} for i in range(20)]
    client.post("/api/sync/push", headers=h(pc), json={"ops": [
        op(f"l{i}", "like", t["ref"], {"kind": "track", "added_at": 1, "track": t}) for i, t in enumerate(cards[:10])]})
    client.post("/api/sync/push", headers=h(pc), json={"ops": [
        op(f"p{i}", "playlist_item", f"item-{i}", {"playlist_id": "p", "ref": t["ref"], "position": i, "added_at": 1, "track": t})
        for i, t in enumerate(cards[10:])]})
    user_id = con.execute("SELECT user_id FROM sync_rows LIMIT 1").fetchone()[0]
    now = now_ms()
    refs = [f"sc:{i}" for i in range(20)] + [f"yt:{i}" for i in range(80)]
    seen: list[str] = []
    con.set_trace_callback(seen.append)
    try:
        sync.add_plays(con, user_id, [{"ref": r, "played_at": now - i, "listened_ms": 1000} for i, r in enumerate(refs)])
    finally:
        con.set_trace_callback(None)
    assert len([q for q in seen if "FROM sync_rows" in q]) <= 2
    got = dict(con.execute("SELECT ref, artist FROM plays").fetchall())
    assert got == {**{f"sc:{i}": f"artist {i}" for i in range(20)}, **{f"yt:{i}": "" for i in range(80)}}


def test_plays_artist_prefers_track_card_then_like(con, client, devices):
    pc, _ = devices
    client.post("/api/sync/push", headers=h(pc), json={"ops": [
        op("a", "playlist_item", "i1", {"playlist_id": "p", "ref": "sc:1", "position": 0, "added_at": 1,
                                        "track": {**TRACK, "artist": "из плейлиста"}}),
        op("b", "like", "sc:1", {"kind": "track", "added_at": 1, "track": {**TRACK, "artist": "из лайка"}}),
        op("c", "like", "sc:2", {"kind": "track", "added_at": 1, "track": None})]})
    now = now_ms()
    client.post("/api/plays", headers=h(pc), json={"plays": [
        {"ref": "sc:1", "played_at": now, "listened_ms": 1}, {"ref": "sc:2", "played_at": now, "listened_ms": 1}]})
    assert dict(con.execute("SELECT ref, artist FROM plays").fetchall()) == {"sc:1": "из лайка", "sc:2": ""}


def test_plays_ack_v2_mixed_batch_and_resend(client, devices, con):
    pc, phone = devices
    now = now_ms()
    new = {"ref": "sc:synthetic", "played_at": now, "listened_ms": 9000,
           "artist": "synthetic marker", "context": "private marker"}
    batch = {"ack_version": 2, "plays": [
        new, None, {**new, "listened_ms": 8000}, {**new, "ref": ""}, {**new, "ref": "x" * 201},
        {**new, "ref": "sc:other"}, {**new, "ref": 7}, {**new, "played_at": 1_577_836_799_999},
        {**new, "played_at": now + 2 * 86_400_000}, {**new, "listened_ms": -1},
        {**new, "listened_ms": 6 * 3_600_000 + 1}, {**new, "played_at": "missing"},
        {**new, "listened_ms": True}, {**new, "listened_ms": 1.5},
    ]}
    rejected = [1, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13]
    first = client.post("/api/plays", headers=h(pc), json=batch)
    assert first.status_code == 200
    assert first.json() == {"accepted": 2, "ack": {
        "version": 2, "inserted": [0, 5], "duplicates": [2], "rejected": rejected}}
    # Ответ потерян. Повтор может прийти с другого устройства того же пользователя.
    assert client.post("/api/plays", headers=h(phone), json=batch).json() == {
        "accepted": 0, "ack": {"version": 2, "inserted": [], "duplicates": [0, 2, 5], "rejected": rejected}}
    assert con.execute("SELECT count(*) FROM plays").fetchone()[0] == 2
    assert con.execute("SELECT listened_ms FROM plays WHERE ref = 'sc:synthetic'").fetchone()[0] == 9000


def test_plays_ack_v2_is_opt_in_and_scoped_to_account(client, devices):
    pc, _ = devices
    plays = [{"ref": "sc:synthetic", "played_at": now_ms(), "listened_ms": 0}]
    assert client.post("/api/plays", headers=h(pc), json={"plays": plays}).json() == {"accepted": 1}
    for version in (None, 1, 3, "2", 2.0, True, {}, []):
        assert client.post("/api/plays", headers=h(pc), json={"plays": plays, "ack_version": version}).json() == {
            "accepted": 0}
    body = {"plays": plays, "ack_version": 2}
    assert client.post("/api/plays", headers=h(pc), json=body).json() == {
        "accepted": 0, "ack": {"version": 2, "inserted": [], "duplicates": [0], "rejected": []}}
    other = client.post("/api/auth/register", json={
        "login": "other", "password": "secret-pass", "device": {**PC, "id": "pc-2"}}).json()["session"]
    assert client.post("/api/plays", headers=h(other), json=body).json() == {
        "accepted": 1, "ack": {"version": 2, "inserted": [0], "duplicates": [], "rejected": []}}


def test_plays_ack_v2_unpaired_unicode_does_not_drop_other_rows(client, devices):
    pc, _ = devices
    valid = {"ref": "sc:synthetic", "played_at": now_ms(), "listened_ms": 2000}
    plays = [{**valid, key: chr(0xD800)} for key in ("ref", "artist", "context")] + [valid]
    raw = json.dumps({"ack_version": 2, "plays": plays}, ensure_ascii=True).encode("ascii")
    assert client.post("/api/plays", headers=h(pc), content=raw).json() == {
        "accepted": 1, "ack": {"version": 2, "inserted": [3], "duplicates": [], "rejected": [0, 1, 2]}}


def test_plays_ack_v2_bounds_and_invalid_requests(client, devices, con, monkeypatch):
    pc, _ = devices
    now = now_ms()
    monkeypatch.setattr(sync, "now_ms", lambda: now)

    def submit(batch):
        return client.post("/api/plays", headers=h(pc), json={"plays": batch, "ack_version": 2})

    assert submit([]).json() == {
        "accepted": 0, "ack": {"version": 2, "inserted": [], "duplicates": [], "rejected": []}}
    minimum = {"ref": "x", "played_at": 1_577_836_800_000, "listened_ms": 0}
    maximum = {"ref": "x" * 200, "played_at": now + 86_400_000, "listened_ms": 6 * 3_600_000}
    batch = [minimum, maximum, {**maximum, "played_at": now + 86_400_001}] + [minimum] * (sync.PLAYS_MAX - 3)
    for bad in (None, {}, batch + [minimum]):
        response = submit(bad)
        assert response.status_code == 400 and "ack" not in response.json()
    assert con.execute("SELECT count(*) FROM plays").fetchone()[0] == 0
    response = submit(batch)
    assert response.json() == {"accepted": 2, "ack": {
        "version": 2, "inserted": [0, 1], "duplicates": list(range(3, sync.PLAYS_MAX)), "rejected": [2]}}
    assert len(response.content) < 2500


def test_player_state(client, devices):
    pc, phone = devices
    assert client.get("/api/player/state", headers=h(phone)).status_code == 404
    state = {"device_id": "pc-1", "ref": "sc:1", "is_playing": True, "position_ms": 41000, "queue": ["sc:1"],
             "queue_index": 0, "shuffle": False, "repeat": "off", "client_ts": 1}
    assert client.put("/api/player/state", headers=h(pc), json=state).status_code == 204
    assert client.get("/api/player/state", headers=h(phone)).json() == state




@pytest.mark.parametrize(("path", "version"), [
    ("sync/push", None), ("sync/replace", None), ("plays", None), ("plays", 2), ("player/state", None),
])
def test_old_request_after_device_relogin_does_not_write(client, devices, con, monkeypatch, path, version):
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
    if version is not None:
        payload["ack_version"] = version
    send = client.put if path == "player/state" else client.post
    response = send("/api/" + path, headers=h(pc), json=payload)
    assert response.status_code == 401 and "ack" not in response.json()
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


def test_native_playlist_exchange_after_restart(client, devices, con):
    """TRIAL15. Штатные клиенты записывают свои пачки в SONAR_TRIAL15_DIR и читают answers.json."""
    from itertools import permutations
    import os
    from pathlib import Path

    from sonar import playlist_quota

    fixtures = Path(__file__).resolve().parents[2] / "docs" / "fixtures"
    seed = json.loads((fixtures / "trial15.json").read_text(encoding="utf-8"))
    folder = os.getenv("SONAR_TRIAL15_DIR")
    if folder:
        packets = {key: json.loads((Path(folder) / f"{key}.json").read_text(encoding="utf-8"))
                   for key in ("pc", "ios", "android")}
    else:
        packets = json.loads((fixtures / "trial15-push.json").read_text(encoding="utf-8"))
    added, = [row["key"] for row in packets["android"] if row["type"] == "playlist_item"]
    deleted, middle, repeat = (row["key"] for row in seed[1:])
    pc, phone = devices
    android = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass",
                          "device": {"id": "droid-1", "name": "test", "platform": "android"}}).json()["session"]
    uid = con.execute("SELECT id FROM users WHERE login='mira'").fetchone()[0]
    tokens = {"pc": pc, "ios": phone, "android": android}

    def send(name, batch, turn):
        ops = [dict(row, op_id=f"{turn}-{row['op_id']}") for row in batch]
        response = client.post("/api/sync/push", headers=h(tokens[name]), json={"ops": ops})
        assert response.status_code == 200, response.text
        assert response.json()["applied"] == [row["op_id"] for row in ops]
        return response.json()["rev"]

    answers = []
    for turn, order in enumerate(permutations(tokens)):
        start = [op("seed-" + row["key"], row["type"], row["key"], row["value"]) for row in seed]
        if turn:
            start.append(op("clear", "playlist_item", added, None))
        before = send("pc", start, turn)
        assert playlist_quota.access(con, uid, "pl_1").ordered_ids == (deleted, middle, repeat)
        for name in order:
            final = send(name, packets[name], turn)
        for name in reversed(order):
            assert send(name, packets[name], turn) == final
            body = client.get("/api/sync/pull", headers=h(tokens[name]), params={"since": before}).json()
            assert body["rev"] == final and not body["more"]
            if name == order[-1]:
                answers.append(body["changes"])
            assert body["changes"] == answers[-1]
        assert playlist_quota.access(con, uid, "pl_1").ordered_ids == (repeat, middle, added)
    assert len(answers) == 6
    if folder:
        (Path(folder) / "answers.json").write_text(json.dumps(answers), encoding="utf-8")


def test_offline_reorder_does_not_restore_deleted_duplicate(client, devices, con):
    """TRIAL15. ПК переносит в том числе копию, удалённую на iPhone без сети."""
    from itertools import permutations

    from sonar import playlist_quota

    pc, phone = devices
    android = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass",
                           "device": {"id": "droid-1", "name": "test", "platform": "android"}}).json()["session"]
    uid = con.execute("SELECT id FROM users WHERE login='mira'").fetchone()[0]
    playlist = "pl_1"
    first, b = "pi_3b27cfa0e90d7434", "pi_3b27d2a0e90d794d"
    second = first + "_r2"

    def item(action, key, ref, index):
        return op(f"{n}-{action}-{key}", "playlist_item", key,
                  {"playlist_id": playlist, "ref": ref, "position": index, "added_at": 1})

    def send(token, ops):
        response = client.post("/api/sync/push", headers=h(token), json={"ops": ops})
        assert response.status_code == 200
        assert response.json()["applied"] == [o["op_id"] for o in ops]
        return response.json()["rev"]

    # Одинаковые ключи во всех раундах. Явное восстановление должно по-прежнему работать.
    for n, order in enumerate(permutations((pc, phone, android))):
        before = send(pc, [op(f"{n}-name", "playlist", playlist, {"name": "Сет"}),
                           item("add", first, "sc:1", 0), item("add", b, "sc:2", 1),
                           item("add", second, "sc:1", 2), op(f"{n}-clean", "playlist_item", "new", None)])
        assert playlist_quota.access(con, uid, playlist).ordered_ids == (first, b, second)
        changes = {
            pc: [{**item("move", second, "sc:1", 0), "move_only": True},
                 {**item("move", first, "sc:1", 2), "move_only": True}],
            phone: [op(f"{n}-del", "playlist_item", first, None)],
            android: [item("add", "new", "sc:3", 3)],
        }
        for token in order:
            last = send(token, changes[token])
        for token in reversed(order):
            assert send(token, changes[token]) == last
            response = client.get("/api/sync/pull", params={"since": before}, headers=h(token)).json()
            assert not response["more"] and response["rev"] == last
            items = {row["key"]: row["value"] for row in response["changes"] if row["type"] == "playlist_item"}
            assert items == {first: None, second: changes[pc][0]["value"], "new": changes[android][0]["value"]}
        assert playlist_quota.access(con, uid, playlist).ordered_ids == (second, b, "new")


def test_offline_playlist_occurrences_converge_in_all_delivery_orders(client, devices, con):
    """P01/TRIAL15. Три независимых журнала до обмена, одно и то же аудио в разных строках."""
    from itertools import permutations

    from sonar import playlist_quota

    pc, phone = devices
    droid = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass",
                        "device": {"id": "droid-1", "name": "test", "platform": "android"}})
    assert droid.status_code == 200
    sessions = {"pc": pc, "phone": phone, "android": droid.json()["session"]}
    user_id = con.execute("SELECT id FROM users WHERE login='mira'").fetchone()[0]

    def send(who, ops):
        response = client.post("/api/sync/push", headers=h(sessions[who]), json={"ops": ops})
        assert response.status_code == 200
        assert response.json()["applied"] == [row["op_id"] for row in ops]
        return response.json()["rev"]

    for n, order in enumerate(permutations(sessions)):
        playlist = f"p{n}"
        cursors = dict.fromkeys(sessions, sync.current_rev(con))
        copies = {who: {} for who in sessions}

        def item(action, key, pos, ref="sc:1", stamp=1):
            return op(f"{playlist}-{action}-{key}", "playlist_item", f"{playlist}-{key}",
                      None if pos is None else {"playlist_id": playlist, "ref": ref, "position": pos, "added_at": stamp})

        def apply(who, batch):
            for row in batch:
                if row["type"] != "playlist_item":
                    continue
                if row["value"] is None:
                    copies[who].pop(row["key"], None)
                else:
                    copies[who][row["key"]] = row["value"]

        def pull(who):
            response = client.get("/api/sync/pull", params={"since": cursors[who]}, headers=h(sessions[who]))
            page = response.json()
            assert not page["more"]
            apply(who, page["changes"])
            cursors[who] = page["rev"]

        send("pc", [op(f"{playlist}-meta", "playlist", playlist, {"name": playlist}),
                    item("add", "keep", 1, "sc:2"), item("add", "first", 2), item("add", "second", 3)])
        for who in sessions:
            pull(who)
        # Правки каждой стороны известны лишь ей самой. Позиции новых строк совпадают.
        drafts = {
            "pc": [item("move", "first", 0.5), item("add", "pc", 4, stamp=3)],
            "phone": [item("delete", "second", None), item("add", "phone", 4, stamp=2)],
            "android": [item("add", "android", 4, stamp=3)],
        }
        for who in sessions:
            apply(who, drafts[who])
        for who in order:
            last = send(who, drafts[who])
            pull(who)
        # Повторяет и тот клиент, который не получил подтверждения до чужих правок.
        for who in reversed(order):
            assert send(who, drafts[who]) == last
            pull(who)
            assert cursors[who] == last
        assert copies["pc"] == copies["phone"] == copies["android"]
        expected = tuple(f"{playlist}-{key}" for key in ("first", "keep", "phone", "android", "pc"))
        for items in copies.values():
            assert tuple(sorted(items, key=lambda k: (items[k]["position"], items[k]["added_at"], k))) == expected
            assert [items[k]["ref"] for k in expected].count("sc:1") == 4
        assert playlist_quota.access(con, user_id, playlist).ordered_ids == expected


@pytest.mark.parametrize("route", ["push", "replace"])
def test_incomplete_operation_cannot_delete_or_advance_a_batch(client, devices, con, route, monkeypatch):
    """P02. Нет поля value и явное удаление value=null имеют разный смысл."""
    monkeypatch.setattr(sync, "now_ms", lambda: 1)      # часы стоят: каждая принятая строка — ровно +1 к rev
    pc, phone = devices
    initial = op("initial", "playlist_item", "copy", {"playlist_id": "list", "ref": "sc:1", "position": 2})
    start = client.post("/api/sync/push", headers=h(pc), json={"ops": [initial]}).json()["rev"]
    first = op("first", "playlist_item", "private-key", {"playlist_id": "list", "ref": "sc:2", "position": 1})
    last = op("last", "setting", "appearance", "new")
    delete = op("delete", "playlist_item", "copy", None)
    missing = dict(delete)
    del missing["value"]
    for invalid in (missing, {**delete, "type": ["playlist_item"]}, {**delete, "client_ts": 2**63},
                    {**delete, "value": "x" * (sync.VALUE_MAX + 1)}):
        response = client.post(f"/api/sync/{route}", headers=h(pc), json={"ops": [first, invalid, last]})
        assert response.status_code == 400
        err = response.json()["error"]
        assert err["row"] == 2 and "2" in err["message"] and "private-key" not in response.text
        assert sync.current_rev(con) == start
        page = client.get("/api/sync/pull", headers=h(phone)).json()
        assert [(r["key"], r["value"]) for r in page["changes"]] == [("copy", initial["value"])]
    # После исправления принимаются и первые строки. Неполная пачка не заняла их op_id.
    ok = client.post("/api/sync/push", headers=h(pc), json={"ops": [first, delete, last]}).json()
    assert ok["applied"] == ["first", "delete", "last"] and ok["rev"] == start + 3


def test_lost_ack_utf8_pages_keep_whole_rows_and_replay(client, devices):
    """Размер ответа ограничивается байтами. Целая первая запись может быть больше окна."""
    pc, phone = devices
    ops = [op(f"write-{i}", "setting", f"k{i}", "я" * length) for i, length in enumerate((2200, 2200, 5000, 12))]
    expected = client.post("/api/sync/push", headers=h(pc), json={"ops": ops}).json()
    assert expected["applied"] == [row["op_id"] for row in ops]
    cursor = 0
    for i, row in enumerate(ops):
        params = {"since": cursor, "max_bytes": 8192}
        page = client.get("/api/sync/pull", headers=h(phone), params=params).json()
        assert client.post("/api/sync/push", headers=h(pc), json={"ops": ops}).json() == expected
        assert client.get("/api/sync/pull", headers=h(phone), params=params).json() == page
        assert [(c["key"], c["value"]) for c in page["changes"]] == [(row["key"], row["value"])]
        assert page["rev"] == page["changes"][0]["rev"] > cursor
        assert page["more"] == (i < len(ops)-1)
        cursor = page["rev"]
    assert cursor == expected["rev"]


@pytest.mark.parametrize("mobile", ["ios", "android"])
def test_phone_targets_mac_after_platform_change(client, devices, mobile):
    pc, phone = devices
    mac = {**PC, "platform": "macos", "name": "Mac", "os": "macOS 15"}
    for session, device in [(pc, mac), (phone, {**PHONE, "platform": mobile})]:
        assert client.put("/api/me/device", headers=h(session), json={"device": device}).status_code == 200
    rows = client.get("/api/me/devices", headers=h(phone)).json()
    assert {(d["id"], d["platform"], d["current"]) for d in rows} == {
        (PC["id"], "macos", False), (PHONE["id"], mobile, True),
    }

    def send(session, action, **body):
        result = client.post("/api/player/handoff", headers=h(session), json={"action": action, **body})
        assert result.status_code == 200, result.text
        return result.json()

    for sender, receiver, target in [(phone, pc, PC["id"]), (pc, phone, PHONE["id"])]:
        offer = send(sender, "offer", target=target, track=TRACK, position_ms=100)
        key = offer["id"]
        assert send(receiver, "inbox")["id"] == key
        assert send(receiver, "ready", id=key, ref=TRACK["ref"], duration_ms=1000)["phase"] == "ready"
        assert send(sender, "release", id=key, ref=TRACK["ref"], position_ms=475)["phase"] == "released"
        assert send(receiver, "status", id=key)["position_ms"] == 475
        assert send(receiver, "playing", id=key)["phase"] == "playing"
        assert send(sender, "status", id=key)["phase"] == "playing"


def test_playback_transfer_requires_both_sides(client, devices):
    pc, phone = devices

    def send(token, action, status=200, **data):
        r = client.post("/api/player/handoff", headers=h(token), json=dict(action=action, **data))
        assert r.status_code == status, r.text
        return r.json()

    offer = dict(target=PHONE["id"], track=TRACK, position_ms=10)
    send(pc, "offer", 409, **dict(offer, track=dict(TRACK, ref="local:abc")))
    send(pc, "offer", 409, **dict(offer, target=PC["id"]))
    send(pc, "offer", 409, **dict(offer, target="unknown"))
    key = send(pc, "offer", **offer)["id"]
    assert send(pc, "inbox") == {"phase": "none"}
    assert send(phone, "inbox")["id"] == key
    assert "url" not in send(phone, "inbox")["track"]
    send(pc, "offer", 409, **offer)
    send(phone, "playing", 409, id=key)
    send(pc, "release", 409, id=key, ref="sc:1", position_ms=12)
    ready = dict(id=key, ref="sc:1", duration_ms=1000)
    send(pc, "ready", 409, **ready)
    send(phone, "ready", 409, **dict(ready, ref="sc:2"))
    send(phone, "ready", 409, **dict(ready, duration_ms=9999))
    assert send(pc, "status", id=key)["phase"] == "offered"
    assert send(phone, "ready", **ready)["phase"] == "ready"
    assert send(phone, "ready", **ready)["phase"] == "ready"
    send(phone, "release", 409, id=key, ref="sc:1", position_ms=12)
    assert send(pc, "release", id=key, ref="sc:1", position_ms=12)["position_ms"] == 12
    assert send(pc, "release", id=key, ref="sc:1", position_ms=24)["position_ms"] == 12
    assert send(pc, "cancel", id=key)["phase"] == "released"
    send(pc, "playing", 409, id=key)
    for _ in range(2):
        assert send(phone, "playing", id=key)["phase"] == "playing"
    assert send(pc, "cancel", id=key)["phase"] == "playing"


@pytest.mark.parametrize("stop", ["offered", "ready", "released"])
def test_handoff_expiry_and_session_replacement(client, devices, monkeypatch, stop):
    from sonar.api import handoff
    pc, phone = devices
    clock = [50_000]
    monkeypatch.setattr(handoff, "now_ms", lambda: clock[0])
    def send(token, action, **data):
        return client.post("/api/player/handoff", headers=h(token), json=dict(action=action, **data))
    offer = dict(target=PHONE["id"], track=TRACK, position_ms=10)
    key = send(pc, "offer", **offer).json()["id"]
    if stop != "offered":
        send(phone, "ready", id=key, ref="sc:1", duration_ms=1000)
    if stop == "released":
        send(pc, "release", id=key, ref="sc:1", position_ms=15)
    assert send(phone, "status", id=key).json()["phase"] == stop
    clock[0] += 60_001
    assert send(phone, "playing", id=key).json()["phase"] == "expired"
    assert send(pc, "status", id=key).json()["phase"] == "expired"
    new = send(pc, "offer", **offer).json()["id"]
    assert send(phone, "cancel", id=key).status_code == 409
    assert send(phone, "cancel", id=new).json()["phase"] == "cancelled"
    send(pc, "offer", **offer)
    phone = client.post("/api/auth/login", json={"login": "mira", "password": "secret-pass", "device": PHONE}).json()["session"]
    assert send(phone, "inbox").json() == {"phase": "none"}


@pytest.mark.parametrize("reverse", [False, True])
def test_independent_folder_move_and_rename_survive_reconnect(client, devices, reverse, monkeypatch):
    pc, phone = devices
    a = "11111111-2222-4333-8444-555555555555"
    b = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
    prefix = "library.folders.v1."
    initial = {f"name.{a}": "Дорога", f"name.{b}": "Вечер", "playlist.list-1": a}

    def push(token, key, value, ts):
        entry = op(f"folder:{key}:{ts}", "setting", prefix + key, value, ts)
        response = client.post("/api/sync/push", headers=h(token), json={"ops": [entry]})
        assert response.status_code == 200
        assert response.json()["applied"] == [entry["op_id"]]

    for key, value in initial.items():
        push(pc, key, value, 1)
    changes = [(phone, f"name.{a}", "Утром", 3), (pc, f"parent.{a}", b, 2)]
    for edit in changes[::(-1 if reverse else 1)]:
        push(*edit)
    # Ответ потерян. При повторе той же операции связь с подборкой и имя не теряются.
    push(*changes[1])
    monkeypatch.setattr(sync, "PULL_BUDGET", 128)
    for token in devices:
        values, since = {}, 0
        while True:
            page = client.get(f"/api/sync/pull?since={since}", headers=h(token)).json()
            assert page["rev"] > since
            since = page["rev"]
            values.update({row["key"].removeprefix(prefix): row["value"] for row in page["changes"]})
            if not page["more"]:
                break
        assert values == {**initial, f"name.{a}": "Утром", f"parent.{a}": b}
