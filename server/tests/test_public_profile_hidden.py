"""Публичный профиль: скрытый плейлист не виден гостю нигде — ни в списке, ни в витрине, ни в обложках, ни в счётчике,
ни отдельной страницей плейлиста."""
import json

from sonar import public_profile
from sonar.db import now_ms

UID = "u-hide"


def put(con, kind, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                (UID, kind, key, None if value is None else json.dumps(value)))


def card(ref, cover):
    return {"ref": ref, "title": f"трек {ref}", "artist": "Скрытый", "cover_url": cover, "duration_ms": 1000}


def make_user(con):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, banned)"
                " VALUES (?,?,?,?,?,?,0)", (UID, 77, "hid", "hid", "Hid", 1700000000000))
    return con.execute("SELECT * FROM users WHERE id = ?", (UID,)).fetchone()


def fill(con):
    """Открытый плейлист `pl_ok` и четыре скрытых разными способами; у каждого свои обложки."""
    for pid, extra in (("pl_ok", {}), ("pl_priv", {}), ("pl_all", {"hidden": True}), ("pl_member", {})):
        put(con, "playlist", pid, {"name": pid, "hidden": False, "updated_at": 5, **extra})
        put(con, "playlist_item", f"{pid}-1", {"playlist_id": pid, "ref": f"sc:{pid}", "position": 1,
                                                "track": card(f"sc:{pid}", f"https://c/{pid}")})
    put(con, "setting", "privacy.hidden_playlists", ["pl_priv"])
    con.execute("INSERT INTO playlist_collab (playlist_id, user_id, role, added_at) VALUES ('pl_member', ?, 'member', 0)", (UID,))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)",
                (UID, "sc:pl_priv", "Скрытый", now_ms(), 60_000))
    put(con, "setting", "profile.showcase", [{"kind": "playlist", "ref": pid, "title": pid} for pid in
                                             ("pl_ok", "pl_priv", "pl_all", "pl_member")]
        + [{"kind": "track", "ref": "sc:1", "title": "трек"}])


def build(con, viewer=None):
    return public_profile.build(con, con.execute("SELECT * FROM users WHERE id = ?", (UID,)).fetchone(), now_ms(), viewer)


def test_hidden_playlists_are_nowhere_in_public_profile(con):
    make_user(con)
    fill(con)
    p = build(con)
    assert [x["id"] for x in p["playlists"]] == ["pl_ok"], "список"
    assert p["playlist_count"] == 1, "счётчик"
    assert [s["ref"] for s in p["showcase"]] == ["pl_ok", "sc:1"], "витрина: скрытые «от других», из «Все» и чужие совместные уходят"
    assert [a["cover_url"] for a in p["top_artists"]] == [None], "обложка исполнителя не берётся из скрытого плейлиста"
    assert public_profile._covers(con, UID, public_profile._settings(con, UID)) == {"sc:pl_ok": "https://c/pl_ok"}, "обложки"


def test_hidden_playlist_page_is_closed(con):
    make_user(con)
    fill(con)
    for pid in ("pl_priv", "pl_all", "pl_member"):
        assert public_profile.playlist_tracks(con, UID, None, pid) is None, pid
    assert public_profile.playlist_tracks(con, UID, None, "pl_ok")["id"] == "pl_ok"


def test_hidden_playlists_junk_in_setting_does_not_break(con):
    """В настройке мусор (не список, вложенные значения) — профиль всё равно строится."""
    make_user(con)
    fill(con)
    put(con, "setting", "privacy.hidden_playlists", [["x"], {"a": 1}, 5, "pl_priv"])
    put(con, "setting", "profile.showcase", [{"kind": "playlist", "ref": ["bad"], "title": "кривая"},
                                             {"kind": "playlist", "ref": "pl_ok", "title": "ok"}])
    p = build(con)
    assert [s["ref"] for s in p["showcase"]] == ["pl_ok"]
    assert [x["id"] for x in p["playlists"]] == ["pl_ok"]


def test_hidden_playlists_as_json_string_still_hidden(con):
    """Телефон хранит массив строкой (`HiddenPlaylists`): если она дошла до сервера как есть — плейлист всё равно скрыт."""
    make_user(con)
    fill(con)
    put(con, "setting", "privacy.hidden_playlists", json.dumps(["pl_priv"]))
    p = build(con)
    assert [x["id"] for x in p["playlists"]] == ["pl_ok"]
    assert [s["ref"] for s in p["showcase"]] == ["pl_ok", "sc:1"]
    put(con, "setting", "privacy.hidden_playlists", "не json")   # мусор строкой — не падаем, скрытых просто нет
    assert {x["id"] for x in build(con)["playlists"]} == {"pl_ok", "pl_priv"}


def test_public_profile_and_api_import_in_either_order():
    import subprocess
    import sys
    from pathlib import Path

    server = Path(__file__).resolve().parents[1]
    for first, second in (("public_profile", "api"), ("api", "public_profile")):
        subprocess.run(
            [sys.executable, "-c", f"import sonar.{first}; import sonar.{second}"],
            cwd=server, check=True, timeout=30,
        )


def test_playlist_ties_match_mobile_order(con):
    make_user(con)
    put(con, "playlist", "pl", {"name": "Микс"})
    for key, added in [("a", 2), ("c", 1), ("b", 1)]:
        put(con, "playlist_item", key, {"playlist_id": "pl", "position": 1, "added_at": added,
                                        "ref": "sc:" + key, "track": card("sc:" + key, "https://c/" + key)})
    playlist = public_profile.playlist_tracks(con, UID, None, "pl")
    assert [t["ref"] for t in playlist["tracks"]] == ["sc:b", "sc:c", "sc:a"]
    assert build(con)["playlists"][0]["covers"] == playlist["covers"] == ["https://c/b", "https://c/c", "https://c/a"]
