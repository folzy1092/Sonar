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
        (root / d / "index.html").write_text(HEAD, encoding="utf-8")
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


def test_code_stable_when_twins_added(con):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                " VALUES ('u1', 1, 'mira', 'mira', 'Mira', 1)")
    base = {"v": 1, "t": "Intro", "a": "xx", "src": "sc"}
    first = shares.create(con, "u1", {**base, "ids": {"sc": "123"}})
    second = shares.create(con, "u1", {**base, "ids": {"sc": "123", "ym": "456"}})
    assert first == second
    assert shares.get(con, first)["ids"] == {"sc": "123", "ym": "456"}, "данные обновились"
    # refresh=False готовое не трогает
    shares.create(con, "u1", {**base, "ids": {"sc": "123", "yt": "abcdefghijk"}}, refresh=False)
    assert shares.get(con, first)["ids"] == {"sc": "123", "ym": "456"}
    # другой id или другой сервис — другой код
    assert shares.create(con, "u1", {**base, "ids": {"sc": "124"}}) != first
    assert shares.create(con, "u1", {**base, "src": "ym", "ids": {"sc": "123", "ym": "456"}}) != first
    # без ids — по названию и исполнителю; id выбранного сервиса нет — по всем ids
    a = shares.create(con, "u1", {**base, "ids": {}})
    assert shares.create(con, "u1", {**base, "ids": {}}) == a
    assert shares.create(con, "u1", {**base, "t": "Outro", "ids": {}}) != a
    b = shares.create(con, "u1", {**base, "ids": {"ym": "456"}})
    assert shares.create(con, "u1", {**base, "ids": {"ym": "456"}}) == b
    assert shares.create(con, "u1", {**base, "ids": {"ym": "457"}}) != b


def _user(con):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                " VALUES ('u1', 1, 'mira', 'mira', 'Mira', 1)")


def test_refresh_merges_instead_of_overwriting(con):
    _user(con)
    pc = {"v": 1, "t": "Intro", "a": "xx", "src": "sc", "ids": {"sc": "123", "ym": "456", "yt": "abcdefghijk"},
          "sl": "xx/intro", "play": "yt", "c": "https://i1.sndcdn.com/a-large.jpg", "d": 180}
    code = shares.create(con, "u1", pc)
    # айфон без двойников и без sl / play / c / d: название новое, остальное — как выдал ПК
    assert shares.create(con, "u1", {"v": 1, "t": "Intro (2024)", "a": "xx2", "src": "sc", "ids": {"sc": "123"}}) == code
    got = shares.get(con, code)
    assert (got["t"], got["a"]) == ("Intro (2024)", "xx2")
    assert got["ids"] == {"sc": "123", "ym": "456", "yt": "abcdefghijk"}
    assert (got["sl"], got["play"], got["c"], got["d"]) == ("xx/intro", "yt", "https://i1.sndcdn.com/a-large.jpg", 180)
    # новые значения поверх старых, свежие поля берутся из нового тела
    shares.create(con, "u1", {"v": 1, "t": "Intro", "a": "xx", "src": "sc", "ids": {"sc": "123", "ym": "999"}, "d": 181})
    got = shares.get(con, code)
    assert got["ids"] == {"sc": "123", "ym": "999", "yt": "abcdefghijk"} and got["d"] == 181 and got["sl"] == "xx/intro"


def test_legacy_code_survives_key_change(con):
    _user(con)
    old_data = {"t": "Intro", "a": "xx", "src": "sc", "ids": {"sc": "123", "ym": "456"}, "sl": "xx/intro"}
    legacy_key = json.dumps({"src": "sc", "ids": old_data["ids"]}, sort_keys=True, ensure_ascii=False)
    con.execute("INSERT INTO shares (code, user_id, track_key, data_json, created_at) VALUES ('OldCode', 'u1', ?, ?, 1)",
                (legacy_key, json.dumps(old_data)))
    # инлайн бота (refresh=False): код тот же, новой строки нет, данные не тронуты, ключ переведён
    new = {"v": 1, "t": "Intro", "a": "xx", "src": "sc", "ids": {"sc": "123"}}
    assert shares.create(con, "u1", new, refresh=False) == "OldCode"
    assert con.execute("SELECT COUNT(*) FROM shares").fetchone()[0] == 1
    row = con.execute("SELECT track_key, data_json FROM shares").fetchone()
    assert json.loads(row["track_key"]) == {"src": "sc", "id": "123"} and json.loads(row["data_json"]) == old_data
    # дальше — как обычно: тот же код и слияние
    assert shares.create(con, "u1", {**new, "ids": {"sc": "123", "yt": "abcdefghijk"}}) == "OldCode"
    assert shares.get(con, "OldCode")["ids"] == {"sc": "123", "ym": "456", "yt": "abcdefghijk"}
    assert shares.get(con, "OldCode")["sl"] == "xx/intro"
    # чужой человек и другой id старую строку не забирают
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at)"
                " VALUES ('u2', 2, 'bob', 'bob', 'Bob', 1)")
    assert shares.create(con, "u2", new) != "OldCode"
    assert shares.create(con, "u1", {**new, "ids": {"sc": "124"}}) != "OldCode"
    assert con.execute("SELECT COUNT(*) FROM shares").fetchone()[0] == 3


def test_legacy_row_with_new_key_row_already_present(con):
    _user(con)
    new = {"v": 1, "t": "Intro", "a": "xx", "src": "sc", "ids": {"sc": "123"}}
    fresh = shares.create(con, "u1", new)
    legacy_key = json.dumps({"src": "sc", "ids": {"sc": "123", "ym": "456"}}, sort_keys=True)
    con.execute("INSERT INTO shares (code, user_id, track_key, data_json, created_at) VALUES ('OldCode', 'u1', ?, '{}', 1)",
                (legacy_key,))
    # строка с новым ключом уже есть: UNIQUE не нарушаем, берём её; старая остаётся как была (по коду открывается)
    assert shares.create(con, "u1", new) == fresh
    assert con.execute("SELECT track_key FROM shares WHERE code = 'OldCode'").fetchone()[0] == legacy_key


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
    assert c.post("/api/share", headers=h, json=body(t="x" * 9000)).status_code == 413, "трек — до 8 КБ"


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
