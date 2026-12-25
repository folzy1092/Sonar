"""`POST /plays/import` (LASTFM_EXIT §3): выгрузка ListenBrainz / Last.fm → plays, сопоставление, повтор не дублирует."""
import json

import pytest
from fastapi.testclient import TestClient

from sonar import plays_import as P
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "PC", "platform": "windows"}
TS = 1_700_000_000


@pytest.fixture(autouse=True)
def fresh_register_limit(monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))


@pytest.fixture
def client(con, tmp_path):
    return TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")


@pytest.fixture
def token(client):
    return client.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]


def jl(*recs):
    return "\n".join(json.dumps(r, ensure_ascii=False) for r in recs).encode()


def rec(i, artist="cowboyclicker", title="zombie"):
    return {"ts": TS + i * 300, "artist": artist, "title": title, "album": "", "mbid": ""}


def post(client, token, body):
    return client.post("/api/plays/import", headers={"Authorization": f"Bearer {token}"}, content=body)


def test_norm_and_ext_ref():
    assert P.norm("Zombie (feat. Kyle)") == P.norm("zombie") == "zombie"
    assert P.norm("Beyoncé") == "beyonce"
    assert P.first_artist("A & B") == "A" and P.first_artist("A feat. B") == "A"
    assert P.first_artist("Lil Nas X") == "Lil Nas X" and P.first_artist("Tyler, The Creator") == "Tyler, The Creator"
    assert P.ext_ref("A", "B") == P.ext_ref("a", "b ") and P.ext_ref("A", "B").startswith("ext:")


def test_parse_line_rejects_junk():
    now = TS + 10_000
    assert P.parse_line(json.dumps(rec(0)), now) == (TS * 1000, "cowboyclicker", "zombie")
    for bad in ("", "{", "[]", json.dumps({"ts": 1, "artist": "a", "title": "b"}), json.dumps({"ts": TS, "artist": "", "title": "b"}),
                json.dumps({"ts": True, "artist": "a", "title": "b"}), json.dumps({"ts": now + 10**6, "artist": "a", "title": "b"})):
        assert P.parse_line(bad, now) is None


def test_import_matches_own_cards_then_ext(client, con, token):
    user_id = con.execute("SELECT id FROM users").fetchone()["id"]
    # Любимый трек в Яндексе и тот же в общем кэше SoundCloud — берём свой
    card = {"kind": "track", "added_at": 1, "track": {"ref": "ym:7", "title": "Zombie", "artist": "Cowboyclicker", "duration_ms": 150000}}
    client.post("/api/sync/push", headers={"Authorization": f"Bearer {token}"},
                json={"ops": [{"op_id": "a", "type": "like", "key": "ym:7", "value": card, "client_ts": 1}]})
    con.execute("INSERT INTO tracks (ref, title, artist, duration_ms) VALUES ('sc:9', 'zombie', 'cowboyclicker', 99000)")
    r = post(client, token, jl(rec(0), rec(1, "Unknown", "Song"), {"ts": "x"}) + b"\n\n")
    assert r.status_code == 200
    assert r.json() == {"read": 3, "added": 2, "matched": 1, "skipped": 0, "bad": 1}
    rows = {x["ref"]: x for x in con.execute("SELECT ref, listened_ms, context FROM plays WHERE user_id = ?", (user_id,))}
    assert rows["ym:7"]["listened_ms"] == 150000 and rows["ym:7"]["context"] == "import"
    ext = P.ext_ref("Unknown", "Song")
    assert rows[ext]["listened_ms"] == P.EST_MS
    assert con.execute("SELECT title FROM tracks WHERE ref = ?", (ext,)).fetchone()["title"] == "Song"


