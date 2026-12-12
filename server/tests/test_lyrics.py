"""Тексты (PACK_1 §5): разбор LRC, загрузка файла, «всем» против «себе», промахи, популярное без текста по `plays`,
API клиентов и права в админке."""
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import lyrics
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.db import now_ms
from sonar.web import create_app

from test_admin import add_user, csrf_of, logged_in  # noqa: F401  (фикстуры app/client — оттуда)
from test_admin import app, client  # noqa: F401

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
LRC = "[ar:kyle]\n[offset:+500]\n[00:10.00][00:02.00]Припев\n[00:05.50]Куплет\n"
DAY = 86_400_000


# ---- разбор ----

def test_parse_lrc_multiple_stamps_offset_and_meta():
    p = lyrics.parse(LRC)
    assert p.synced and not p.errors and p.offset_ms == 500
    assert p.lines == [(1.5, "Припев"), (5.0, "Куплет"), (9.5, "Припев")]


def test_parse_like_client_skips_and_warns():
    p = lyrics.parse("[00:01.00]раз\nбез таймкода\n[01:75.00]два\n[xx]мусор\n[tool:LRC Maker]\n[00:07.1234] [00:09.5]три")
    assert not p.errors and [n for n, _ in p.warnings] == [2, 4], "клиент пропустит — предупреждение, не запрет"
    assert p.lines == [(1.0, "раз"), (7.12, "три"), (9.5, "три"), (135.0, "два")]
    assert lyrics.parse("только\n[aa]теги").synced is False
    assert lyrics.parse("[00:01.00]\n").errors == [] and not lyrics.parse("[ar:x]\n[00:xx]a").synced
    plain = lyrics.parse("Первая строка\n\nВторая\n\n")
    assert not plain.synced and not plain.errors and plain.lines[-1] == (None, "Вторая")


WORD_TAGS = ("[00:22.064]Я,[00:22.064] [00:00.000]а[00:23.774]\n"
             "[00:24.329]BU[00:24.329]SHI,[00:24.631] [00:00.000]а,[00:25.241] [00:00.000]слу[00:25.943]шай,")


def test_timecodes_never_reach_line_text(con):
    assert lyrics.strip_timecodes("а  [00:01.5] б <00:02.00> , в") == "а б, в"
    p = lyrics.parse(WORD_TAGS)
    assert p.lines == [(22.06, "Я, а"), (24.33, "BUSHI, а, слушай,")]
    assert lyrics.parse("[00:10.00]Привет [00:00.000]мир").lines == [(10.0, "Привет мир")]
    assert lyrics.parse("[00:05.00]<00:05.00>а <00:05.50>б<00:06.00>").lines == [(5.0, "а б")]
    # обычный текст (без строк с таймкодом в начале) — тоже чистый
    plain = lyrics.parse("Строка [00:12.345] раз\nДва <00:01.00>")
    assert not plain.synced and plain.lines == [(None, "Строка раз"), (None, "Два")]
    # клиентам синхронный текст уходит как есть, обычный — без таймкодов
    lyrics.set_override(con, "sc:9", "all", WORD_TAGS, "paste", "folzy")
    assert lyrics.for_user(con, "sc:9", "u_x")["text"] == WORD_TAGS
    lyrics.set_override(con, "sc:8", "all", "Строка [00:12.345] раз\nДва", "paste", "folzy")
    assert lyrics.for_user(con, "sc:8", "u_x")["text"] == "Строка раз\nДва"


def test_upload_limits():
    assert lyrics.read_upload("[00:01.00]раз".encode(), "a.LRC") == "[00:01.00]раз"
    assert lyrics.read_upload("﻿текст".encode("utf-8"), "a.txt") == "текст"     # BOM снимается
    for data, name, why in [(b"x", "a.mp3", ".lrc или .txt"), (b"a" * (lyrics.MAX_BYTES + 1), "a.lrc", "256"),
                            ("текст".encode("cp1251"), "a.txt", "UTF-8"), (b"\x00\x01PNG", "a.lrc", "не текстовый"),
                            (b"   ", "a.txt", "пустой")]:
        with pytest.raises(lyrics.LyricsError, match=why):
            lyrics.read_upload(data, name)


def test_lrclib_answer():
    assert lyrics.from_lrclib({"syncedLyrics": "[00:01.00]a", "plainLyrics": "a"}) == ("[00:01.00]a", "synced")
    assert lyrics.from_lrclib({"syncedLyrics": None, "plainLyrics": "a"}) == ("a", "plain")
    with pytest.raises(lyrics.LyricsError, match="инструментал"):
        lyrics.from_lrclib({"instrumental": True})


