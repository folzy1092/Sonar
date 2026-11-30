"""Короткие ссылки «Поделиться» (PACK_1 §2): выдача кода, повтор того же трека, чужой ник, 404, Open Graph страницы."""
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from sonar import shares
from sonar.api import auth as api_auth
from sonar.config import Settings
from sonar.web import create_app

FIXTURE = json.loads((Path(__file__).resolve().parents[2] / "site/src/lib/share-link.fixture.json").read_text("utf-8"))
PC = {"id": "pc-1", "name": "Windows", "platform": "windows"}
HEAD = ('<html><head><title>Трек в Sonar — Sonar</title><meta name="description" content="общее" />'
        '<meta property="og:title" content="Трек в Sonar — Sonar" /><meta property="og:image" content="https://try-sonar.ru/og/ru/track.png" />'
        '<meta name="twitter:card" content="summary_large_image" /></head><body>страница трека</body></html>')


def body(case=0, **over):
    import base64
    enc = FIXTURE["cases"][case]["encoded"]
    raw = json.loads(base64.urlsafe_b64decode(enc + "=" * (-len(enc) % 4)))
    raw.pop("by", None)
    raw.update(over)
    return raw


@pytest.fixture
def site(tmp_path):
    root = tmp_path / "site"
    for d in ("t", "en/t"):
        (root / d).mkdir(parents=True)
        (root / d / "index.html").write_text(HEAD)
    (root / "index.html").write_text("<h1>главная</h1>")
    (root / "404.html").write_text("<h1>нет такой</h1>")
    return root


@pytest.fixture
def api(con, tmp_path, site, monkeypatch):
    monkeypatch.setattr(api_auth, "_register_limit", api_auth.RateLimit(limit=50, window_s=3600))
    data = tmp_path / "data"
    data.mkdir()
    c = TestClient(create_app(con, Settings(data_dir=data), site=site), base_url="http://testserver")
    token = c.post("/api/auth/register", json={"login": "mira", "password": "secret-pass", "device": PC}).json()["session"]
    return c, {"Authorization": f"Bearer {token}"}


def test_normalize_matches_site_codec():
    for c in FIXTURE["cases"]:
        want = {k: v for k, v in c["data"].items() if k != "by"}
        assert shares.normalize(body(FIXTURE["cases"].index(c))) == want, c["name"]
    assert shares.normalize({"v": 2, "t": "x", "src": "sc", "ids": {}}) is None
    d = shares.normalize({"v": 1, "t": "x", "a": "y", "src": "yt", "ids": {"yt": "short", "sc": "12"}, "token": "secret",
                          "c": "https://evil.example/a.jpg", "by": "someone"})
    assert d == {"t": "x", "a": "y", "src": "yt", "ids": {"sc": "12"}}


def test_create_same_track_same_code_and_server_sets_nick(api, con):
    c, h = api
    r = c.post("/api/share", headers=h, json=body(by="impostor"))
    assert r.status_code == 200
    code = r.json()["code"]
    assert shares.CODE_RE.match(code) and r.json()["url"] == f"https://try-sonar.ru/t/{code}"
    assert c.post("/api/share", headers=h, json=body(t="Star Shopping (remaster)")).json()["code"] == code, "тот же трек — тот же код"
    got = c.get(f"/api/share/{code}").json()
    assert got["by"] == "mira" and got["v"] == 1 and got["t"] == "Star Shopping (remaster)"
    assert c.post("/api/share", headers=h, json=body(1)).json()["code"] != code
    assert c.post("/api/share", headers=h, json={"v": 1, "t": "", "src": "sc"}).status_code == 400
    assert c.post("/api/share", json=body()).status_code == 401
    assert c.get("/api/share/zzzzzzz").status_code == 404 and c.get("/api/share/bad").status_code == 404


def test_short_page_has_track_open_graph(api):
    c, h = api
    code = c.post("/api/share", headers=h, json=body()).json()["code"]
    r = c.get(f"/t/{code}")
    assert r.status_code == 200 and "страница трека" in r.text
    assert '<meta property="og:title" content="Star Shopping — Lil Peep" />' in r.text
    assert "Слушать в Sonar · Яндекс Музыка, SoundCloud, YouTube Music" in r.text
    assert 'og:image" content="https://i1.sndcdn.com/artworks-000-t500x500.jpg"' in r.text
    assert r.text.count('property="og:title"') == 1 and "общее" not in r.text, "общие теги сайта заменены"
    assert "<title>Star Shopping — Lil Peep · Sonar</title>" in r.text and 'og:locale" content="ru_RU"' in r.text
    en = c.get(f"/en/t/{code}/")
    assert "Listen in Sonar · Yandex Music" in en.text and f"https://try-sonar.ru/en/t/{code}" in en.text
    missing = c.get("/t/zzzzzzz")
    assert missing.status_code == 404 and "нет такой" in missing.text


def test_backslash_in_title_and_strict_ids(api, con):
    c, h = api
    code = c.post("/api/share", headers=h, json=body(t="\\m/ AC\\DC a\\1b")).json()["code"]
    r = c.get(f"/t/{code}")
    assert r.status_code == 200 and "AC\\DC" in r.text, "обратный слеш — не шаблон замены"
    d = shares.normalize({"v": 1, "t": "x", "a": "", "src": "yt", "ids": {"yt": "абвгдежзийк", "sc": "12\n", "ym": "١٢٣"},
                          "sl": "юзер/трек"})
    assert d == {"t": "x", "a": "", "src": "yt", "ids": {}}, "как в JS: только ASCII и вся строка"
    a = c.post("/api/share", headers=h, json={"v": 1, "t": "Intro", "a": "A", "src": "ym", "ids": {}}).json()["code"]
    b = c.post("/api/share", headers=h, json={"v": 1, "t": "Intro", "a": "B", "src": "ym", "ids": {}}).json()["code"]
    assert a != b, "без id — разные исполнители не склеиваются"
    con.execute("UPDATE users SET username = 'mira_new' WHERE login = 'mira'")
    assert c.get(f"/api/share/{code}").json()["by"] == "mira_new", "ник — текущий, а не на момент выдачи"
    assert c.post("/api/share", headers={**h, "content-length": "100000"}, content=b"{}").status_code == 413


def test_open_graph_without_cover_uses_site_card_and_escapes():
    m = shares.og({"t": '<b>"x"</b>', "a": "", "src": "ym", "ids": {"ym": "1"}}, "abcdefg", "de")
    assert m["image"] == "https://try-sonar.ru/og/de/track.png" and m["title"] == '<b>"x"</b>'
    html = shares.page(HEAD, {"t": '<b>"x"</b>', "a": "", "src": "ym", "ids": {}}, "abcdefg", "ru")
    assert "<b>" not in html and "&lt;b&gt;&quot;x&quot;" in html
    assert shares.big_cover("https://i1.sndcdn.com/artworks-1-large.jpg").endswith("-t500x500.jpg")
    assert shares.big_cover("https://avatars.yandex.net/get-music-content/1/a/200x200").endswith("/600x600")


def test_nick_with_dot_kept():
    from sonar import shares
    assert shares.BY_RE.fullmatch("dasha.k") and not shares.BY_RE.fullmatch("a b")
