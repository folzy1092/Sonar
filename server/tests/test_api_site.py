"""Этап 6 (SERVER_PROMPT): сайт из корня сервера, профиль `/@username` и история статуса для сайта."""
import base64
import io
import itertools
import json
import re
import time

import pytest
from fastapi.testclient import TestClient

from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import IMMUTABLE, NO_CACHE, create_app

DAY = 86400_000
_numbers = itertools.count(1)


@pytest.fixture
def site(tmp_path):
    root = tmp_path / "site"
    (root / "_astro").mkdir(parents=True)
    (root / "faq").mkdir()
    (root / "index.html").write_text("<h1>главная</h1>", encoding="utf-8")
    (root / "404.html").write_text("<h1>нет такой</h1>", encoding="utf-8")
    (root / "faq" / "index.html").write_text("<h1>faq</h1>")
    (root / "_astro" / "app.abc123.js").write_text("console.log(1)")
    (root / "favicon.svg").write_text("<svg/>")
    return root


@pytest.fixture
def client(con, tmp_path, site):
    data = tmp_path / "data"
    data.mkdir()
    return TestClient(create_app(con, Settings(data_dir=data), site=site), base_url="http://testserver")


def add_user(con, username, banned=0):
    n = next(_numbers)
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, banned)"
                " VALUES (?,?,?,?,?,?,?)", (f"u{n}", n, username, username, username.title(), 1700000000000, banned))


def test_public_profile_header(client, con):
    add_user(con, "mira")
    add_user(con, "evil", banned=1)
    r = client.get("/api/public/users/@mira")
    assert r.status_code == 200 and r.headers["cache-control"].startswith("public")
    assert r.json() == {"username": "mira", "display_name": "Mira", "number": r.json()["number"],
                        "avatar_url": None, "created_at": 1700000000000, "now": r.json()["now"],
                        "now_playing": None, "last_played": None, "stats": None,
                        "top_artists": [], "likes": None, "playlists": None, "playlist_count": 0, "showcase": [],
                        "friends": None, "mutual": None, "listening_rhythm": None, "top_tracks": [], "deep": False,
                        "look": {"layout": "avatar", "status": "", "bio": "", "links": [], "banner_url": None,
                                 "background_url": None},
                        "private": []}, "пустой профиль — пустые разделы, а не нули"
    for nope in ("evil", "ghost"):
        r = client.get(f"/api/public/users/{nope}")
        assert r.status_code == 404 and r.json()["error"]["code"] == "not_found"


def put_row(con, uid, kind, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                (uid, kind, key, None if value is None else json.dumps(value)))


def card(ref, title, cover=None, ms=0):
    return {"ref": ref, "title": title, "artist": "одиссея", "cover_url": cover, "duration_ms": ms}


def user_id(con, username):
    add_user(con, username)
    return con.execute("SELECT id FROM users WHERE username = ?", (username,)).fetchone()["id"]


def fill_profile(con, uid):
    now = now_ms()
    for i, (artist, days_ago) in enumerate([("одиссея", 0), ("одиссея", 1), ("ссш", 1), ("одиссея", 2), ("ссш", 9)]):
        con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)",
                    (uid, f"sc:{i % 3}", artist, now - days_ago * DAY, 60_000))
    put_row(con, uid, "like", "sc:1", {"kind": "track", "added_at": 1, "track": card("sc:1", "старый", ms=1000)})
    put_row(con, uid, "like", "sc:2", {"kind": "track", "added_at": 5,
                                       "track": card("sc:2", "новый", "https://i1.sndcdn.com/a.jpg")})
    put_row(con, uid, "like", "sc:3", None)
    put_row(con, uid, "like", "ar:1", {"kind": "artist", "added_at": 9})
    put_row(con, uid, "playlist", "pl_a", {"name": "Ночь", "hidden": False, "updated_at": 10})
    put_row(con, uid, "playlist", "pl_b", {"name": "Скрыт", "hidden": True, "updated_at": 20})
    put_row(con, uid, "playlist", "pl_c", {"name": "Личный", "hidden": False, "updated_at": 30})
    for i, pos in enumerate([2, 1, 3]):
        put_row(con, uid, "playlist_item", f"it{i}", {"playlist_id": "pl_a", "ref": f"sc:{i}", "position": pos,
                                                       "track": card(f"sc:{i}", "т", f"https://c/{i % 2}", 1000)})
    put_row(con, uid, "setting", "privacy.hidden_playlists", ["pl_c"])
    con.execute("INSERT INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?,1,?,?)",
                (uid, now, json.dumps({"ref": "sc:2", "is_playing": True, "position_ms": 1000, "client_ts": now,
                                       "track": {"title": "новый", "artist": "одиссея", "duration_ms": 93000}})))


def test_public_profile_full(client, con):
    fill_profile(con, user_id(con, "nika"))
    p = client.get("/api/public/users/nika").json()
    playing = p["now_playing"]
    assert {k: playing[k] for k in ("ref", "title", "artist", "cover_url", "duration_ms", "position_ms")} == {
        "ref": "sc:2", "title": "новый", "artist": "одиссея", "cover_url": None, "duration_ms": 93000, "position_ms": 1000}
    assert abs(p["now"] - playing["updated_at"]) < 5000, "позицию сайт досчитывает от времени снимка по часам сервера"
    assert p["last_played"] is None and p["avatar_url"] is None
    assert p["stats"] == {"plays": 5, "total_ms": 300_000, "tracks": 3, "artists": 2, "streak_days": 3}
    assert p["top_artists"] == [
        {"name": "одиссея", "plays": 3, "avatar_url": None, "cover_url": "https://c/0", "ref": None},
        {"name": "ссш", "plays": 2, "avatar_url": None, "cover_url": "https://c/1", "ref": None},
    ], "обложка исполнителя — от его самого слушаемого трека с известной обложкой"
    assert p["likes"]["count"] == 2, "артист и удалённый лайк не считаются"
    assert [t["title"] for t in p["likes"]["tracks"]] == ["новый", "старый"]
    assert p["likes"]["tracks"][1]["cover_url"] is None and p["likes"]["tracks"][0]["duration_ms"] is None
    assert p["playlist_count"] == 1, "скрытый и спрятанный от всех не видны"
    assert p["playlists"] == [{"id": "pl_a", "name": "Ночь", "track_count": 3, "duration_ms": 3000,
                               "covers": ["https://c/1", "https://c/0"]}]
    assert p["private"] == []