# ---- свой текст ----

def test_own_text_beats_shared_and_shared_clears_miss(con):
    add_user(con, "u_a", "a", n=1)
    add_user(con, "u_b", "b", n=2)
    lyrics.add_misses(con, [{"ref": "sc:1", "artist": "kyle", "title": "cold room"}])
    lyrics.set_override(con, "sc:1", "u_a", "мой текст", "paste", "folzy")
    assert lyrics.for_user(con, "sc:1", "u_a")["text"] == "мой текст"
    assert lyrics.for_user(con, "sc:1", "u_b") is None, "«только себе» другим не виден"
    lyrics.set_override(con, "sc:1", "all", LRC, "file", "folzy")
    assert lyrics.for_user(con, "sc:1", "u_b")["synced"] is True
    assert lyrics.for_user(con, "sc:1", "u_a")["text"] == "мой текст", "свой важнее общего"
    assert con.execute("SELECT COUNT(*) FROM lyrics_misses").fetchone()[0] == 0
    assert lyrics.remove_override(con, "sc:1", "all") and lyrics.for_user(con, "sc:1", "u_b") is None
    lyrics.set_override(con, "sc:1", "all", "[00:01.00]раз\n[aa]", "paste", "folzy")   # [aa] клиент пропустит
    assert not lyrics.valid_ref("local:abc") and not lyrics.valid_ref("sc:1/2")


def test_popular_without_text_by_plays(con):
    now = now_ms()
    for i, u in enumerate(("u_a", "u_b", "u_c"), 1):
        add_user(con, u, u, n=i)
    for u in ("u_a", "u_b", "u_c"):
        con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES (?, 'sc:1', 'kyle', ?, 1)", (u, now - DAY))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES ('u_a', 'ym:2', 'Земфира', ?, 1)", (now - DAY,))
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES ('u_a', 'ym:3', 'old', ?, 1)", (now - 20 * DAY,))
    lyrics.add_misses(con, [{"ref": "ym:2", "title": "Хочешь?"}])
    top = lyrics.popular(con, 7, now)
    assert [r["ref"] for r in top] == ["sc:1", "ym:2"] and top[0]["users"] == 3
    assert top[1]["lyrics"] == "miss" and top[1]["title"] == "Хочешь?"
    assert "ym:3" in [r["ref"] for r in lyrics.popular(con, 30, now)]
    lyrics.set_override(con, "sc:1", "all", "текст", "paste", "folzy")
    assert [r["ref"] for r in lyrics.popular(con, 7, now)] == ["ym:2"], "со своим текстом — вон из списка"
    lyrics.set_instrumental(con, "ym:2", True)
    assert lyrics.popular(con, 7, now) == [], "инструментал — из списков вон"
    assert con.execute("SELECT ignored FROM lyrics_misses WHERE ref = 'ym:2'").fetchone()[0] == 1
    con.execute("INSERT INTO plays (user_id, ref, artist, played_at, listened_ms) VALUES ('u_a', 'local:f00', 'я', ?, 1)", (now - DAY,))
    assert all(not r["ref"].startswith("local:") for r in lyrics.popular(con, 7, now) + lyrics.user_tracks(con, "u_a"))
    mine = lyrics.user_tracks(con, "u_a")
    assert {r["ref"]: r["lyrics"] for r in mine} == {"sc:1": "own", "ym:2": "miss", "ym:3": "unknown"}


def test_rules_default_pair_and_instrumental(con):
    assert lyrics.rules(con)["dash_artists"] == ["cowboyclicker"]
    lyrics.set_pair(con, "sc:9", "gothviolence", "не могу уснуть")
    lyrics.set_instrumental(con, "sc:8", True)
    r = lyrics.rules(con)
    assert r["pairs"]["sc:9"] == {"artist": "gothviolence", "title": "не могу уснуть", "display": True} and r["ignore"] == ["sc:8"]
    lyrics.set_pair(con, "sc:9", "gothviolence", "не могу уснуть", display=False)
    assert lyrics.rules(con)["pairs"]["sc:9"]["display"] is False
    lyrics.set_pair(con, "sc:9", "", "")
    assert "sc:9" not in lyrics.rules(con)["pairs"]
    assert lyrics.split_names("a, b\nA\n\nc") == ["a", "b", "c"]


def test_default_rules_mirror_repo_file():
    """Сервер скачивает только `server/`, файл из `updates/` ему не виден — значения по умолчанию сверяем тестом."""
    path = Path(__file__).resolve().parents[2] / "updates" / "lyrics-rules.json"
    data = json.loads(path.read_text(encoding="utf-8"))
    data.pop("about", None)
    assert data == lyrics.DEFAULT_RULES


