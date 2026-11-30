"""Совместные плейлисты (API.md «Совместные плейлисты», sonar/collab.py): приглашение только другу и только владельцем,
правки треков раздаются всем с added_by, переименовать может только владелец, выход и удаление."""
import pytest
from fastapi.testclient import TestClient

from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

DEV = {"id": "d1", "name": "PC", "platform": "windows"}


@pytest.fixture(autouse=True)
def fresh_limits(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=100, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


def h(tok):
    return {"Authorization": f"Bearer {tok}"}


@pytest.fixture
def tok(client):
    out = {}
    for name in ("mira", "kostya", "lev"):
        out[name] = client.post("/api/auth/register", json={"login": name, "password": "secret-pass", "device": {**DEV, "id": name}}).json()["session"]
    return out


def befriend(client, tok, a, b):
    rid = client.post("/api/friends/requests", headers=h(tok[a]), json={"username": b}).json()["request_id"]
    client.post(f"/api/friends/requests/{rid}/accept", headers=h(tok[b]))


_n = [0]


def push(client, t, kind, key, value):
    _n[0] += 1
    return client.post("/api/sync/push", headers=h(t), json={"ops": [{"op_id": f"o{_n[0]}", "type": kind, "key": key, "value": value, "client_ts": _n[0]}]})


def rows(client, t, kind):
    return {c["key"]: c["value"] for c in client.get("/api/sync/pull?since=0", headers=h(t)).json()["changes"] if c["type"] == kind}


PL = {"name": "Микс", "hidden": False, "source_ref": None, "created_at": 1, "updated_at": 1}


@pytest.fixture
def shared(client, tok):
    befriend(client, tok, "mira", "kostya")
    push(client, tok["mira"], "playlist", "pl_1", PL)
    push(client, tok["mira"], "playlist_item", "pi_1", {"playlist_id": "pl_1", "ref": "sc:1", "position": 1, "added_at": 1})
    r = client.post("/api/playlists/pl_1/collaborators", headers=h(tok["mira"]), json={"username": "kostya"})
    assert r.status_code == 200, r.text
    return r.json()


def test_invite_copies_playlist_and_members(client, tok, shared):
    assert shared["owner"]["username"] == "mira" and [m["username"] for m in shared["collaborators"]] == ["kostya"]
    pl = rows(client, tok["kostya"], "playlist")["pl_1"]
    assert pl["name"] == "Микс" and pl["owner"]["username"] == "mira"
    item = rows(client, tok["kostya"], "playlist_item")["pi_1"]
    assert item["ref"] == "sc:1" and item["added_by"] == "mira"


def test_invite_rules(client, tok, shared):
    assert client.post("/api/playlists/pl_1/collaborators", headers=h(tok["kostya"]), json={"username": "lev"}).json()["error"]["code"] == "not_owner"
    assert client.post("/api/playlists/pl_1/collaborators", headers=h(tok["mira"]), json={"username": "lev"}).json()["error"]["code"] == "not_friends"
    assert client.post("/api/playlists/pl_1/collaborators", headers=h(tok["mira"]), json={"username": "kostya"}).json()["error"]["code"] == "already"
    assert client.post("/api/playlists/pl_x/collaborators", headers=h(tok["mira"]), json={"username": "kostya"}).status_code == 404


def test_member_adds_track_everyone_gets_it_with_added_by(client, tok, shared):
    push(client, tok["kostya"], "playlist_item", "pi_2", {"playlist_id": "pl_1", "ref": "ym:2", "position": 2, "added_at": 2})
    mine = rows(client, tok["mira"], "playlist_item")
    assert mine["pi_2"]["added_by"] == "kostya"
    # убрал — у всех убрано
    push(client, tok["kostya"], "playlist_item", "pi_2", None)
    assert rows(client, tok["mira"], "playlist_item")["pi_2"] is None


def test_only_owner_renames(client, tok, shared):
    push(client, tok["kostya"], "playlist", "pl_1", {**PL, "name": "Чужое"})
    assert rows(client, tok["kostya"], "playlist")["pl_1"]["name"] == "Микс"   # откатили
    push(client, tok["mira"], "playlist", "pl_1", {**PL, "name": "Новое"})
    assert rows(client, tok["kostya"], "playlist")["pl_1"]["name"] == "Новое"


def test_leave_and_owner_delete(client, tok, shared):
    push(client, tok["kostya"], "playlist_item", "pi_2", {"playlist_id": "pl_1", "ref": "ym:2", "position": 2, "added_at": 2})
    r = client.delete("/api/playlists/pl_1/collaborators/kostya", headers=h(tok["kostya"]))
    assert r.status_code == 200 and r.json()["collaborators"] == []
    assert rows(client, tok["kostya"], "playlist")["pl_1"] is None
    assert rows(client, tok["mira"], "playlist_item")["pi_2"]["added_by"] == "kostya"   # его треки остаются
    assert rows(client, tok["mira"], "playlist")["pl_1"]["collaborators"] == []
    # снова позвать и удалить плейлист владельцем — у участника он пропадает
    client.post("/api/playlists/pl_1/collaborators", headers=h(tok["mira"]), json={"username": "kostya"})
    push(client, tok["mira"], "playlist", "pl_1", None)
    assert rows(client, tok["kostya"], "playlist")["pl_1"] is None
    assert rows(client, tok["mira"], "playlist")["pl_1"] is None


def test_remove_rules(client, tok, shared):
    befriend(client, tok, "mira", "lev")
    client.post("/api/playlists/pl_1/collaborators", headers=h(tok["mira"]), json={"username": "lev"})
    assert client.delete("/api/playlists/pl_1/collaborators/lev", headers=h(tok["kostya"])).json()["error"]["code"] == "not_owner"
    assert client.delete("/api/playlists/pl_1/collaborators/mira", headers=h(tok["mira"])).json()["error"]["code"] == "owner"
    assert client.delete("/api/playlists/pl_1/collaborators/lev", headers=h(tok["mira"])).status_code == 200


def test_cannot_hijack_someone_elses_playlist_by_id(client, tok):
    befriend(client, tok, "mira", "kostya")
    push(client, tok["kostya"], "playlist", "pl_v", {**PL, "name": "Мой"})
    push(client, tok["kostya"], "playlist_item", "pi_v", {"playlist_id": "pl_v", "ref": "sc:9", "position": 1, "added_at": 1})
    push(client, tok["mira"], "playlist", "pl_v", {**PL, "name": "Захвачен"})
    r = client.post("/api/playlists/pl_v/collaborators", headers=h(tok["mira"]), json={"username": "kostya"})
    assert r.status_code == 409 and r.json()["error"]["code"] == "conflict"
    assert rows(client, tok["kostya"], "playlist")["pl_v"]["name"] == "Мой"
    assert rows(client, tok["kostya"], "playlist_item")["pi_v"]["ref"] == "sc:9"


def test_stranger_push_and_fake_added_by(client, tok, shared):
    # не участник пишет трек в чужой плейлист — до владельца не доходит
    push(client, tok["lev"], "playlist_item", "pi_x", {"playlist_id": "pl_1", "ref": "sc:666", "position": 9, "added_at": 9})
    assert "pi_x" not in rows(client, tok["mira"], "playlist_item")
    # подделанный added_by участника сервер перезаписывает
    push(client, tok["kostya"], "playlist_item", "pi_3", {"playlist_id": "pl_1", "ref": "sc:3", "position": 3, "added_at": 3, "added_by": "mira"})
    assert rows(client, tok["mira"], "playlist_item")["pi_3"]["added_by"] == "kostya"


def test_member_delete_is_leave_and_tracks_stay(client, tok, shared):
    push(client, tok["kostya"], "playlist_item", "pi_2", {"playlist_id": "pl_1", "ref": "ym:2", "position": 2, "added_at": 2})
    push(client, tok["kostya"], "playlist", "pl_1", None)
    assert rows(client, tok["mira"], "playlist")["pl_1"]["collaborators"] == []
    assert rows(client, tok["mira"], "playlist_item")["pi_2"]["ref"] == "ym:2"


def test_block_drops_member_and_profile_hides_member_copy(client, tok, shared, con):
    # у участника чужой плейлист в профиле не светится
    p = client.get("/api/public/users/kostya").json()
    assert not p["playlists"]
    client.post("/api/users/kostya/block", headers=h(tok["mira"]))
    assert rows(client, tok["kostya"], "playlist")["pl_1"] is None
    assert rows(client, tok["mira"], "playlist")["pl_1"]["collaborators"] == []