def test_public_profile_rhythm_top_tracks_and_deep(client, con):
    """COMMUNITY Э5: ритм за 30 дней (минуты, сегодня — последний), топ недели с обложками, значок Deep."""
    uid = user_id(con, "rhy")
    fill_profile(con, uid)
    con.execute("INSERT INTO tracks (ref, title, artist, artwork_url) VALUES ('sc:0', 'первый', 'одиссея', 'https://c/t0')")
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms, context) VALUES (?,?,?,?,?,?)",
                (uid, "sc:0", "одиссея", now_ms() + 1, 600_000, "import"))  # +1: не совпасть по времени с fill_profile
    p = client.get("/api/public/users/rhy").json()
    r = p["listening_rhythm"]
    assert len(r) == 30 and r[-1] == 1 and r[-2] == 2 and r[-3] == 1, "импорт истории в ритм не идёт"
    assert sum(r) == 5 and r[-10] == 1, "импортные 10 минут не считаются"
    assert [(t["ref"], t["plays"]) for t in p["top_tracks"]] == [("sc:0", 2), ("sc:1", 1), ("sc:2", 1)], \
        "за неделю, без импорта; карточка — из треков или лайков"
    assert p["top_tracks"][0]["cover_url"] == "https://c/t0"
    assert p["deep"] is False
    con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, amount, note, created_at)"
                " VALUES (?, 'ping', 'paid', 'admin', 0, ?, 0, '', 0)", (uid, now_ms() + DAY))
    assert client.get("/api/public/users/rhy").json()["deep"] is True
    put_row(con, uid, "setting", "privacy.stats", "friends")
    p = client.get("/api/public/users/rhy").json()
    assert p["listening_rhythm"] is None and p["top_tracks"] == [], "ритм и топ — только при открытой статистике"


def test_chart_pick_for_404(client, con):
    from sonar import charts
    charts._cache = None
    assert client.get("/api/public/charts/pick").status_code == 204, "чартов нет — пусто, сайт показывает просто 404"
    uid = user_id(con, "pick")
    con.execute("INSERT INTO tracks (ref, title, artist, artwork_url) VALUES ('sc:9', 'зомби', 'A', 'https://c/z')")
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)",
                (uid, "sc:9", "A", now_ms(), 60_000))
    charts._cache = None
    r = client.get("/api/public/charts/pick")
    assert r.status_code == 200 and r.headers["cache-control"].startswith("public")
    assert r.json() == {"track": {"ref": "sc:9", "title": "зомби", "artist": "A", "cover_url": "https://c/z", "duration_ms": None}}
    charts._cache = None


def test_artist_cover_does_not_leak_hidden_sections(client, con):
    """Обложка исполнителя — только из открытого гостю: скрытые Любимые и спрятанный плейлист в неё не попадают."""
    uid = user_id(con, "shy")
    fill_profile(con, uid)
    put_row(con, uid, "setting", "privacy.hidden_playlists", ["pl_a"])
    top = client.get("/api/public/users/shy").json()["top_artists"]
    assert [a["cover_url"] for a in top] == [None, "https://i1.sndcdn.com/a.jpg"], "остался только лайк sc:2 у «ссш»"
    put_row(con, uid, "setting", "privacy.likes", "friends")
    assert [a["cover_url"] for a in client.get("/api/public/users/shy").json()["top_artists"]] == [None, None]
    con.execute("INSERT INTO tracks (ref, title, artist, artwork_url) VALUES ('sc:0', 'т', 'одиссея', 'https://c/pub')")
    assert client.get("/api/public/users/shy").json()["top_artists"][0]["cover_url"] == "https://c/pub", "общая таблица треков"


def test_public_profile_respects_privacy(client, con):
    uid = user_id(con, "ghosty")
    fill_profile(con, uid)
    for key in ("now_playing", "stats", "likes", "playlists"):
        put_row(con, uid, "setting", f"privacy.{key}", "nobody" if key == "stats" else "friends")
    put_row(con, uid, "setting", "profile.showcase", [{"kind": "playlist", "ref": "pl_a", "title": "Ночь"},
                                                      {"kind": "track", "ref": "sc:2", "title": "новый"}])
    p = client.get("/api/public/users/ghosty").json()
    assert p["private"] == ["now_playing", "stats", "likes", "playlists"]
    assert p["now_playing"] is None and p["stats"] is None and p["likes"] is None and p["playlists"] is None
    assert p["last_played"] is None, "«последнее» прячется вместе с «сейчас слушает»"
    assert p["top_artists"] == [] and p["playlist_count"] == 0
    assert [s["ref"] for s in p["showcase"]] == ["sc:2"], "плейлист в витрине прячется вместе с плейлистами"


def test_public_profile_stale_player_is_not_now_playing(client, con):
    uid = user_id(con, "sleepy")
    old = now_ms() - 10 * 60_000
    con.execute("INSERT INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?,1,?,?)",
                (uid, old, json.dumps({"ref": "sc:1", "is_playing": True, "client_ts": old, "track": {"title": "x"}})))
    p = client.get("/api/public/users/sleepy").json()
    assert p["now_playing"] is None
    assert p["last_played"] == {"at": old, "track": {"ref": "sc:1", "title": "x", "artist": "", "cover_url": None,
                                                     "duration_ms": None}}


PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 40


def data_url(kind, raw):
    return f"data:image/{kind};base64,{base64.b64encode(raw).decode()}"


def test_status_exposes_only_aggregate_user_data(client, con):
    put_row(con, user_id(con, "pic"), "setting", "profile.avatar", data_url("png", PNG))
    response = client.get("/api/status")
    assert response.status_code == 200
    assert response.json()["users"] >= 1
    assert "avatars" not in response.json()
    assert "/api/public/users/" not in response.text


def test_home_counter_is_a_single_number(client, con):
    put_row(con, user_id(con, "listener"), "setting", "profile.avatar", data_url("png", PNG))
    response = client.get("/api/status/users?avatars=1&limit=1000")
    assert response.status_code == 200
    assert response.json() == {"users": client.get("/api/status").json()["users"]}
    assert type(response.json()["users"]) is int and response.json()["users"] > 0
    assert response.headers["Cache-Control"] == "public, max-age=30"
    user_id(con, "newlistener")
    assert client.get("/api/status/users").json() == response.json()


def test_no_anonymous_directory_or_avatar_list(client, con):
    put_row(con, user_id(con, "anonymous-listener"), "setting", "profile.avatar", data_url("png", PNG))
    for path in ("/api/public/users", "/api/public/users/", "/api/public/avatars", "/api/public/avatars/"):
        response = client.get(path)
        assert response.status_code == 404
        assert "anonymous-listener" not in response.text
    for path in ("/api/users/search?q=anonymous", "/api/friends", "/api/community/listeners"):
        response = client.get(path)
        assert response.status_code == 401
        assert "anonymous-listener" not in response.text


def test_public_avatar_from_profile_setting(client, con):
    uid = user_id(con, "pic")
    assert client.get("/api/public/users/pic").json()["avatar_url"] is None
    assert client.get("/api/public/users/pic/avatar").status_code == 404
    put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    url = client.get("/api/public/users/pic").json()["avatar_url"]
    assert re.fullmatch(r"https://try-sonar\.ru/api/public/avatars/[A-Za-z0-9_-]{32}", url)
    r = client.get(url.removeprefix("https://try-sonar.ru"))
    assert r.status_code == 200 and r.content == PNG and r.headers["content-type"] == "image/png"
    assert r.headers["cache-control"] == "public, max-age=300" and r.headers["x-content-type-options"] == "nosniff"
    assert client.get("/api/public/users/pic").json()["avatar_url"] == url
    # Старый URL не раздаёт картинку без перенаправления, и перенаправление не кэшируется.
    legacy = client.get("/api/public/users/pic/avatar?v=old", follow_redirects=False)
    assert legacy.status_code == 307 and legacy.headers["cache-control"] == "no-store"
    assert legacy.headers["location"] == url.removeprefix("https://try-sonar.ru")
    webp = b"RIFF\x10\x00\x00\x00WEBPVP8 " + b"\x00" * 16
    put_row(con, uid, "setting", "profile.avatar", data_url("webp", webp))
    con.execute("UPDATE sync_rows SET rev=2 WHERE user_id=? AND type='setting' AND key='profile.avatar'", (uid,))
    assert client.get(url.removeprefix("https://try-sonar.ru")).status_code == 404
    new = client.get("/api/public/users/pic").json()["avatar_url"]
    assert new != url and client.get("/api/public/users/@pic/avatar").headers["content-type"] == "image/webp"
    # A → B → A: вновь загруженная A не оживляет старую ссылку.
    put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    con.execute("UPDATE sync_rows SET rev=3 WHERE user_id=? AND type='setting' AND key='profile.avatar'", (uid,))
    assert client.get(url.removeprefix("https://try-sonar.ru")).status_code == 404
    assert client.get("/api/public/users/pic").json()["avatar_url"] not in (url, new)


def test_opaque_avatar_token_distinct_and_revocable(client, con):
    from sonar import friends, profile_look
    a, b = user_id(con, "alice"), user_id(con, "bob")
    for uid in (a, b):
        put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    urls = profile_look.avatar_urls(con, {a: "alice", b: "bob"})
    assert urls[a] != urls[b]  # совпадающее изображение не раскрывает общее значение / владельца
    for uid, nick in ((a, "alice"), (b, "bob")):
        row = con.execute("SELECT id, username, display_name FROM users WHERE id=?", (uid,)).fetchone()
        assert friends.member(con, row)["avatar_url"] == urls[uid]
        assert client.get(f"/api/public/users/{nick}").json()["avatar_url"] == urls[uid]
        assert client.get(urls[uid].removeprefix("https://try-sonar.ru")).content == PNG
    assert client.get("/api/public/avatars/" + "0" * 32).status_code == 404
    con.execute("UPDATE users SET banned=1 WHERE id=?", (a,))
    assert client.get(urls[a].removeprefix("https://try-sonar.ru")).status_code == 404
    put_row(con, b, "setting", "profile.avatar", None)
    assert client.get(urls[b].removeprefix("https://try-sonar.ru")).status_code == 404
    assert client.get("/api/public/users/bob").json()["avatar_url"] is None
    con.execute("DELETE FROM users WHERE id=?", (b,))
    assert con.execute("SELECT 1 FROM public_avatar_links WHERE user_id=?", (b,)).fetchone() is None