# ---- API клиентов ----

@pytest.fixture
def api(con, tmp_path, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    c = TestClient(create_app(con, Settings(data_dir=tmp_path)), base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, {"Authorization": f"Bearer {token}"}


def test_api_lyrics_misses_and_rules(api, con):
    c, h = api
    assert c.get("/api/lyrics/sc:1", headers=h).status_code == 404
    assert c.get("/api/lyrics/sc:1").status_code == 401
    lyrics.set_override(con, "sc:1", "all", LRC, "paste", "folzy")
    got = c.get("/api/lyrics/sc:1", headers=h).json()
    assert got["synced"] is True and got["source"] == "sonar" and got["text"] == LRC.strip()
    assert c.get("/api/lyrics/bad ref", headers=h).status_code == 400
    assert c.get("/api/lyrics/local:abc", headers=h).status_code == 400
    r = c.post("/api/lyrics/misses", headers=h, json={"misses": [{"ref": "ym:5", "artist": "a", "title": "b"}, {"ref": "мусор"},
                                                                {"ref": "local:f00", "title": "мой файл"}]})
    assert r.json() == {"accepted": 1}
    row = con.execute("SELECT * FROM lyrics_misses").fetchone()
    assert row["ref"] == "ym:5" and "user_id" not in row.keys(), "кто прислал — не храним"
    assert c.post("/api/lyrics/misses", headers=h, json={"misses": [{"ref": "ym:5"}] * 51}).status_code == 400
    rules = c.get("/api/lyrics/rules").json()
    assert set(rules) == {"dash_artists", "reuploaders", "authors", "pairs", "ignore"}


# ---- админка ----

OWNER_TG = 100


@pytest.fixture
def site(con, tmp_path):
    """Админка с владельцем, у которого есть аккаунт Sonar (по Telegram из настроек), и помощником mira."""
    from types import SimpleNamespace

    from test_staff import NEW_PASSWORD, sign_in
    from test_staff import add_user as staff_user
    from sonar.admin.auth import AdminAuth
    factory = AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path, owner_tg_id=OWNER_TG))
    owner = TestClient(app, base_url="http://testserver")
    sign_in(owner, "folzy", factory, NEW_PASSWORD)
    staff_user(con, "boss", tg_id=OWNER_TG, n=1)
    staff_user(con, "mira", tg_id=300, n=2)
    return SimpleNamespace(app=app, owner=owner, con=con)


def test_admin_card_preview_save_self_and_remove(site, con):
    client = site.owner
    page = client.get("/admin/lyrics/sc:1")
    assert page.status_code == 200 and "Свой текст" in page.text
    token = csrf_of(page.text)
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "text": LRC, "action": "preview"})
    assert r.status_code == 200 and "Предпросмотр" in r.text and "00:01.50" in r.text
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "text": "Первая\nВторая", "action": "save"}, follow_redirects=False)
    assert r.status_code == 303 and lyrics.for_user(con, "sc:1", "u_x")["synced"] is False, "обычный текст — тоже можно"
    lyrics.remove_override(con, "sc:1", "all")
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "action": "preview"},
                    files={"file": ("song.lrc", LRC.encode(), "text/plain")})
    assert 'name="source" value="file"' in r.text, "источник едет в форме после предпросмотра"
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "action": "save", "scope": "self", "text": LRC, "source": "file"},
                    follow_redirects=False)
    assert r.status_code == 303 and lyrics.for_user(con, "sc:1", "u_boss")["synced"] is True
    assert tuple(con.execute("SELECT scope, source FROM lyrics_overrides").fetchone()) == ("u_boss", "file")
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "action": "save"},
                    files={"file": ("song.mp3", b"ID3", "audio/mpeg")})
    assert r.status_code == 400 and ".lrc или .txt" in r.text
    r = client.post("/admin/lyrics/sc:1", data={"csrf": token, "action": "save"}, headers={"content-length": str(10**7)},
                    files={"file": ("big.lrc", b"[00:01.00]a", "text/plain")})
    assert r.status_code == 413
    assert "lyrics_set" in [x["action"] for x in con.execute("SELECT action FROM admin_audit")]
    client.post("/admin/lyrics/sc:1/remove", data={"csrf": token, "scope": "u_boss"})
    assert lyrics.for_user(con, "sc:1", "u_boss") is None
    assert "lyrics_removed" in [x["action"] for x in con.execute("SELECT action FROM admin_audit")]


