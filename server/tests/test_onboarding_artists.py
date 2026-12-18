"""Cross-device starter artists using only synthetic accounts, provider IDs and local SQLite."""
import threading
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient

from sonar import onboarding_artists as gate
from sonar.api import auth as auth_api
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app

BASE = "/api/onboarding/artists"
A = {"ref": "sca:523", "name": "Artist A", "source": "sc"}
B = {"ref": "yma:856", "name": "Artist B", "source": "ym"}
PC = {"id": "test-pc", "name": "Windows", "platform": "windows"}
PHONE = {"id": "test-ios", "name": "iPhone", "platform": "ios"}


@pytest.fixture(autouse=True)
def fresh_registration_limits(monkeypatch):
    monkeypatch.setattr(auth_api, "_register_limit", auth_api.RateLimit(limit=20, window_s=3600))


def register(client, login):
    result = client.post("/api/auth/register", json={"login": login, "password": "only-a-test", "device": PC})
    assert result.status_code in (200, 201)
    return {"Authorization": "Bearer " + result.json()["session"]}


def service(client, headers, source, connected=True):
    revision = client.get(BASE, headers=headers).json()["serviceGenerations"].get(source, 0)
    return client.put(BASE + "/service", json={"source": source, "connected": connected, "expectedGeneration": revision}, headers=headers)