def test_opaque_avatar_stale_read_and_warm_bulk_lookup(con):
    from sonar import profile_look
    members = {user_id(con, nick): nick for nick in ("pic-a", "pic-b", "pic-c", "pic-d")}
    for uid in members:
        put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    urls = profile_look.avatar_urls(con, members)
    queries = []
    con.set_trace_callback(queries.append)
    try:
        assert profile_look.avatar_urls(con, members) == urls
    finally:
        con.set_trace_callback(None)
    # Метаданные токенов в том же SELECT, что и метаданные sync_rows; нет отдельного запроса на каждого.
    assert sum(q.lstrip().upper().startswith("SELECT") for q in queries) == 1
    assert sum("public_avatar_links" in q for q in queries) == 1
    assert not any(q.lstrip().upper().startswith("INSERT") for q in queries)
    uid = next(iter(members))
    old = profile_look.image(con, uid, "avatar")
    con.execute("UPDATE sync_rows SET rev=2 WHERE user_id=? AND type='setting' AND key='profile.avatar'", (uid,))
    new = profile_look.avatar_url(con, uid, profile_look.image(con, uid, "avatar"))
    assert new != urls[uid]
    # Запоздавший запрос с ревизией 1 не перезаписывает уже подготовленный адрес ревизии 2.
    assert profile_look.avatar_url(con, uid, old, rev=1) is None
    assert profile_look.avatar_url(con, uid, profile_look.image(con, uid, "avatar")) == new
    assert profile_look.avatar_by_token(con, urls[uid].rsplit("/", 1)[-1]) is None


def test_single_avatar_read_with_old_decoded_bytes_does_not_replace_current_link(con):
    from sonar import profile_look, sync
    uid = user_id(con, "racing-pic")
    sync.put(con, uid, "setting", "profile.avatar", data_url("png", PNG), 1)
    old = profile_look.image(con, uid, "avatar")
    old_url = profile_look.avatar_url(con, uid, old)
    changed = PNG + b"new"
    sync.put(con, uid, "setting", "profile.avatar", data_url("png", changed), 2)
    row = con.execute("SELECT token FROM public_avatar_links WHERE user_id=?", (uid,)).fetchone()
    new_url = f"https://try-sonar.ru/api/public/avatars/{row['token']}"
    assert new_url != old_url and profile_look.avatar_url(con, uid, old) == new_url
    assert profile_look.avatar_by_token(con, row["token"])[0] == changed
    assert profile_look.avatar_by_token(con, old_url.rsplit("/", 1)[-1]) is None


def test_avatar_sync_write_updates_token_before_reads(con):
    from sonar import profile_look, sync
    uid = user_id(con, "sync-pic")
    now = now_ms()
    sync.put(con, uid, "setting", "profile.avatar", data_url("png", PNG), now - 1)
    row = con.execute("SELECT token, rev FROM public_avatar_links WHERE user_id=?", (uid,)).fetchone()
    assert row is not None and profile_look.avatar_by_token(con, row["token"])[0] == PNG
    # Проигравшая запись поднимает rev победителя: старая ссылка не оживает, новый адрес готов до первого GET.
    sync.push(con, uid, [sync.Op("stale-avatar", "setting", "profile.avatar", None, now - 1000)])
    latest = con.execute("SELECT token, rev FROM public_avatar_links WHERE user_id=?", (uid,)).fetchone()
    assert latest["rev"] > row["rev"] and latest["token"] != row["token"]
    assert profile_look.avatar_by_token(con, row["token"]) is None
    assert profile_look.avatar_by_token(con, latest["token"])[0] == PNG
    sync.put(con, uid, "setting", "profile.avatar", None, now)
    assert con.execute("SELECT token FROM public_avatar_links WHERE user_id=?", (uid,)).fetchone() is None
    assert profile_look.avatar_by_token(con, latest["token"]) is None


def test_old_database_migrates_avatar_link_table(tmp_path):
    from sonar import profile_look
    from sonar.db import connect
    db = tmp_path / "legacy-avatar.sqlite3"
    con = connect(db)
    uid = user_id(con, "legacy-pic")
    put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    # Состояние старой версии: таблица ссылок ещё не существует, картинка уже сохранена в sync_rows.
    con.execute("DROP TABLE public_avatar_links")
    con.close()
    con = connect(db)
    try:
        found = profile_look.image(con, uid, "avatar")
        assert found[0] == PNG
        url = profile_look.avatar_url(con, uid, found)
        assert profile_look.avatar_by_token(con, url.rsplit("/", 1)[-1])[0] == PNG
        assert con.execute("SELECT username FROM users WHERE id=?", (uid,)).fetchone()[0] == "legacy-pic"
    finally:
        con.close()


def test_opaque_avatar_token_persists_after_reopen(tmp_path):
    from sonar import profile_look
    from sonar.db import connect
    db = tmp_path / "avatar.sqlite3"
    con = connect(db)
    uid = user_id(con, "publicpic")
    put_row(con, uid, "setting", "profile.avatar", data_url("png", PNG))
    url = profile_look.avatar_url(con, uid, profile_look.image(con, uid, "avatar"))
    con.close()
    con = connect(db)
    try:
        assert profile_look.avatar_url(con, uid, profile_look.image(con, uid, "avatar")) == url
        assert profile_look.avatar_by_token(con, url.rsplit("/", 1)[-1])[0] == PNG
    finally:
        con.close()


@pytest.mark.parametrize("value", [
    "", "https://evil.example/a.png", "data:text/html;base64,PGI+", "data:image/svg+xml;base64,PHN2Zz4=",
    "data:image/png;base64,PGh0bWw+", "data:image/png;base64,###", 5, None,
    pytest.param("data:image/png;base64," + base64.b64encode(PNG + b"\x00" * (400 * 1024)).decode(),
                 id="oversized-png"),
])
def test_public_avatar_rejects_what_is_not_a_small_image(client, con, value):
    """Под видом аватара не раздаётся ни HTML, ни SVG, ни чужой адрес, ни большой файл."""
    put_row(con, user_id(con, "pic"), "setting", "profile.avatar", value)
    assert client.get("/api/public/users/pic").json()["avatar_url"] is None
    assert client.get("/api/public/users/pic/avatar").status_code == 404


