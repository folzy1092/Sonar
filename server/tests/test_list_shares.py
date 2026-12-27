"""Публичные страницы плейлиста и альбома (PACK_2 §7): снимок, тот же снимок — тот же код, лимит в сутки, чистка
треков, ник из сессии, Open Graph страницы /p/<код>."""
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import list_shares
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
HEAD = ('<html><head><title>Плейлист в Sonar — Sonar</title><meta name="description" content="общее" />'
        '<meta property="og:title" content="Плейлист в Sonar — Sonar" /></head><body>страница плейлиста</body></html>')
COVER = "https://avatars.yandex.net/get-music-content/1/a/200x200"


def snap(**over):
    raw = {"kind": "playlist", "name": "Вечер", "cover": COVER, "tracks": [
        {"ref": "ym:123", "title": "Star Shopping", "artist": "Lil Peep", "duration_ms": 142000,
         "cover_url": "https://i1.sndcdn.com/artworks-000-large.jpg"},
        {"ref": "sc:456", "title": "Awful Things", "artist": "Lil Peep"},
    ]}
    raw.update(over)
    return raw


@pytest.fixture
def site(tmp_path):
    root = tmp_path / "site"
    for d in ("p", "en/p", "t", "en/t"):
        (root / d).mkdir(parents=True)
        section = d.split("/")[-1]
        switch = (f'<a href="/{section}" data-lang-link="ru">RU</a>'
                  f'<a href="/en/{section}" hreflang="en" data-lang-link="en">EN</a>'
                  f'<a href="/{section}">Home</a>')
        (root / d / "index.html").write_text(HEAD.replace("</body>", switch + "</body>"), encoding="utf-8")
    (root / "index.html").write_text("<h1>главная</h1>", encoding="utf-8")
    (root / "404.html").write_text("<h1>нет такой</h1>", encoding="utf-8")
    return root