def test_device_handoff_disconnect_delete_and_legacy(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        pc = register(client, "artist1")
        phone = {"Authorization": "Bearer " + client.post("/api/auth/login", json={
            "login": "artist1", "password": "only-a-test", "device": PHONE}).json()["session"]}
        old = register(client, "artist2")
        con.execute("DELETE FROM onboarding_artists WHERE user_id=(SELECT id FROM users WHERE login='artist2')")
        assert client.get(BASE).status_code == 401
        expected = {"status": "legacy", "connectionGeneration": None, "serviceGenerations": {}, "pendingService": None, "artists": []}
        assert client.get(BASE, headers=old).json() == expected
        assert service(client, old, "sc").json() == expected
        assert client.put(BASE, headers=old, json={"artists": []}).json() == expected
        assert client.get(BASE, headers=pc).json() == {"status": "pending", "connectionGeneration": None, "serviceGenerations": {}, "pendingService": None, "artists": []}
        assert client.put(BASE, headers=pc, json={"artists": [A]}).status_code == 409
        # A regular credentials sync isn't a successful interactive login signal.
        assert client.put("/api/services/credentials", headers=pc, json={"yandex": {"token": "synthetic"}}).status_code == 204
        assert client.get(BASE, headers=phone).json()["pendingService"] is None
        assert service(client, pc, "sc").json()["pendingService"] == "sc"
        assert service(client, phone, "ym").json()["pendingService"] == "sc"
        assert service(client, pc, "sc").json()["pendingService"] == "sc"
        assert client.delete("/api/services/sc", headers=pc).status_code == 204
        assert client.get(BASE, headers=phone).json()["pendingService"] == "ym"
        assert client.put(BASE, headers=phone, json={"artists": [A]}).status_code == 409
        assert client.put("/api/services/credentials", headers=phone, json={"yandex": None}).status_code == 204
        assert client.get(BASE, headers=pc).json()["pendingService"] is None
        assert service(client, phone, "sc").json()["pendingService"] == "sc"
        a2 = {**A, "ref": "sca:729", "name": "Artist 2"}
        chosen = {"status": "selected", "connectionGeneration": None, "serviceGenerations": {}, "pendingService": None, "artists": [A, a2]}
        assert client.put(BASE, headers=phone, json={"artists": [A, a2], "connectionGeneration": client.get(BASE, headers=phone).json()["connectionGeneration"]}).json() == chosen
        assert service(client, pc, "sp").json() == chosen
        assert client.put(BASE, headers=pc, json={"artists": []}).json() == chosen
        assert client.delete(BASE + "/sc", params={"ref": A["ref"]}, headers=old).json() == expected
        assert client.delete(BASE + "/sc", params={"ref": A["ref"]}, headers=pc).json()["artists"] == [a2]
        removed = client.delete(BASE + "/sc", params={"ref": a2["ref"]}, headers=phone).json()
        assert removed == {"status": "selected", "connectionGeneration": None, "serviceGenerations": {}, "artists": [], "pendingService": None}
        assert client.get(BASE, headers=pc).json() == removed


def test_skip_without_service_and_atomic_validation(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        headers = register(client, "artist3")
        for payload in [{"source": [], "connected": True}, {"source": "sp", "connected": 1}, {"token": "test"}]:
            assert client.put(BASE + "/service", headers=headers, json=payload).status_code == 400
        for artists in [None, "x", [A, A], [dict(A, ref="sc:123")], [dict(A, ref="sca:0")], [dict(A, source="ym")],
                        [dict(A, name=" ")], [dict(A, name="X"*201)], [dict(A, source=[])], [dict(A, avatar="unused")], [A]*3]:
            assert client.put(BASE, headers=headers, json={"artists": artists}).status_code == 400
        assert client.get(BASE, headers=headers).json()["status"] == "pending"
        skipped = {"status": "skipped", "connectionGeneration": None, "serviceGenerations": {}, "artists": [], "pendingService": None}
        assert client.put(BASE, headers=headers, json={"artists": []}).json() == skipped
        assert service(client, headers, "sc").json() == skipped
        assert client.put(BASE, headers=headers, json={"artists": [A]}).json() == skipped


def test_two_writers_first_service_and_first_terminal_decision_survive_reopen(tmp_path):
    path = tmp_path / "synthetic.sqlite"
    db = connect(path)
    db.execute("INSERT INTO users (id,number,login,username,display_name,created_at) VALUES ('u',1,'u','u','U',1)")
    db.execute("INSERT INTO onboarding_artists (user_id) VALUES ('u')")
    writers = [connect(path), connect(path)]
    def race(fns):
        barrier = threading.Barrier(2)
        def run(db, fn):
            barrier.wait(timeout=5)
            return fn(db)
        with ThreadPoolExecutor(max_workers=2) as pool:
            jobs = [pool.submit(run, db, fn) for db, fn in zip(writers, fns)]
            return [job.result(timeout=10) for job in jobs]
    try:
        first, second = race([lambda c: gate.service_changed(c, "u", "sc", True, 0),
                              lambda c: gate.service_changed(c, "u", "ym", True, 0)])
        assert first["pendingService"] == second["pendingService"] and first["pendingService"] in ("sc", "ym")
        artists = [A if first["pendingService"] == "sc" else B]
        selected, skipped = race([lambda c: gate.decide(c, "u", artists, first["connectionGeneration"]), lambda c: gate.decide(c, "u", [])])
        assert selected == skipped and selected["status"] in ("selected", "skipped")
        assert selected["artists"] == (artists if selected["status"] == "selected" else [])
    finally:
        for c in [db, *writers]:
            c.close()
    again = connect(path)
    try:
        assert gate.state(again, "u") == selected
        assert gate.service_changed(again, "u", "sc", True, 0) == selected
        again.execute("DELETE FROM users WHERE id='u'")
        assert again.execute("SELECT COUNT(*) FROM onboarding_artists").fetchone()[0] == 0
    finally:
        again.close()


@pytest.mark.parametrize(("source", "ref"), [("sc", "sca:13"), ("ym", "yma:177"), ("sp", "spa:0123456789abcdefghijkL"),
                                           ("yt", "yta:UCx_test-example")])
def test_provider_ref_roundtrip_leaves_other_preferences_untouched(con, source, ref):
    con.execute("INSERT INTO users (id,number,login,username,display_name,created_at) VALUES ('u',1,'u','u','U',1)")
    con.execute("INSERT INTO onboarding_artists (user_id) VALUES ('u')")
    before = con.total_changes
    with pytest.raises(gate.InvalidSelection):
        gate.decide(con, "u", [{"ref": ref, "name": "\ud800"}])
    assert gate.state(con, "u")["pendingService"] is None
    assert gate.service_changed(con, "u", source, True, 0)["pendingService"] == source
    picked = gate.decide(con, "u", [{"ref": ref, "name": "  A  "}], 1)
    assert picked["artists"] == [{"ref": ref, "name": "A", "source": source}]
    assert gate.decide(con, "u", []) == picked
    assert con.total_changes == before + 2  # no fake plays, likes, follows or explicit taste-setting mutations


def test_stale_same_source_account_and_out_of_order_login_cannot_rearm(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        one = register(client, "twoconnections")
        two = {"Authorization": "Bearer " + client.post("/api/auth/login", json={
            "login": "twoconnections", "password": "only-a-test", "device": PHONE}).json()["session"]}
        def update(headers, connected, rev):
            return client.put(BASE + "/service", json={"source":"sc", "connected":connected, "expectedGeneration":rev}, headers=headers)
        # One client has begun login at rev 0, while the other explicitly abandons the connection.
        assert update(two, False, 0).json()["serviceGenerations"]["sc"] == 1
        assert update(one, True, 0).status_code == 409
        assert client.get(BASE, headers=one).json()["pendingService"] is None
        first = update(one, True, 1).json()["connectionGeneration"]
        assert first == 2
        assert update(two, False, first).status_code == 200
        second = update(two, True, first + 1).json()["connectionGeneration"]
        assert second == 4
        # The source stayed SoundCloud but the selected IDs were from the old provider login.
        for stale in (first, None, True, "4"):
            assert client.put(BASE, headers=one, json={"artists":[A], "connectionGeneration":stale}).status_code == 409
        assert update(one, False, first).status_code == 409
        assert client.get(BASE, headers=one).json()["connectionGeneration"] == second
        assert client.put(BASE, headers=two, json={"artists":[A], "connectionGeneration":second}).json()["status"] == "selected"
        assert client.put(BASE, headers=one, json={"artists":[]}).json()["artists"] == [A]

def test_repeated_login_invalidates_picker_but_not_other_source(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        head = register(client, "replaceaccount")
        assert service(client, head, "sc").json()["connectionGeneration"] == 1
        assert service(client, head, "ym").json()["connectionGeneration"] == 1
        assert service(client, head, "sc").json()["connectionGeneration"] == 2
        assert client.put(BASE, headers=head, json={"artists":[A], "connectionGeneration":1}).status_code == 409
        assert client.put(BASE, headers=head, json={"artists":[]}).json()["status"] == "skipped"


def test_real_credential_removal_invalidates_inflight_confirmation_without_an_active_picker(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        head = register(client, "droppedtoken")
        assert client.put("/api/services/credentials",headers=head,json={"yandex":{"token":"synthetic"}}).status_code == 204
        assert client.delete("/api/services/ym",headers=head).status_code == 204
        # The obsolete initially-dispatched callback may arrive after the ordinary credentials removal.
        data = {"source":"ym", "connected":True, "expectedGeneration":0}
        assert client.put(BASE + "/service",headers=head,json=data).status_code == 409
        assert client.get(BASE,headers=head).json()["pendingService"] is None
        # Idempotent removal of a non-existent credential does not spuriously burn more generations.
        assert client.delete("/api/services/ym",headers=head).status_code == 204
        assert client.get(BASE,headers=head).json()["serviceGenerations"]["ym"] == 1