HEAD = ('<html><head><title>Страница не найдена — Sonar</title><meta name="description" content="нет">'
        '<meta property="og:title" content="Страница не найдена"><meta property="og:image" content="x"></head>'
        '<body>{}</body></html>')


def test_profile_page_is_200_with_open_graph(client, con, site):
    """`/@ник` существующего человека — страница сайта с ответом 200 и его превью (карточка в Telegram)."""
    (site / "404.html").write_text(HEAD.format("корень"), encoding="utf-8")
    (site / "en" / "404").mkdir(parents=True)
    (site / "en" / "404" / "index.html").write_text(HEAD.format("english"), encoding="utf-8")
    uid = user_id(con, "pic")
    con.execute("UPDATE users SET display_name = ? WHERE id = ?", ('Пик <b>"x"', uid))
    r = client.get("/@pic")
    assert r.status_code == 200 and "корень" in r.text and r.headers["cache-control"] == NO_CACHE
    assert '<title>Пик &lt;b&gt;&quot;x&quot; (@pic) · Sonar</title>' in r.text, "имя экранируется"
    assert 'property="og:type" content="profile"' in r.text and "Страница не найдена" not in r.text
    assert 'property="og:url" content="https://try-sonar.ru/@pic"' in r.text
    assert 'property="og:image" content="https://try-sonar.ru/api/public/users/pic/og.png?lang=ru"' in r.text
    assert 'og:image:width" content="1200"' in r.text
    en = client.get("/en/@pic/")
    assert en.status_code == 200 and "english" in en.text and "/en/@pic" in en.text
    assert 'og:image" content="https://try-sonar.ru/api/public/users/pic/og.png?lang=en"' in en.text
    add_user(con, "ivan.p")
    assert client.get("/@ivan.p").status_code == 200, "точка в нике разрешена при регистрации — профиль открывается"
    # нет такого, забанен, не ник — обычная 404 сайта
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (uid,))
    for path in ("/@pic", "/@nobody", "/en/@nobody"):
        assert client.get(path).status_code == 404, path
    assert "og:type" not in client.get("/@nobody").text


def test_public_avatar_of_banned_user_is_hidden(client, con):
    put_row(con, user_id(con, "pic"), "setting", "profile.avatar", data_url("png", PNG))
    con.execute("UPDATE users SET banned = 1 WHERE username = 'pic'")
    assert client.get("/api/public/users/pic/avatar").status_code == 404