def test_admin_lyrics_csrf_and_helper_rights(site, con):
    from test_staff import helper
    lyrics.set_override(con, "sc:1", "u_boss", "текст владельца", "paste", "folzy")
    lyrics.set_override(con, "sc:2", "all", "общий", "paste", "folzy")
    o = site.owner
    for path, data in [("/admin/lyrics/sc:3", {"text": "x", "action": "save"}), ("/admin/lyrics/sc:2/remove", {"scope": "all"}),
                       ("/admin/lyrics/rules", {"dash_artists": "a"}), ("/admin/lyrics/miss/ignore", {"ref": "sc:2"})]:
        r = o.post(path, data={"csrf": "bad", **data}, follow_redirects=False)
        assert "e=csrf" in r.headers["location"], path
    assert lyrics.for_user(con, "sc:2", "u_x")["text"] == "общий" and lyrics.rules(con)["dash_artists"] == ["cowboyclicker"]
    mira = helper(site)
    token = csrf_of(mira.get("/admin/lyrics/sc:1").text)
    mira.post("/admin/lyrics/sc:1/remove", data={"csrf": token, "scope": "u_boss"})
    assert lyrics.for_user(con, "sc:1", "u_boss")["text"] == "текст владельца", "чужое «только себе» помощник не снимет"
    mira.post("/admin/lyrics/sc:5", data={"csrf": token, "text": "мой", "action": "save", "scope": "self"})
    assert lyrics.for_user(con, "sc:5", "u_mira")["text"] == "мой"
    revoked = TestClient(site.app, base_url="http://testserver")
    assert revoked.get("/admin/lyrics", follow_redirects=False).status_code == 303


def test_admin_lists_and_rules(client, con):  # noqa: F811
    logged_in(client)
    lyrics.add_misses(con, [{"ref": "ym:7", "artist": "Земфира", "title": "Хочешь?"}])
    page = client.get("/admin/lyrics?tab=misses")
    assert "Хочешь?" in page.text
    client.post("/admin/lyrics/miss/ignore", data={"csrf": csrf_of(page.text), "ref": "ym:7", "back": "misses"})
    assert con.execute("SELECT ignored FROM lyrics_misses").fetchone()[0] == 1
    assert "Хочешь?" in client.get("/admin/lyrics?tab=ignored").text
    page = client.get("/admin/lyrics?tab=rules")
    client.post("/admin/lyrics/rules", data={"csrf": csrf_of(page.text), "dash_artists": "cowboyclicker, juchen", "reuploaders": "x"})
    assert lyrics.rules(con)["dash_artists"] == ["cowboyclicker", "juchen"]
    assert lyrics.rules(con)["authors"] == []
    assert "Настоящие авторы" in client.get("/admin/lyrics?tab=rules").text
    client.post("/admin/lyrics/rules", data={"csrf": csrf_of(page.text), "dash_artists": "cowboyclicker",
                                             "authors": "vzk1ll, Onda Andar\n VZK1LL \n\n"})
    assert lyrics.rules(con)["authors"] == ["vzk1ll", "Onda Andar"], "как reuploaders: запятая и строка, без повторов"
    assert client.get("/api/lyrics/rules").json()["authors"] == ["vzk1ll", "Onda Andar"]
    assert "vzk1ll" in client.get("/admin/lyrics?tab=rules").text
    lyrics.set_pair(con, "sc:6", "a", "b")
    assert lyrics.rules(con)["authors"] == ["vzk1ll", "Onda Andar"], "правка пары список не стирает"
    card = client.get("/admin/lyrics/sc:5")
    assert 'name="display"' in card.text and "checked" in card.text, "новая пара — показывать по умолчанию"
    client.post("/admin/lyrics/sc:5/pair", data={"csrf": csrf_of(card.text), "artist": "gothviolence", "title": "x"})
    assert lyrics.rules(con)["pairs"]["sc:5"]["display"] is False, "галочку сняли — только поиск текста"
    client.post("/admin/lyrics/sc:5/pair", data={"csrf": csrf_of(card.text), "artist": "gothviolence", "title": "x", "display": "1"})
    assert lyrics.rules(con)["pairs"]["sc:5"]["display"] is True
    assert client.get("/admin/lyrics?tab=popular").status_code == 200
    assert client.get("/admin/lyrics/go?ref=bad", follow_redirects=False).headers["location"].endswith("e=bad_ref")
    assert "Не нашёл" in client.post("/admin/lyrics/sc:9", data={"csrf": csrf_of(page.text), "text": "a", "action": "save",
                                                              "scope": "self"}).text, "без Telegram владельца «себе» некому"


def test_admin_lyrics_needs_login(client):  # noqa: F811
    r = client.get("/admin/lyrics", follow_redirects=False)
    assert r.status_code == 303 and r.headers["location"].endswith("/login")