@pytest.fixture
def api(con, tmp_path, site, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    data = tmp_path / "data"
    data.mkdir()
    c = TestClient(create_app(con, Settings(data_dir=data), site=site), base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, {"Authorization": f"Bearer {token}"}


def test_switch_language_keeps_the_snapshot_not_the_query(api):
    c, h = api
    code = c.post("/api/share", headers=h, json=snap()).json()["code"]
    for path in (f"/p/{code}", f"/t/{code}/ym:123"):
        for base in ("", "/en"):
            page = c.get(base + path + "?private=discard")
            assert page.status_code == 200
            assert f'href="{path}" data-lang-link="ru"' in page.text
            assert f'href="/en{path}" hreflang="en"' in page.text
            assert "discard" not in page.text and f'<a href="{path[:2]}">Home</a>' in page.text


def test_public_snapshot_track_is_compact_stable_and_scoped(api, con):
    c, h = api
    code = c.post("/api/share", headers=h, json=snap()).json()["code"]
    before = con.total_changes
    for _ in range(2):
        data = c.get(f"/api/share/p/{code}/track/ym:123").json()
        assert data["ids"] == {"ym": "123"} and data["t"] == "Star Shopping" and data["d"] == 142
        page = c.get(f"/en/t/{code}/ym:123")
        assert page.status_code == 200 and 'og:title" content="Star Shopping — Lil Peep' in page.text
        assert f"https://try-sonar.ru/en/t/{code}/ym:123" in page.text
    for ref in ("sc:123", "ym:999", "sp:short", "local:1"):
        assert c.get(f"/api/share/p/{code}/track/{ref}").status_code == 404
        assert c.get(f"/en/t/{code}/{ref}").status_code == 404
    assert con.total_changes == before


def test_normalize_drops_foreign_tracks_and_junk():
    d = list_shares.normalize(snap(tracks=[
        {"ref": "local:C:/music/a.mp3", "title": "Локальный", "artist": "я"},
        {"ref": "vk:1_2", "title": "ВК", "artist": "кто-то"},
        {"ref": "ym:12a", "title": "битый id", "artist": "x"},
        {"ref": "ym:7", "title": "", "artist": "без названия"},
        {"ref": "yt:dQw4w9WgXcQ", "title": "  Never   Gonna ", "artist": "Rick", "duration_ms": True,
         "cover_url": "http://i.ytimg.com/a.jpg", "token": "secret"},
    ], by="impostor", total=3, cover="https://evil.example/a.jpg"))
    assert d == {"kind": "playlist", "name": "Вечер", "tracks": [{"ref": "yt:dQw4w9WgXcQ", "title": "Never Gonna", "artist": "Rick"}], "total": 3}
    assert list_shares.normalize(snap(kind="mix")) is None
    assert list_shares.normalize(snap(name=" ")) is None
    assert list_shares.normalize(snap(tracks=[{"ref": "local:x", "title": "a"}])) is None
    many = list_shares.normalize(snap(tracks=[{"ref": f"ym:{i}", "title": f"t{i}", "artist": ""} for i in range(1, 260)], total=312))
    assert len(many["tracks"]) == 200 and many["total"] == 312


def test_same_snapshot_same_code_and_nick_from_session(api):
    c, h = api
    r = c.post("/api/share", headers=h, json=snap(by="impostor"))
    assert r.status_code == 200
    code = r.json()["code"]
    assert r.json()["url"] == f"https://try-sonar.ru/p/{code}"
    assert c.post("/api/share", headers=h, json=snap()).json()["code"] == code, "тот же снимок — тот же код"
    other = c.post("/api/share", headers=h, json=snap(name="Утро")).json()["code"]
    assert other != code, "поменялся плейлист — новый снимок"
    got = c.get(f"/api/share/p/{code}").json()
    assert got["by"] == "mira" and got["v"] == 1 and got["kind"] == "playlist" and len(got["tracks"]) == 2
    assert c.get("/api/share/p/zzzzzzz").status_code == 404 and c.get("/api/share/p/bad").status_code == 404
    assert c.post("/api/share", json=snap()).status_code == 401
    assert c.post("/api/share", headers=h, json=snap(tracks=[])).status_code == 400


def test_daily_limit_counts_only_new_snapshots(api, con):
    c, h = api
    codes = [c.post("/api/share", headers=h, json=snap(name=f"Плейлист {i}")).json()["code"] for i in range(list_shares.DAILY_NEW)]
    assert len(set(codes)) == list_shares.DAILY_NEW
    r = c.post("/api/share", headers=h, json=snap(name="лишний"))
    assert r.status_code == 429 and r.json()["error"]["code"] == "share_limit"
    assert c.post("/api/share", headers=h, json=snap(name="Плейлист 0")).json()["code"] == codes[0], "повтор снимка — не новый"
    con.execute("UPDATE list_shares SET created_at = created_at - ?", (list_shares.DAY_MS + 1,))
    assert c.post("/api/share", headers=h, json=snap(name="лишний")).status_code == 200, "через сутки — снова можно"


def test_source_makes_link_live(api, con):
    c, h = api
    first = c.post("/api/share", headers=h, json=snap(source="pl:abc-1"))
    assert first.status_code == 200
    code = first.json()["code"]
    created = con.execute("SELECT created_at FROM list_shares WHERE code = ?", (code,)).fetchone()[0]
    more = snap(source="pl:abc-1", tracks=snap()["tracks"] + [{"ref": "yt:dQw4w9WgXcQ", "title": "Новый", "artist": "Я"}])
    assert c.post("/api/share", headers=h, json=more).json()["code"] == code, "тот же source — тот же код"
    got = c.get(f"/api/share/p/{code}").json()
    assert [t["ref"] for t in got["tracks"]] == ["ym:123", "sc:456", "yt:dQw4w9WgXcQ"], "состав обновился"
    assert con.execute("SELECT created_at FROM list_shares WHERE code = ?", (code,)).fetchone()[0] == created
    # убрали трек и переименовали — тот же код, новый состав
    assert c.post("/api/share", headers=h, json=snap(source="pl:abc-1", name="Утро", tracks=snap()["tracks"][:1])).json()["code"] == code
    got = c.get(f"/api/share/p/{code}").json()
    assert got["name"] == "Утро" and len(got["tracks"]) == 1
    # другой source с тем же составом — отдельная ссылка; тот же состав без source — тоже
    other = c.post("/api/share", headers=h, json=snap(source="pl:other", name="Утро", tracks=snap()["tracks"][:1])).json()["code"]
    plain = c.post("/api/share", headers=h, json=snap(name="Утро", tracks=snap()["tracks"][:1])).json()["code"]
    assert len({code, other, plain}) == 3
    assert c.post("/api/share", headers=h, json=snap(name="Утро", tracks=snap()["tracks"][:1])).json()["code"] == plain
    assert c.get(f"/api/share/p/{code}").json()["name"] == "Утро", "снимок без source живую ссылку не трогает"


def test_source_repeats_do_not_spend_daily_limit(api):
    c, h = api
    code = c.post("/api/share", headers=h, json=snap(source="pl:live")).json()["code"]
    for i in range(list_shares.DAILY_NEW + 5):
        assert c.post("/api/share", headers=h, json=snap(source="pl:live", name=f"Версия {i}")).json()["code"] == code
    # лимит новых на месте: одна живая ссылка уже есть, ещё DAILY_NEW - 1 новых влезает, следующая — нет
    for i in range(list_shares.DAILY_NEW - 1):
        assert c.post("/api/share", headers=h, json=snap(source=f"pl:n{i}")).status_code == 200
    assert c.post("/api/share", headers=h, json=snap(source="pl:one-more")).status_code == 429
    assert c.post("/api/share", headers=h, json=snap(source="pl:live", name="ещё")).json()["code"] == code, "обновление при полном лимите"


def test_source_is_per_user(api, con):
    c, h = api
    code = c.post("/api/share", headers=h, json=snap(source="pl:1")).json()["code"]
    token = c.post("/api/auth/register", json={"login": "ivan", "password": "secret-pass", "device": {**PC, "id": "pc-2"}}).json()["session"]
    h2 = {"Authorization": f"Bearer {token}"}
    theirs = c.post("/api/share", headers=h2, json=snap(source="pl:1", name="Чужой")).json()["code"]
    assert theirs != code, "тот же source у другого человека — своя ссылка"
    assert c.get(f"/api/share/p/{code}").json()["name"] == "Вечер", "чужая отправка мою не трогает"


def test_bad_source_is_ignored(api, con):
    c, h = api
    for bad in ("", "x" * 81, "pl:привет", "pl 1", "pl:1;drop", 5, None, ["pl:1"], {"a": 1}):
        r = c.post("/api/share", headers=h, json=snap(source=bad))
        assert r.status_code == 200, bad
        assert con.execute("SELECT source FROM list_shares WHERE code = ?", (r.json()["code"],)).fetchone()[0] is None
    # без source — прежнее поведение: тот же снимок — тот же код (все кривые source сводятся к одному снимку)
    codes = {c.post("/api/share", headers=h, json=snap(source=bad)).json()["code"] for bad in ("", "pl 1", 5)}
    assert len(codes) == 1
    ok = c.post("/api/share", headers=h, json=snap(source="x" * 80)).json()["code"]
    assert con.execute("SELECT source FROM list_shares WHERE code = ?", (ok,)).fetchone()[0] == "x" * 80


def test_body_limits(api):
    c, h = api
    big = snap(tracks=[{"ref": f"ym:{i}", "title": "x" * 150, "artist": "y" * 150} for i in range(1, 200)])
    assert c.post("/api/share", headers=h, json=big).status_code == 200, "200 треков влезают в 256 КБ"
    huge = snap(tracks=[{"ref": f"ym:{i}", "title": "x" * 1000, "artist": "y"} for i in range(1, 300)])
    assert c.post("/api/share", headers=h, json=huge).status_code == 413
    bad = c.post("/api/share", headers={**h, "content-length": "lots", "content-type": "application/json"}, content=b"{}")
    assert bad.status_code == 400 and bad.json()["error"]["code"] == "bad_length", "кривой Content-Length — 400, а не 500"


def test_list_page_open_graph(api, con):
    c, h = api
    code = c.post("/api/share", headers=h, json=snap(total=312)).json()["code"]
    r = c.get(f"/p/{code}")
    assert r.status_code == 200 and "страница плейлиста" in r.text
    assert '<meta property="og:title" content="Вечер" />' in r.text and 'og:type" content="music.playlist"' in r.text
    assert "312 треков · @mira" in r.text
    assert 'og:image" content="https://avatars.yandex.net/get-music-content/1/a/600x600"' in r.text
    assert r.text.count('property="og:title"') == 1 and "общее" not in r.text
    album = c.post("/api/share", headers=h, json=snap(kind="album", name="Hellboy", artist="Lil Peep", cover=None)).json()["code"]
    en = c.get(f"/en/p/{album}/")
    assert 'og:title" content="Hellboy — Lil Peep"' in en.text and "2 tracks · @mira" in en.text
    assert 'og:type" content="music.album"' in en.text
    assert "artworks-000-t500x500.jpg" in en.text, "нет обложки — обложка первого трека"
    assert c.get("/p/zzzzzzz").status_code == 404
    con.execute("UPDATE users SET banned = 1 WHERE login = 'mira'")
    assert "by" not in c.get(f"/api/share/p/{code}").json(), "забанен — без ника"


def test_tracks_word_plurals():
    w = list_shares.tracks_word
    assert [w(n, "ru") for n in (1, 2, 5, 11, 21, 22, 112)] == ["1 трек", "2 трека", "5 треков", "11 треков", "21 трек", "22 трека", "112 треков"]
    assert [w(n, "pl") for n in (1, 2, 5, 21, 22)] == ["1 utwór", "2 utwory", "5 utworów", "21 utworów", "22 utwory"]
    assert [w(n, "uk") for n in (1, 3, 7)] == ["1 трек", "3 треки", "7 треків"]
    assert w(1, "en") == "1 track" and w(2, "de") == "2 Titel" and w(3, "es") == "3 canciones"


FIXTURE = json.loads((Path(__file__).resolve().parents[2] / "site/src/lib/list-share.fixture.json").read_text("utf-8"))


@pytest.mark.parametrize("case", FIXTURE["body"], ids=lambda c: c["name"])
def test_normalize_matches_clients_body(case):
    # тело, которое собрали бы ПК и iPhone, сервер чистит в то же самое
    raw = {"kind": case["kind"], "name": case["title"], "tracks": case["tracks"]}
    raw.update({k: case[k] for k in ("artist", "cover") if case[k] is not None})
    # `source` (id плейлиста для живой ссылки) в чистый снимок не входит — сервер хранит его отдельно (source_of)
    want = case["expect"]
    if want and "source" in want:
        raw["source"] = want["source"]
    assert list_shares.source_of(raw) == (want or {}).get("source")
    assert list_shares.normalize(raw) == (want and {k: v for k, v in want.items() if k != "source"})


@pytest.mark.parametrize("case", FIXTURE["snapshots"], ids=lambda c: c["name"])
def test_normalize_matches_clients_snapshot(case):
    raw = {k: v for k, v in case["raw"].items() if k not in ("by", "v")}
    want = case["expect"] and {k: v for k, v in case["expect"].items() if k != "by"}
    assert list_shares.normalize(raw) == want


@pytest.mark.parametrize("case", FIXTURE["urls"], ids=lambda c: c["lang"])
def test_url_matches_clients(case):
    assert list_shares.url(case["code"], case["lang"]) == case["url"]


@pytest.mark.parametrize("reason,status", [("closed", 403), ("deleted", 404), ("expired", 410)])
def test_retired_snapshot_and_republish(api, con, reason, status):
    from sonar import community
    c, h = api
    raw = snap(source="pl:evening")
    assert c.post("/api/share", headers=h, json={**raw, "update": True}).status_code == 400
    if reason == "expired":
        raw["lifetime_ms"] = 60_000
    code = c.post("/api/share", headers=h, json=raw).json()["code"]
    url = f"/api/share/p/{code}"
    assert c.post("/api/share", headers=h, json={**raw, "update": True}).json()["code"] == code
    lookup = "/api/share/p/lookup"
    payload = {"source": raw["source"]}
    assert c.post(lookup, json=payload).status_code == 401
    assert c.post(lookup, json=payload, headers=h).json() == {"code": code}
    assert c.post(lookup, json={"source": "pl:another"}, headers=h).json() == {"code": None}
    assert c.head(url).status_code == 200
    assert con.execute("SELECT opens FROM list_shares WHERE code=?", (code,)).fetchone()[0] == 0
    assert c.get(url).headers["cache-control"] == "private, no-store"
    assert "Star Shopping" in c.get(f"/t/{code}/ym:123").text
    assert not list_shares.retire(con, "another", code, "closed")
    assert c.delete(url).status_code == 401
    if reason == "expired":
        con.execute("UPDATE list_shares SET expires_at = 1 WHERE code=?", (code,))
    else:
        assert c.delete(url, headers=h, params={"reason": reason}).status_code == 200
    assert c.post(lookup, json=payload, headers=h).json() == {"code": None}
    assert c.head(url).status_code == status
    denied = c.get(url)
    assert denied.status_code == status and denied.json()["error"]["code"] == "share_" + reason
    assert c.get(url + "/track/ym:123").status_code == 404
    assert c.get(f"/t/{code}/ym:123").status_code == 404
    assert c.post(url + "/saved", headers=h).status_code == 404
    assert "Вечер" not in str(community.playlists(con, period="all"))
    for prefix in ["", "/en"]:
        page = c.get(f"{prefix}/p/{code}")
        assert page.status_code == status and "страница плейлиста" in page.text
        for value in ("Вечер", "Star Shopping", COVER, "mira"):
            assert value not in denied.text + page.text
    assert c.post("/api/share", headers=h, json=raw).status_code == 400
    second = c.post("/api/share", headers=h, json={**raw, "publish": True}).json()["code"]
    assert second != code and c.get(url).status_code == status
    assert c.get(f"/api/share/p/{second}").json()["name"] == "Вечер"