def test_status_history_per_day(client, con, monkeypatch):
    from sonar.api import status

    today = 20_000 * DAY
    # Fix both the UTC day and the age of the latest check, even if CI runs at midnight.
    monkeypatch.setattr(status, "now_ms", lambda: today + DAY // 2)
    rows = [(today + 1000, "main", "ok"), (today + 2000, "main", "down"), (today + 3000, "main", "down"),
            (today + 4000, "main", "down"), (today - DAY + 1, "main", "ok"),
            (today + 1000, "soundcloud", "ok"), (today + 1000, "site", "down"),  # сайт ни разу не работал — скрыт
            (today - 200 * DAY, "main", "down"), (today + 1000, "junk", "ok")]
    con.executemany("INSERT INTO status_checks (ts, item, state, ms) VALUES (?,?,?,1)", rows)
    body = client.get("/api/status/history?days=90").json()
    days = body["days"]
    # сбой доходит до HTTP-ответа: три `down` подряд у «Основного» (проверки в тесте идут через секунду), закончился давно
    assert [(i["id"], i["from"], i["to"], i["ongoing"]) for i in body["incidents"]] == [("api", today + 2000, today + 304_000, False)]
    assert [d["items"] for d in days] == [{"api": 100.0}, {"api": 25.0, "soundcloud": 100.0}]    # 3 `down` подряд из 4 проверок дня
    assert days[-1]["date"] == time.strftime("%Y-%m-%d", time.gmtime(today / 1000))
    assert client.get("/api/status/history?days=0").status_code == 400
    assert client.get("/api/status/history?days=91").status_code == 400


def test_site_served_from_root(client):
    r = client.get("/")
    assert r.status_code == 200 and "главная" in r.text and r.headers["cache-control"] == NO_CACHE
    assert "faq" in client.get("/faq/").text
    r = client.get("/_astro/app.abc123.js")
    assert r.status_code == 200 and r.headers["cache-control"] == IMMUTABLE
    assert client.get("/favicon.svg").headers["cache-control"].startswith("public, max-age=3600")
    r = client.get("/@mira")
    assert r.status_code == 404 and "нет такой" in r.text, "неизвестный путь — 404.html сайта"
    assert client.get("/../../etc/passwd").status_code == 404


@pytest.mark.parametrize("method", ["GET", "HEAD"])
def test_missing_hashed_asset_is_not_cached_as_immutable(client, site, method):
    asset = "/_astro/rollout.7db.js"
    missing = client.request(method, asset)
    assert missing.status_code == 404
    assert missing.headers["cache-control"] == "no-store"

    # A new extraction can add the asset after a transient miss. Only the successful
    # representation may get a one-year immutable cache entry.
    (site / asset.lstrip("/")).write_text("console.log('ready')")
    available = client.request(method, asset)
    assert available.status_code == 200
    assert available.headers["cache-control"] == IMMUTABLE


def test_site_slash_redirect_keeps_scheme(client):
    # За прокси хостинга uvicorn видит http: абсолютный адрес в редиректе уводил бы с https на http.
    r = client.get("/faq?x=1", follow_redirects=False)
    assert r.status_code == 307 and r.headers["location"] == "/faq/?x=1"


def test_site_does_not_touch_api_and_admin(client):
    r = client.get("/api/nope")
    assert r.status_code == 404 and r.json() == {"error": {"code": "not_found", "message": "Not Found"}}
    assert client.put("/api/health").json()["error"]["code"] == "method_not_allowed"
    assert client.get("/health").json() == {"ok": True}, "алиасы API в корне живут как раньше"
    assert client.post("/").status_code in (404, 405), "сайт — только чтение"
    assert "нет такой" not in client.get("/admin/nope").text


def test_www_redirects_to_bare_domain(client):
    r = client.get("/faq/?x=1", headers={"host": "www.try-sonar.ru"}, follow_redirects=False)
    assert r.status_code == 301 and r.headers["location"] == "https://try-sonar.ru/faq/?x=1"
    assert client.get("/api/health", headers={"host": "www.try-sonar.ru"}).json() == {"ok": True}


def test_no_site_dir_is_fine(con, tmp_path):
    c = TestClient(create_app(con, Settings(data_dir=tmp_path), site=tmp_path / "missing"))
    assert c.get("/").status_code == 404
    assert c.get("/api/health").json() == {"ok": True}


def real_png(size=(64, 64), color=(200, 40, 40)):
    from PIL import Image
    out = io.BytesIO()
    Image.new("RGB", size, color).save(out, "PNG")
    return out.getvalue()


@pytest.mark.parametrize("kind", ["banner", "background"])
def test_public_banner_and_background(client, con, kind):
    uid = user_id(con, "pic")
    assert client.get(f"/api/public/users/pic/{kind}").status_code == 404
    put_row(con, uid, "setting", f"profile.{kind}", data_url("png", PNG))
    url = client.get("/api/public/users/pic").json()["look"][f"{kind}_url"]
    assert url.startswith(f"https://try-sonar.ru/api/public/users/pic/{kind}?v=")
    r = client.get(url.removeprefix("https://try-sonar.ru"))
    assert r.status_code == 200 and r.content == PNG and "immutable" in r.headers["cache-control"]
    put_row(con, uid, "setting", f"profile.{kind}", "data:image/svg+xml;base64,PHN2Zz4=")
    assert client.get(f"/api/public/users/pic/{kind}").status_code == 404
    assert client.get("/api/public/users/pic/secret").status_code == 400, "других картинок нет"


def test_public_look_keeps_only_known_values(client, con):
    uid = user_id(con, "pic")
    for key, value in {"color": "violet", "nick_font": "lobster", "nick_effect": "neon", "nick_color2": "<script>",
                       "layout": "evil", "status": "  слушаю  " + "x" * 200, "bio": 7,
                       "links": [{"kind": "site", "url": "https://folzy.ru"}, {"kind": "site", "url": "javascript:alert(1)"},
                                 {"kind": "telegram", "url": "https://evil.example"},
                                 {"kind": "site", "url": "https://www.t.me/folzy"},
                                 {"kind": "site", "url": "https://folzy.ru"},
                                 {"kind": "telegram", "url": "https://localhost"}, "мусор"]}.items():
        put_row(con, uid, "setting", f"profile.{key}", value)
    look = client.get("/api/public/users/pic").json()["look"]
    assert look["color"] == "violet" and look["nick_font"] == "lobster" and look["nick_effect"] == "neon"
    assert "nick_color2" not in look and look["layout"] == "avatar" and look["bio"] == ""
    assert look["status"].startswith("слушаю") and len(look["status"]) == 80
    # тип — по домену, а не по присланному `kind`; повтор адреса — один раз
    assert look["links"] == [{"kind": "site", "url": "https://folzy.ru"}, {"kind": "site", "url": "https://evil.example"},
                             {"kind": "telegram", "url": "https://www.t.me/folzy"}]


def test_profile_og_png(client, con):
    from PIL import Image
    uid = user_id(con, "pic")
    con.execute("UPDATE users SET display_name = ? WHERE id = ?", ("Пик 😀 中", uid))
    r = client.get("/api/public/users/pic/og.png")
    assert r.status_code == 200 and r.headers["content-type"] == "image/png"
    assert "max-age=3600" in r.headers["cache-control"] and r.headers["x-content-type-options"] == "nosniff"
    assert Image.open(io.BytesIO(r.content)).size == (1200, 630)
    # с аватаром, фоном и открытой статистикой — другая картинка; битая картинка профиля не роняет превью
    put_row(con, uid, "setting", "profile.avatar", data_url("png", real_png()))
    put_row(con, uid, "setting", "profile.background", data_url("png", PNG))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)",
                (uid, "sc:1", "a", now_ms(), 5 * 3_600_000))
    full = client.get("/api/public/users/pic/og.png?lang=en")
    assert full.status_code == 200 and full.content != r.content
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (uid,))
    assert client.get("/api/public/users/pic/og.png").status_code == 404


def test_profile_og_hides_hours_when_stats_closed(con):
    from sonar import profile_og
    uid = user_id(con, "pic")
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?,?,?,?,?)",
                (uid, "sc:1", "a", now_ms(), 5 * 3_600_000))
    user = con.execute("SELECT * FROM users WHERE id = ?", (uid,)).fetchone()
    assert profile_og.inputs(con, user, "ru").hours == 5
    put_row(con, uid, "setting", "privacy.stats", "friends")
    assert profile_og.inputs(con, user, "ru").hours is None, "гость статистику не видит — и на картинке её нет"
    assert profile_og.inputs(con, user, "xx").lang == "en"
    assert profile_og.inputs(con, user, "pl").lang == "pl", "у картинки те же шесть языков, что у приложения"


