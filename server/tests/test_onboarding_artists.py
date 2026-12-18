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
    return client.put(BASE + "/service", json={"source": source, "connected": connected}, headers=headers)


def test_device_handoff_disconnect_delete_and_legacy(con, tmp_path):
    with TestClient(create_app(con, Settings(data_dir=tmp_path))) as client:
        pc = register(client, "artist1")
        phone = {"Authorization": "Bearer " + client.post("/api/auth/login", json={
            "login": "artist1", "password": "only-a-test", "device": PHONE}).json()["session"]}
        old = register(client, "artist2")
        con.execute("DELETE FROM onboarding_artists WHERE user_id=(SELECT id FROM users WHERE login='artist2')")
        assert client.get(BASE).status_code == 401
        expected = {"status": "legacy", "pendingService": None, "artists": []}
        assert client.get(BASE, headers=old).json() == expected
        assert service(client, old, "sc").json() == expected
        assert client.put(BASE, headers=old, json={"artists": []}).json() == expected
        assert client.get(BASE, headers=pc).json() == {"status": "pending", "pendingService": None, "artists": []}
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
        chosen = {"status": "selected", "pendingService": None, "artists": [A, a2]}
        assert client.put(BASE, headers=phone, json={"artists": [A, a2]}).json() == chosen
        assert service(client, pc, "sp").json() == chosen
        assert client.put(BASE, headers=pc, json={"artists": []}).json() == chosen
        assert client.delete(BASE + "/sc", params={"ref": A["ref"]}, headers=old).json() == expected
        assert client.delete(BASE + "/sc", params={"ref": A["ref"]}, headers=pc).json()["artists"] == [a2]
        removed = client.delete(BASE + "/sc", params={"ref": a2["ref"]}, headers=phone).json()
        assert removed == {"status": "selected", "artists": [], "pendingService": None}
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
        skipped = {"status": "skipped", "artists": [], "pendingService": None}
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
        first, second = race([lambda c: gate.service_changed(c, "u", "sc", True),
                              lambda c: gate.service_changed(c, "u", "ym", True)])
        assert first == second and first["pendingService"] in ("sc", "ym")
        artists = [A if first["pendingService"] == "sc" else B]
        selected, skipped = race([lambda c: gate.decide(c, "u", artists), lambda c: gate.decide(c, "u", [])])
        assert selected == skipped and selected["status"] in ("selected", "skipped")
        assert selected["artists"] == (artists if selected["status"] == "selected" else [])
    finally:
        for c in [db, *writers]:
            c.close()
    again = connect(path)
    try:
        assert gate.state(again, "u") == selected
        assert gate.service_changed(again, "u", "sc", True) == selected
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
    assert gate.service_changed(con, "u", source, True)["pendingService"] == source
    picked = gate.decide(con, "u", [{"ref": ref, "name": "  A  "}])
    assert picked["artists"] == [{"ref": ref, "name": "A", "source": source}]
    assert gate.decide(con, "u", []) == picked
    assert con.total_changes == before + 2  # no fake plays, likes, follows or explicit taste-setting mutations