def test_repeat_import_does_not_duplicate_even_if_match_changes(client, con, token):
    body = jl(rec(0), rec(1, "Unknown", "Song"))
    post(client, token, body)
    # между импортами трек стал известен — ref бы сменился, но ключ импорта — время + исполнитель + название
    con.execute("INSERT INTO tracks (ref, title, artist) VALUES ('sc:5', 'Song', 'Unknown')")
    again = post(client, token, body).json()
    assert again["added"] == 0 and again["skipped"] == 2
    assert con.execute("SELECT COUNT(*) FROM plays").fetchone()[0] == 2


def test_skips_play_sonar_already_recorded(client, con, token):
    # живой `POST /plays` карточку в tracks не пишет — трек известен только по Любимым из синка
    card = {"kind": "track", "added_at": 1, "track": {"ref": "sc:1", "title": "zombie", "artist": "cowboyclicker"}}
    client.post("/api/sync/push", headers={"Authorization": f"Bearer {token}"},
                json={"ops": [{"op_id": "a", "type": "like", "key": "sc:1", "value": card, "client_ts": 1}]})
    client.post("/api/plays", headers={"Authorization": f"Bearer {token}"},
                json={"plays": [{"ref": "sc:1", "played_at": TS * 1000 + 60_000, "listened_ms": 90_000}]})
    got = post(client, token, jl(rec(0), rec(10))).json()
    assert got["added"] == 1 and got["skipped"] == 1


def test_api_key_works_and_no_auth_401(client, con, token):
    key = client.post("/api/integrations/api-key", headers={"Authorization": f"Bearer {token}"}).json()["key"]
    assert post(client, key, jl(rec(0))).json()["added"] == 1
    assert client.post("/api/plays/import", content=jl(rec(1))).status_code == 401


def test_large_file_in_batches(client, con, token, monkeypatch):
    monkeypatch.setattr(P, "BATCH", 3)
    got = post(client, token, jl(*[rec(i, f"A{i}", "t") for i in range(10)])).json()
    assert got["added"] == 10 and got["read"] == 10


def test_too_large(client, token, monkeypatch):
    from sonar.api import sync as api_sync
    monkeypatch.setattr(api_sync, "IMPORT_MAX", 10)
    assert post(client, token, jl(rec(0), rec(1))).status_code == 413


def test_huge_line_without_newline_is_bad_not_buffered(client, token, monkeypatch):
    from sonar.api import sync as api_sync
    monkeypatch.setattr(api_sync, "LINE_MAX", 100)
    body = b"x" * 5000 + b"\n" + jl(rec(0))
    got = post(client, token, body).json()
    assert got["added"] == 1 and got["bad"] >= 1


def test_banned_api_key_rejected(client, con, token):
    key = client.post("/api/integrations/api-key", headers={"Authorization": f"Bearer {token}"}).json()["key"]
    con.execute("UPDATE users SET banned = 1")
    assert post(client, key, jl(rec(0))).status_code == 401


def test_bad_content_length(client, token):
    r = client.post("/api/plays/import", headers={"Authorization": f"Bearer {token}", "Content-Length": "abc"}, content=b"")
    assert r.status_code in (400, 422)


def test_import_stops_at_session_change_and_resumes_without_duplicates(client, con, token, monkeypatch):
    from sonar import sessions

    uid = sessions.by_token(con, token).user_id
    save = P.import_batch
    replacement = []

    def save_then_relogin(*args):
        save(*args)
        if not replacement:
            replacement.append(sessions.create(con, uid, sessions.DeviceInfo.parse(PC)))

    monkeypatch.setattr(P, "BATCH", 1)
    monkeypatch.setattr(P, "import_batch", save_then_relogin)
    payload = jl(rec(0), rec(1))
    assert post(client, token, payload).status_code == 401
    assert con.execute("SELECT count(*) FROM plays").fetchone()[0] == 1
    resumed = post(client, replacement[0], payload)
    assert resumed.status_code == 200 and resumed.json()["added"] == 1
    assert con.execute("SELECT count(*) FROM plays").fetchone()[0] == 2