def test_profile_og_drops_glyphs_the_font_lacks():
    from sonar import profile_og
    font = profile_og._font(800, 40)
    assert profile_og._printable(font, "Łódź 😀 中文 Ёжик ąćęłńśźż") == "Łódź Ёжик ąćęłńśźż", \
        "польские и кириллица остаются, эмодзи и иероглифы — нет (вместо них были бы квадраты)"
    assert profile_og._printable(font, "😀") == ""


def test_profile_image_cache_counts_bytes(monkeypatch):
    from sonar import profile_look
    monkeypatch.setattr(profile_look, "_cache", {})
    monkeypatch.setattr(profile_look, "_cache_bytes", 0)
    monkeypatch.setattr(profile_look, "CACHE_BYTES", 1000)
    profile_look._remember(("a",), (b"x" * 600, "image/webp", "e1"))
    profile_look._remember(("b",), None)
    assert set(profile_look._cache) == {("a",), ("b",)}
    profile_look._remember(("c",), (b"x" * 600, "image/webp", "e2"))
    assert set(profile_look._cache) == {("c",)}, "второй фон не влез в бюджет — старое выкинуто"
    assert profile_look._cache_bytes == 600


def test_public_likes_pages_and_playlist_tracks(client, con):
    """«И ещё N» и открытие плейлиста из профиля друга (FIXES Э5в §1): страницы Любимых и треки открытого плейлиста."""
    uid = user_id(con, "pager")
    fill_profile(con, uid)
    first = client.get("/api/public/users/pager/likes?after=0&limit=1").json()
    assert first["count"] >= 2 and len(first["tracks"]) == 1 and first["next"] == 1
    rest = client.get(f"/api/public/users/pager/likes?after={first['next']}&limit=50").json()
    assert rest["next"] is None and first["tracks"][0] not in rest["tracks"]
    pl = client.get("/api/public/users/pager/playlists/pl_a").json()
    assert pl["name"] == "Ночь" and [t["ref"] for t in pl["tracks"]] == ["sc:1", "sc:0", "sc:2"], "по позиции"
    for hidden in ("pl_b", "pl_c", "nope"):
        assert client.get(f"/api/public/users/pager/playlists/{hidden}").status_code == 404
    put_row(con, uid, "setting", "privacy.likes", "friends")
    put_row(con, uid, "setting", "privacy.playlists", "nobody")
    assert client.get("/api/public/users/pager/likes").status_code == 404, "закрытый раздел гостю не отдаём"
    assert client.get("/api/public/users/pager/playlists/pl_a").status_code == 404


def _viewer(con, username):
    """Вошедший пользователь: (id, заголовок Authorization)."""
    from sonar import sessions
    uid = user_id(con, username)
    token = sessions.create(con, uid, sessions.DeviceInfo(id=f"dev-{username}", name="тест", platform="windows"))
    return uid, {"Authorization": f"Bearer {token}"}


def test_public_likes_and_playlist_blocked_viewer_and_cache(client, con):
    """Заблокированный смотрящий получает 404 и на Любимых, и на плейлисте; вошедшему ответ не уходит в общий кэш."""
    uid = user_id(con, "owner")
    fill_profile(con, uid)
    bad_id, bad = _viewer(con, "badguy")
    _, ok = _viewer(con, "pal")
    con.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES (?,?,0)", (uid, bad_id))
    assert client.get("/api/public/users/owner/likes", headers=bad).status_code == 404
    assert client.get("/api/public/users/owner/playlists/pl_a", headers=bad).status_code == 404
    for url in ("/api/public/users/owner/likes", "/api/public/users/owner/playlists/pl_a"):
        r = client.get(url, headers=ok)
        assert r.status_code == 200
        assert "private" in r.headers["cache-control"] and "no-store" in r.headers["cache-control"]
        assert "Authorization" in r.headers["vary"]
        assert client.get(url).headers["cache-control"].startswith("public"), "гостю — общий кэш"


def test_public_playlist_member_copy_is_hidden(client, con):
    """Плейлист, где пользователь только участник, в его профиле не открывается: приватность ведёт владелец."""
    uid = user_id(con, "guest")
    fill_profile(con, uid)
    assert client.get("/api/public/users/guest/playlists/pl_a").status_code == 200
    con.execute("INSERT INTO playlist_collab (playlist_id, user_id, role, added_at) VALUES ('pl_a', ?, 'member', 0)", (uid,))
    assert client.get("/api/public/users/guest/playlists/pl_a").status_code == 404


def test_public_likes_limit_is_capped_and_count_matches_profile(client, con):
    """limit=500 отдаёт не больше 50; count профиля и страницы Любимых один и тот же (карточки без названия не считаются)."""
    uid = user_id(con, "many")
    for i in range(60):
        put_row(con, uid, "like", f"sc:{i}", {"kind": "track", "added_at": i, "track": card(f"sc:{i}", f"т{i}")})
    put_row(con, uid, "like", "sc:bad", {"kind": "track", "added_at": 99, "track": {"ref": "sc:bad", "title": "  "}})
    put_row(con, uid, "like", "sc:none", {"kind": "track", "added_at": 98})
    page = client.get("/api/public/users/many/likes?limit=500").json()
    assert len(page["tracks"]) == 50 and page["next"] == 50
    profile = client.get("/api/public/users/many").json()
    assert profile["likes"]["count"] == page["count"] == 60, "карточки без названия в count не входят"
    assert len(profile["likes"]["tracks"]) == 8


def test_public_profile_likes_null_when_nothing_to_show(client, con):
    uid = user_id(con, "ghosty")
    put_row(con, uid, "like", "sc:1", {"kind": "track", "added_at": 1, "track": {"ref": "sc:1", "title": ""}})
    assert client.get("/api/public/users/ghosty").json()["likes"] is None


def test_public_profile_top_artist_ref_from_open_cards(client, con):
    """ref исполнителя берётся из `artists[].ref` открытой карточки; нет карточки или Любимые закрыты — None."""
    uid = user_id(con, "artref")
    fill_profile(con, uid)
    put_row(con, uid, "like", "sc:7", {"kind": "track", "added_at": 7, "track": {
        **card("sc:7", "с исполнителем"), "artists": [{"ref": "sca:42", "name": "Одиссея"}, {"ref": "sca:43", "name": "x"}]}})
    top = {a["name"]: a["ref"] for a in client.get("/api/public/users/artref").json()["top_artists"]}
    assert top == {"одиссея": "sca:42", "ссш": None}
    put_row(con, uid, "setting", "privacy.likes", "nobody")
    top = {a["name"]: a["ref"] for a in client.get("/api/public/users/artref").json()["top_artists"]}
    assert top["одиссея"] is None, "из закрытых Любимых ref не берём"


def test_public_playlist_truncated_flag(client, con, monkeypatch):
    from sonar import public_profile
    uid = user_id(con, "longpl")
    fill_profile(con, uid)
    pl = client.get("/api/public/users/longpl/playlists/pl_a").json()
    assert pl["truncated"] is False
    monkeypatch.setattr(public_profile, "PLAYLIST_TRACKS_MAX", 2)
    pl = client.get("/api/public/users/longpl/playlists/pl_a").json()
    assert len(pl["tracks"]) == 2 and pl["track_count"] == 3 and pl["truncated"] is True


def test_artist_catalog_uses_only_exact_visible_credit_and_does_not_pick_a_namesake(client, con):
    uid = user_id(con, 'artcatalog')
    fill_profile(con, uid)
    art = {'ref': 'sca:42', 'name': 'Одиссея', 'avatar_url': 'https://i1.sndcdn.com/artist.jpg'}
    put_row(con, uid, 'like', 'sc:7', {'kind': 'track', 'track': {**card('sc:7', 'Трек'), 'artists': [art]}})
    put_row(con, uid, 'like', 'sc:8', {'kind': 'track', 'track': {**card('sc:8', 'Перезалив'), 'artist': 'ссш',
        'artists': [{'ref': 'sca:66', 'name': 'Uploader', 'avatar_url': 'https://i1.sndcdn.com/uploader.jpg'}]}})

    def entries():
        return {a['name']: a for a in client.get('/api/public/users/artcatalog').json()['top_artists']}

    assert entries()['одиссея']['ref'] == art['ref'] and entries()['одиссея']['avatar_url'] == art['avatar_url']
    assert entries()['одиссея']['ref_verified'] is True
    assert entries()['ссш']['ref'] is None, 'подпись трека не подтверждает личность загрузчика как исполнителя'
    put_row(con, uid, 'like', 'sc:9', {'kind': 'track', 'track': {**card('sc:9', 'Тезка'), 'artists': [{**art, 'ref': 'sca:44'}]}})
    assert entries()['одиссея']['ref'] is None and entries()['одиссея']['avatar_url'] is None
    assert 'ref_verified' not in entries()['одиссея']
    put_row(con, uid, 'setting', 'privacy.stats', 'nobody')
    assert entries() == {}


@pytest.mark.parametrize("name", [".env.local", "build/.env", "nested/.git/config", "private.db-wal",
                                  "export/SONAR.P12", "archive/settings.sqlite3", "rclone.conf",
                                  ".well-known/private.key", "sonar-backup-20261224T040000Z-0123456789ab.zip",
                                  "nested/sonar-backup-20261224T040000Z-0123456789ab.zip.age"])
def test_public_static_excludes_private_artifacts(client, site, name):
    # Only a synthetic placeholder in tmp_path. Use the same GET/HEAD handlers as ordinary site assets.
    fixture = site / name
    fixture.parent.mkdir(exist_ok=True, parents=True)
    fixture.write_text("fixture, not a credential")
    for method in ("GET", "HEAD"):
        response = client.request(method, "/" + name)
        assert response.status_code == 404
        assert "fixture, not a credential" not in response.text


def test_public_static_still_serves_well_known_and_assets(client, site):
    name = ".well-known/apple-app-site-association"
    fixture = site / name
    fixture.parent.mkdir()
    fixture.write_text("public association fixture")
    assert client.get("/" + name).text == "public association fixture"
    assert client.head("/_astro/app.abc123.js").status_code == 200


def test_www_alias_only_redirects_for_configured_domains(client):
    unknown = client.get("/", headers={"host": "www.unspecified.test"}, follow_redirects=False)
    assert "location" not in unknown.headers
    allowed = client.get("/faq?lang=test", headers={"host": "WWW.TRY-SONAR.RU:443"}, follow_redirects=False)
    assert allowed.status_code == 301
    assert allowed.headers["location"] == "https://try-sonar.ru/faq?lang=test"


def test_private_static_alias_not_treated_as_a_public_asset(client, site):
    fixture = site / "placeholder.key"
    fixture.write_text("test data only")
    (site / "label.txt").symlink_to(fixture.name)
    assert client.get("/label.txt").status_code == 404


def test_www_alias_follows_saved_site_settings_without_restart(client, con):
    from sonar.admin import prefs
    # The same save/apply pair as the live admin settings form.
    prefs.save(con, {"site_url": "https://music.example.test:8443"})
    prefs.apply(con, client.app.state.settings)
    new = client.get("/faq?lang=test", headers={"host": "www.music.example.test:8443"}, follow_redirects=False)
    assert new.status_code == 301
    assert new.headers["location"] == "https://music.example.test:8443/faq?lang=test"
    old = client.get("/", headers={"host": "www.try-sonar.ru"}, follow_redirects=False)
    assert "location" not in old.headers
