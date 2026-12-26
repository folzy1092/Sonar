"""Сборки из админки (SERVER_PROMPT этап 7): выпуск с GitHub, каналы, отзыв, раздача файлов и манифестов."""
import hashlib
import re
from asyncio import run

import pytest
from fastapi.testclient import TestClient

from sonar import builds
from sonar.admin.auth import AdminAuth
from sonar.builds import BuildError, GitHub
from sonar.config import Settings
from sonar.web import create_app

NOTES = {"ru": "Новое", "en": "New", "uk": "", "es": "", "de": "Neu", "pl": ""}
EXE = b"MZ-fake-installer" * 100
IPA = b"PK-fake-ipa" * 100
APK = b"PK-fake-apk" * 120


def win_release(tag, size=len(EXE)):
    v = tag.removeprefix("windows-v")
    return {"tag_name": tag, "name": f"Sonar {v}", "body": "CI notes", "assets": [
        {"name": f"Sonar_{v}_x64-setup.exe", "url": f"https://api.github.com/a/{tag}/exe", "size": size},
        {"name": f"Sonar_{v}_x64-setup.exe.sig", "url": f"https://api.github.com/a/{tag}/sig", "size": 10}]}


def ios_release(tag, version="0.2.0"):
    return {"tag_name": tag, "name": f"Sonar {version} ({tag.removeprefix('ios-build-')})", "assets": [
        {"name": "Sonar.ipa", "url": f"https://api.github.com/a/{tag}/ipa", "size": len(IPA)}]}


def android_release(tag, version="0.1.0"):
    return {"tag_name": tag, "name": f"Sonar {version} ({tag.removeprefix('android-build-')}) для Android", "assets": [
        {"name": "Sonar.apk", "url": f"https://api.github.com/a/{tag}/apk", "size": len(APK)}]}


class FakeGitHub(GitHub):
    def __init__(self, releases):
        super().__init__(None)
        self.by_tag = {r["tag_name"]: r for r in releases}
        self.feeds = {}          # адрес → JSON, который «отдаёт GitHub» (бета-канал)
        self.feed_calls = 0

    async def json_file(self, url, limit=builds.FEED_MAX_BYTES):
        self.feed_calls += 1
        if url not in self.feeds:
            raise BuildError("github")
        return self.feeds[url]

    async def inbox_on_main(self, tag):
        return tag in self.by_tag

    async def _inbox_releases(self, page, *, limit):
        rows = list(self.by_tag.values())
        start = (page - 1) * limit
        return rows[start:start + limit]

    async def inbox_page(self, page):
        rows = list(self.by_tag.values())
        start = (page - 1) * 16
        return rows[start:start + 16], len(rows) > start + 16

    async def inbox_actions_page(self, platform, page):
        return [], False, False

    async def releases(self):
        return list(self.by_tag.values())

    async def release(self, tag):
        builds.platform_of(tag)
        if tag not in self.by_tag:
            raise BuildError("no_release")
        return self.by_tag[tag]

    async def download(self, url, dest, limit=builds.MAX_BYTES):
        data = (b"SIGNATURE-" + url.encode() if url.endswith("/sig") else IPA if url.endswith("/ipa")
                else APK if url.endswith("/apk") else EXE)
        if len(data) > limit:
            raise BuildError("too_big")
        dest.write_bytes(data)
        return len(data), hashlib.sha256(data).hexdigest()


TAGS = ["windows-v0.1.10", "windows-v0.1.11", "windows-v0.1.12", "windows-v0.1.13", "ios-build-751"]


@pytest.fixture
def gh():
    return FakeGitHub([win_release(t) for t in TAGS[:4]] + [ios_release(TAGS[4]), android_release("android-build-12")])


@pytest.fixture
def client(con, tmp_path, gh):
    password = AdminAuth(con).ensure_factory()  # до create_app: иначе пароль уйдёт только в журнал
    app = create_app(con, Settings(data_dir=tmp_path))
    app.state.github = gh
    c = TestClient(app, base_url="http://testserver")
    c.factory_password = password
    return c


def beta_headers(con, login="folzy", token="btok", banned=0, channel="dev"):
    """Заголовки пользователя с сессией: dev отдаётся только разработчикам (`SONAR_DEV_USERS`, по умолчанию folzy)."""
    from sonar import sessions
    from sonar.db import now_ms
    uid = f"u_{login}"
    con.execute("INSERT OR IGNORE INTO users (id, number, login, username, display_name, created_at, banned) VALUES (?,?,?,?,?,?,?)",
                (uid, abs(hash(login)) % 10**6, login, login, login, now_ms(), banned))
    con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, created_at, last_seen_at)"
                " VALUES (?,?,?,?,?,?,?,?)", (f"s_{token}", uid, sessions._h(token), f"dev-{token}", "ПК", "windows", now_ms(), now_ms()))
    return {"Authorization": f"Bearer {token}", "X-Sonar-Channel": channel}


def pub(con, tmp_path, gh, tag, channel="release", notes=NOTES):
    return run(builds.publish(con, tmp_path, gh, tag, channel, notes, "folzy"))


def test_publish_windows_keeps_signature_and_file(con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "windows-v0.1.10")
    assert (b.platform, b.channel, b.version, b.build) == ("windows", "release", "0.1.10", None)
    assert b.signature == "SIGNATURE-https://api.github.com/a/windows-v0.1.10/sig"
    assert b.notes == {"ru": "Новое", "en": "New", "de": "Neu"}
    assert builds.file_path(tmp_path, b).read_bytes() == EXE
    assert b.sha256 == hashlib.sha256(EXE).hexdigest() and b.size == len(EXE)


def test_publish_ios_takes_version_from_title(con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "ios-build-751", "beta")
    assert (b.platform, b.channel, b.version, b.build, b.signature) == ("ios", "beta", "0.2.0", 751, None)


def test_publish_rejects_bad_input(con, tmp_path, gh):
    for tag, chan, notes, code in [("../../etc", "release", NOTES, "bad_tag"),
                                   ("windows-v0.1.10", "nightly", NOTES, "bad_channel"),
                                   ("windows-v0.1.10", "release", {**NOTES, "en": " "}, "no_notes"),
                                   ("windows-v0.1.10", "release", {**NOTES, "ru": "x" * 4001}, "too_long"),
                                   ("windows-v9.9.9", "release", NOTES, "no_release")]:
        with pytest.raises(BuildError) as err:
            pub(con, tmp_path, gh, tag, chan, notes)
        assert err.value.code == code
    assert builds.listing(con) == []


def test_plan_needs_assets():
    with pytest.raises(BuildError, match="no_assets"):
        builds.plan({**win_release("windows-v0.1.10"), "assets": win_release("windows-v0.1.10")["assets"][:1]})
    with pytest.raises(BuildError, match="no_version"):
        builds.plan({**ios_release("ios-build-1"), "name": "whatever"})
    with pytest.raises(BuildError, match="no_assets"):
        builds.plan({**ios_release("ios-build-1"), "assets": []})


def test_size_mismatch_is_not_published(con, tmp_path):
    gh = FakeGitHub([win_release("windows-v0.1.10", size=5)])
    with pytest.raises(BuildError, match="github"):
        pub(con, tmp_path, gh, "windows-v0.1.10")
    assert builds.listing(con) == []


def test_keeps_last_three_per_channel_and_deletes_files(con, tmp_path, gh):
    first = pub(con, tmp_path, gh, "windows-v0.1.10")
    for tag in TAGS[1:4]:
        pub(con, tmp_path, gh, tag)
    pub(con, tmp_path, gh, "windows-v0.1.10", "beta")  # другой канал не считается
    rel = [b.tag for b in builds.listing(con) if b.channel == "release"]
    assert sorted(rel) == ["windows-v0.1.11", "windows-v0.1.12", "windows-v0.1.13"]
    assert not builds.build_dir(tmp_path, "release", "windows", first.tag).exists()
    assert builds.file_path(tmp_path, builds.pinned(con, "windows", "beta", "windows-v0.1.10")).exists()


def test_republish_restores_and_updates_notes(con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "windows-v0.1.10")
    builds.set_revoked(con, b.id, True)
    again = pub(con, tmp_path, gh, "windows-v0.1.10", notes={**NOTES, "en": "Fixed"})
    assert (again.id, again.revoked, again.notes["en"]) == (b.id, False, "Fixed")
    with pytest.raises(BuildError, match="no_build"):
        builds.set_revoked(con, 999, True)


def test_republish_old_build_keeps_newer_current(con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    pub(con, tmp_path, gh, "windows-v0.1.11")
    pub(con, tmp_path, gh, "windows-v0.1.10", notes={**NOTES, "en": "Typo fixed"})
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.11"


def test_beta_gets_later_release_hotfix(con, tmp_path, gh):
    gh.by_tag["windows-v0.1.12"]["published_at"] = "2026-12-01T00:00:00Z"
    gh.by_tag["windows-v0.1.11"]["published_at"] = "2026-12-02T00:00:00Z"
    pub(con, tmp_path, gh, "windows-v0.1.12", "beta")
    pub(con, tmp_path, gh, "windows-v0.1.11", "release")  # хотфикс релиза позже беты
    assert builds.current(con, "windows", "beta").tag == "windows-v0.1.11"
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.11"


def test_failed_publish_of_new_tag_leaves_no_folder(con, tmp_path, gh):
    async def broken_sig(url, dest, limit=builds.MAX_BYTES):
        if url.endswith("/sig"):
            raise BuildError("github")
        return await FakeGitHub.download(gh, url, dest, limit)
    gh.download = broken_sig
    with pytest.raises(BuildError, match="github"):
        pub(con, tmp_path, gh, "windows-v0.1.10")
    assert not builds.build_dir(tmp_path, "release", "windows", "windows-v0.1.10").exists()


def test_beta_sees_newer_release_release_ignores_beta(con, tmp_path, gh):
    # The release is later, not tied: the beta channel wins a real timestamp tie.
    gh.by_tag["windows-v0.1.10"]["published_at"] = "2026-12-01T00:00:00Z"
    gh.by_tag["windows-v0.1.11"]["published_at"] = "2026-12-02T00:00:00Z"
    pub(con, tmp_path, gh, "windows-v0.1.10", "beta")
    assert builds.current(con, "windows", "release") is None
    assert builds.current(con, "windows", "beta").tag == "windows-v0.1.10"
    pub(con, tmp_path, gh, "windows-v0.1.11", "release")
    assert builds.current(con, "windows", "beta").tag == "windows-v0.1.11"


def test_windows_feed_tauri_format_channel_header_and_lang(client, con, tmp_path, gh):
    assert client.get("/api/updates/windows/release.json").status_code == 404, "404 — tauri идёт на GitHub"
    pub(con, tmp_path, gh, "windows-v0.1.10", "beta")
    assert client.get("/api/updates/windows/release.json").status_code == 404
    # Бета без права (нет сессии) — не 404 «нет канала», а ответ релиза; сборки админки в бете видит только свой логин.
    assert client.get("/api/updates/windows/release.json", headers={"X-Sonar-Channel": "beta"}).status_code == 404
    r = client.get("/api/updates/windows/release.json", headers={**beta_headers(con), "X-Sonar-Lang": "de-DE"})
    j = r.json()
    assert r.headers["cache-control"] == "private, no-store"     # бета — закрытая сборка с личной ссылкой
    assert (j["version"], j["notes"]) == ("0.1.10", "Neu")
    assert re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", j["pub_date"])
    win = j["platforms"]["windows-x86_64"]
    # бета — закрытая сборка: адрес с подписью на сутки (?u=&e=&s=)
    assert win["url"].startswith("https://try-sonar.ru/downloads/beta/windows-v0.1.10/Sonar-setup.exe?u=u_folzy&e=")
    assert win["signature"].startswith("SIGNATURE-")
    # язык без описания — английское; стабильный канал старым именем
    assert client.get("/api/updates/windows/beta.json?lang=pl", headers=beta_headers(con, token="b2")).json()["notes"] == "New"
    pub(con, tmp_path, gh, "windows-v0.1.11")
    assert client.get("/api/updates/windows/x.json", headers={"X-Sonar-Channel": "stable"}).json()["version"] == "0.1.11"
    assert client.get("/api/updates/windows/nightly.json").status_code == 404


def test_ios_feed_format(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "ios-build-751")
    j = client.get("/api/updates/ios/release.json?lang=ru").json()
    assert j == {"published_at": builds.current(con, "ios", "release").published_at, "pinned": False,
                 "enabled": True, "build": 751, "version": "0.2.0", "minimum_build": 0, "title": "Sonar 0.2.0",
                 "notes": "Новое", "ipa_url": "https://try-sonar.ru/downloads/release/ios-build-751/Sonar.ipa",
                 "url": "https://try-sonar.ru/#download"}


def test_downloads_fallback_current_pinned_and_revoked(client, con, tmp_path, gh):
    assert client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False).status_code == 404   # *-latest — только dev
    b = pub(con, tmp_path, gh, "windows-v0.1.10")
    r = client.get("/downloads/release/Sonar-setup.exe")
    assert r.content == EXE and r.headers["content-type"] == "application/octet-stream"
    assert 'filename="Sonar-setup.exe"' in r.headers["content-disposition"]
    assert client.get("/downloads/release/windows-v0.1.10/Sonar-setup.exe").content == EXE
    assert client.head("/downloads/release/windows-v0.1.10/Sonar-setup.exe").status_code == 200
    # Range и ETag — докачка и кэш
    part = client.get("/downloads/release/Sonar-setup.exe", headers={"Range": "bytes=0-1"})
    assert (part.status_code, part.content) == (206, b"MZ")
    assert r.headers["etag"] and r.headers["accept-ranges"] == "bytes"
    # чужие имена и пути
    for path in ("/downloads/release/passwd", "/downloads/release/windows-v0.1.10/Sonar.ipa",
                 "/downloads/nightly/Sonar-setup.exe", "/downloads/release/..%2F..%2Fdb/Sonar-setup.exe",
                 "/downloads/beta/windows-v0.1.10/Sonar-setup.exe"):
        assert client.get(path, follow_redirects=False).status_code == 404, path
    builds.set_revoked(con, b.id, True)
    assert client.get("/downloads/release/windows-v0.1.10/Sonar-setup.exe").status_code == 404
    assert client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False).status_code == 404


def test_manifest_only_own_ipa_and_escaped(client):
    ok = client.get("/api/updates/manifest.plist", params={
        "fetchurl": "https://try-sonar.ru/downloads/release/ios-build-751/Sonar.ipa", "name": 'S<o>"nar',
        "version": "0.2.0"})
    assert ok.status_code == 200 and ok.headers["content-type"].startswith("application/xml")
    assert "S&lt;o&gt;&quot;nar" in ok.text and "<string>com.folzy.sonar</string>" in ok.text
    assert client.get("/api/updates/manifest.plist",
                      params={"fetchurl": "http://127.0.0.1:8123/Sonar.ipa"}).status_code == 200
    for url in ("https://evil.example/Sonar.ipa", "http://try-sonar.ru/downloads/x.ipa",
                "https://try-sonar.ru/api/secret", "https://try-sonar.ru/downloads/x.ipa?a=1",
                "http://127.0.0.1/Sonar.ipa", "http://localhost:80/x.ipa", ""):
        assert client.get("/api/updates/manifest.plist", params={"fetchurl": url}).status_code == 400, url
    bad = client.get("/api/updates/manifest.plist", params={
        "fetchurl": "http://127.0.0.1:8123/Sonar.ipa", "bundleid": "com.x</string>"})
    assert bad.status_code == 400


def test_hosts_and_token_only_for_github():
    assert builds.allowed("https://objects.githubusercontent.com/x")
    assert builds.allowed("https://release-assets.githubusercontent.com/x")
    for url in ("http://github.com/x", "https://github.com.evil.io/x", "https://evil.io/github.com",
                "file:///etc/passwd", "https://169.254.169.254/"):
        assert not builds.allowed(url), url
    gh = GitHub("ghp_secret")
    assert gh._headers("https://api.github.com/x")["Authorization"] == "Bearer ghp_secret"
    assert "Authorization" not in gh._headers("https://objects.githubusercontent.com/x")
    assert "Authorization" not in GitHub("  ")._headers("https://api.github.com/x")


def test_download_refuses_foreign_host_without_network(tmp_path):
    with pytest.raises(BuildError, match="bad_host"):
        run(GitHub().download("https://evil.io/x", tmp_path / "f"))
    assert list(tmp_path.iterdir()) == []


# ---- админка ----

def admin(client, con):
    from tests.test_admin import NEW_PASSWORD, csrf_of
    password = client.factory_password
    page = client.get("/admin/login")
    client.post("/admin/login", data={"login": "folzy", "password": password, "csrf": csrf_of(page.text)})
    page = client.get("/admin/password")
    client.post("/admin/password", data={"csrf": csrf_of(page.text), "old": password, "new": NEW_PASSWORD,
                                         "again": NEW_PASSWORD})
    return csrf_of(client.get("/admin/builds").text)


def test_admin_publish_revoke_restore_with_audit(client, con):
    token = admin(client, con)
    page = client.get("/admin/builds")
    assert "windows-v0.1.13" in page.text and "ios-build-751" in page.text
    form = client.get("/admin/builds?tag=windows-v0.1.13").text
    assert 'name="tag" value="windows-v0.1.13"' in form and "CI notes</textarea>" in form
    data = {"csrf": token, "tag": "windows-v0.1.13", "channel": "beta", "notes_ru": "Новое", "notes_en": "New"}
    r = client.post("/admin/builds/publish", data=data, follow_redirects=False)
    assert r.headers["location"] == "/admin/builds?m=published"
    b = builds.current(con, "windows", "beta")
    assert b.tag == "windows-v0.1.13" and b.published_by == "folzy"
    r = client.post("/admin/builds/publish", data={**data, "notes_en": ""}, follow_redirects=False)
    assert "e=no_notes" in r.headers["location"] and "tag=windows-v0.1.13" in r.headers["location"]
    assert "e=csrf" in client.post("/admin/builds/publish", data={**data, "csrf": "x"},
                                   follow_redirects=False).headers["location"]
    assert "m=revoked" in client.post(f"/admin/builds/{b.id}/revoke", data={"csrf": token},
                                      follow_redirects=False).headers["location"]
    assert builds.current(con, "windows", "beta") is None
    assert "m=restored" in client.post(f"/admin/builds/{b.id}/restore", data={"csrf": token},
                                       follow_redirects=False).headers["location"]
    actions = [r[0] for r in con.execute("SELECT action FROM admin_audit ORDER BY id")]
    assert {"publish_build", "revoke_build", "restore_build"} <= set(actions)


def test_admin_builds_needs_login(client):
    assert client.get("/admin/builds", follow_redirects=False).headers["location"] == "/admin/login"
    assert client.post("/admin/builds/publish", data={}, follow_redirects=False).status_code in (303, 307)


# ---- бета: только свои, прямо с GitHub; релиз — только с сайта ----

LATEST = {"version": "0.2.272", "notes": "CI", "pub_date": "2026-11-26T05:00:00Z",
          "platforms": {"windows-x86_64": {"signature": "sig", "url": "https://github.com/x/y/releases/download/windows-v0.2.272/Sonar.exe"}}}


def test_owner_gets_github_beta_and_everyone_else_gets_the_release(client, con, tmp_path, gh):
    gh.by_tag["windows-v0.1.10"]["published_at"] = "2026-11-25T00:00:00Z"
    gh.feeds[builds.BETA_FEEDS["windows"]] = LATEST
    pub(con, tmp_path, gh, "windows-v0.1.10")                                   # то, что выпущено на сайте
    mine = client.get("/api/updates/windows/release.json", headers=beta_headers(con)).json()
    assert mine == LATEST                                                       # свой логин — сборка CI как есть
    other = beta_headers(con, login="mira", token="m1")
    assert client.get("/api/updates/windows/release.json", headers=other).json()["version"] == "0.1.10"
    # без сессии и со старым клиентом, у которого включена «Бета», — тоже только релиз с сайта
    assert client.get("/api/updates/windows/beta.json").json()["version"] == "0.1.10"
    assert client.get("/api/updates/windows/release.json", headers={"X-Sonar-Channel": "beta"}).json()["version"] == "0.1.10"


def test_beta_ios_has_no_github_feed(client, con, gh):
    # у iPhone ленты на GitHub нет (2026-12-02): бета — только то, что CI объявил через `/ci` или владелец в админке
    assert "ios" not in builds.BETA_FEEDS
    assert client.get("/api/updates/ios/beta.json", headers=beta_headers(con)).status_code == 404
    assert client.get("/api/updates/ios/beta.json").status_code == 404           # чужому тоже: релиза нет


def test_banned_owner_session_is_not_beta(client, con, gh):
    gh.feeds[builds.BETA_FEEDS["windows"]] = LATEST
    headers = beta_headers(con, banned=1)
    r = client.get("/api/updates/windows/release.json", headers=headers)
    assert r.status_code == 404                                                  # а не бета


def test_beta_list_comes_from_env(client, con, gh, monkeypatch):
    gh.feeds[builds.BETA_FEEDS["windows"]] = LATEST
    monkeypatch.setenv("SONAR_DEV_USERS", "lev, Mira")
    assert client.get("/api/updates/windows/beta.json", headers=beta_headers(con, "mira", "t1")).json() == LATEST
    assert client.get("/api/updates/windows/beta.json", headers=beta_headers(con, "folzy", "t2")).status_code == 404


def test_beta_is_cached_and_survives_a_github_outage(client, con, gh, monkeypatch):
    gh.feeds[builds.BETA_FEEDS["windows"]] = LATEST
    h = beta_headers(con)
    assert client.get("/api/updates/windows/beta.json", headers=h).json() == LATEST
    assert client.get("/api/updates/windows/beta.json", headers=h).json() == LATEST
    assert gh.feed_calls == 1                                                    # второй раз — из кэша
    monkeypatch.setattr("sonar.api.updates.BETA_CACHE_S", 0)
    gh.feeds.clear()                                                             # GitHub лёг
    assert client.get("/api/updates/windows/beta.json", headers=h).json() == LATEST   # отдаём прежний, не «обновлений нет»


def test_beta_falls_back_to_admin_build_when_github_is_silent_or_odd(client, con, tmp_path, gh):
    h = beta_headers(con)
    pub(con, tmp_path, gh, "windows-v0.1.10", "beta")
    assert client.get("/api/updates/windows/beta.json", headers=h).json()["version"] == "0.1.10"     # GitHub молчит
    gh.feeds[builds.BETA_FEEDS["windows"]] = {"version": "9.9.9"}                # не тот формат: без платформ и подписи
    assert client.get("/api/updates/windows/beta.json", headers=h).json()["version"] == "0.1.10"


def test_github_feed_hosts_are_whitelisted():
    assert builds.allowed(builds.BETA_FEEDS["windows"])
    assert not builds.allowed("https://raw.githubusercontent.com.evil.example/x.json")
    assert not builds.allowed("http://raw.githubusercontent.com/x.json")


# ---- аудитория, обязательность, бета → релиз, CI (ADMIN.md §2, SERVER_PROMPT этап 7 п. 4) ----

def test_audience_build_is_seen_only_by_its_people(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    lev = beta_headers(con, login="lev", token="l1")
    mira = beta_headers(con, login="mira", token="m1")
    ids = builds.resolve_audience(con, "@lev")
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.11", "release", NOTES, "folzy", audience=ids))
    rel = lambda h=None: client.get("/api/updates/windows/release.json", headers={**(h or {}), "X-Sonar-Channel": "release"}).json()["version"]  # noqa: E731
    assert rel(lev) == "0.1.11"
    assert rel(mira) == "0.1.10" and rel() == "0.1.10"
    # кнопка «Скачать» на сайте без сессии — только сборка для всех
    r = client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False)
    assert r.status_code == 200
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.10"


def test_resolve_audience_refuses_unknown_and_empty_means_everyone(con):
    beta_headers(con, login="lev", token="l1")
    assert builds.resolve_audience(con, "  ") is None
    assert builds.resolve_audience(con, "lev, @LEV") == ["u_lev"]
    with pytest.raises(BuildError, match="bad_audience"):
        builds.resolve_audience(con, "lev ghost")


def test_parse_audience_splits_percent_and_names(con):
    beta_headers(con, login="lev", token="l1")
    assert builds.parse_audience(con, "") == (None, None, False)
    assert builds.parse_audience(con, "25%") == (None, 25, False)
    assert builds.parse_audience(con, "lev 10%") == (["u_lev"], 10, False)
    assert builds.parse_audience(con, "DEEP") == (None, None, True)
    assert builds.parse_audience(con, "lev, deep 10%") == (["u_lev"], 10, True)
    for bad in ("0%", "100%", "150%", "10% 20%", "ghost 10%"):
        with pytest.raises(BuildError, match="bad_audience"):
            builds.parse_audience(con, bad)


def test_rollout_bucket_is_stable_and_roughly_fair():
    uids = [f"u{i}" for i in range(2000)]
    first = {u for u in uids if builds.in_rollout("windows", u, 30)}
    assert first == {u for u in uids if builds.in_rollout("windows", u, 30)}
    assert 450 < len(first) < 750
    assert first <= {u for u in uids if builds.in_rollout("windows", u, 60)}   # шире процент — те же люди и ещё


def test_rollout_build_is_seen_only_by_its_bucket(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    heads = {f"p{i}": beta_headers(con, login=f"p{i}", token=f"t{i}") for i in range(40)}
    ids = {login: con.execute("SELECT id FROM users WHERE login = ?", (login,)).fetchone()[0] for login in heads}
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.11", "release", NOTES, "folzy", rollout=50))
    b = builds.current(con, "windows", "release")
    assert b.tag == "windows-v0.1.10"                       # без сессии — сборка для всех
    rel = lambda h: client.get("/api/updates/windows/release.json", headers={**h, "X-Sonar-Channel": "release"}).json()["version"]  # noqa: E731
    seen = {login for login, h in heads.items() if rel(h) == "0.1.11"}
    assert seen == {login for login in heads if builds.in_rollout("windows", ids[login], 50)}
    assert 0 < len(seen) < 40
    r = client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False)
    assert r.status_code == 200 and builds.current(con, "windows", "release").tag == "windows-v0.1.10"
    new = builds.pinned(con, "windows", "release", "windows-v0.1.11")
    assert new.rollout == 50
    assert set(builds.recipient_ids(con, new)) == {ids[login] for login in seen}
    assert builds.recipient_ids(con, builds.pinned(con, "windows", "release", "windows-v0.1.10")) is None


def test_rollout_and_names_together_and_promote_resets(con, tmp_path, gh):
    lev = beta_headers(con, login="lev", token="l1")
    assert lev
    b = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    ids, pct, deep = builds.parse_audience(con, "lev 1%")
    b = builds.configure(con, b.id, ids, "", rollout=pct, deep=deep)
    assert b.audience == ("u_lev",) and b.rollout == 1
    assert builds.visible_to(b, "u_lev") and not builds.visible_to(b, None)
    assert builds.audience_label(con, b) == "lev 1%"
    rel = builds.promote(con, tmp_path, b.id, "folzy")
    assert rel.audience is None and rel.rollout is None and builds.visible_to(rel, None)
    assert builds.configure(con, b.id, None, "").rollout is None


def test_minimum_in_feeds_and_validated(client, con, tmp_path, gh):
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.12", "release", NOTES, "folzy", minimum="0.1.5"))
    run(builds.publish(con, tmp_path, gh, "ios-build-751", "release", NOTES, "folzy", minimum="700"))
    assert client.get("/api/updates/windows/release.json").json()["minimum_version"] == "0.1.5"
    assert client.get("/api/updates/ios/release.json").json()["minimum_build"] == 700
    with pytest.raises(BuildError, match="bad_minimum"):
        run(builds.publish(con, tmp_path, gh, "ios-build-751", "release", NOTES, "folzy", minimum="0.2.0"))
    b = builds.current(con, "ios", "release")
    assert builds.configure(con, b.id, None, "").minimum is None
    assert client.get("/api/updates/ios/release.json").json()["minimum_build"] == 0


def test_promote_beta_to_release_shares_files(client, con, tmp_path, gh):
    beta = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    builds.configure(con, beta.id, builds.resolve_audience(con, ""), "0.1.0")
    rel = builds.promote(con, tmp_path, beta.id, "folzy")
    assert rel.channel == "release" and rel.audience is None and rel.minimum == "0.1.0"
    assert rel.signature == beta.signature and rel.notes == beta.notes
    a, b = builds.file_path(tmp_path, beta), builds.file_path(tmp_path, rel)
    assert b.read_bytes() == a.read_bytes()
    assert client.get("/api/updates/windows/release.json").json()["version"] == "0.1.13"
    with pytest.raises(BuildError, match="bad_target"):
        builds.promote(con, tmp_path, rel.id, "folzy")


def test_admin_promote_configure_and_broadcast(client, con, tmp_path, gh):
    token = admin(client, con)
    beta_headers(con, login="lev", token="l1")
    con.execute("UPDATE users SET tg_id = 42 WHERE login = 'lev'")
    sent = []
    client.app.state.on_broadcast = lambda html, ids: sent.append((html, ids)) or 1
    b = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    r = client.post(f"/admin/builds/{b.id}/configure", data={"csrf": token, "audience": "ghost", "minimum": ""},
                    follow_redirects=False)
    assert "e=bad_audience" in r.headers["location"]
    r = client.post(f"/admin/builds/{b.id}/configure", data={"csrf": token, "audience": "lev", "minimum": "0.1.1"},
                    follow_redirects=False)
    assert "m=configured" in r.headers["location"]
    assert builds.get(con, b.id).audience == ("u_lev",)
    assert "кому: 1" in client.get("/admin/builds?p=windows&c=beta").text
    r = client.post(f"/admin/builds/{b.id}/promote", data={"csrf": token, "notify": "1"}, follow_redirects=False)
    assert "m=promoted" in r.headers["location"]
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.13"
    assert sent and "0.1.13" in sent[0][0] and sent[0][1] is None
    r = client.post("/admin/broadcast", data={"csrf": token, "text": "<b>привет</b>", "audience": "lev"},
                    follow_redirects=False)
    assert "m=broadcast_sent" in r.headers["location"]
    assert "&lt;b&gt;привет" in sent[-1][0] and sent[-1][1] == ["u_lev"]
    assert "e=broadcast_empty" in client.post("/admin/broadcast", data={"csrf": token, "text": " "},
                                              follow_redirects=False).headers["location"]
    actions = {r[0] for r in con.execute("SELECT action FROM admin_audit")}
    assert {"promote_build", "configure_build", "broadcast"} <= actions


def test_ci_announce_records_receipt_without_publication(client, con, gh, monkeypatch):
    assert client.post("/api/updates/ci", json={"tag": "windows-v0.1.13"}).status_code == 404   # токена нет — адреса нет
    monkeypatch.setenv("SONAR_CI_TOKEN", "c" * 40)
    assert client.post("/api/updates/ci", json={"tag": "windows-v0.1.13"},
                       headers={"Authorization": "Bearer nope"}).status_code == 401
    assert client.post("/api/updates/ci", json={"tag": "../x"},
                       headers={"Authorization": "Bearer " + "c" * 40}).status_code == 400
    for _ in range(2):
        r = client.post("/api/updates/ci", json={"tag": "windows-v0.1.13"}, headers={"Authorization": "Bearer " + "c" * 40})
        assert r.status_code == 202 and r.json()["channel"] == "dev"
    receipts = con.execute("SELECT platform,tag FROM build_inbox_receipts").fetchall()
    assert [tuple(row) for row in receipts] == [("windows", "windows-v0.1.13")]
    assert builds.listing(con) == []
    assert all(builds.current(con, "windows", c) is None for c in builds.CHANNELS)
    assert builds.selected_id(con, "windows", "dev") is None



@pytest.mark.parametrize("raw,expected_status", [
    ("0123456789abcdef" * 2, 202),
    ("  " + "0123456789abcdef" * 2 + "\n", 202),
    ("0" * 31, 404),
    ("0" * 31 + " " + "1", 404),
    ("0" * 32 + "\x07", 404),
    ("0" * 32 + "é", 404),
])
def test_ci_startup_and_bearer_use_same_effective_secret(client, con, monkeypatch, raw, expected_status):
    from sonar import startup_environment

    monkeypatch.setenv("SONAR_CI_TOKEN", raw)
    warning = next((f for f in startup_environment.inspect() if f.name == "SONAR_CI_TOKEN"), None)
    assert (warning is None) == (expected_status == 202)
    token = "0123456789abcdef" * 2
    assert client.post("/api/updates/ci", json={"tag": "ios-build-751"},
                       headers={"Authorization": "Bearer " + token}).status_code == expected_status
    if expected_status == 202:
        assert client.post("/api/updates/ci", json={"tag": "ios-build-751"},
                           headers={"Authorization": "Bearer " + "0" * 32}).status_code == 401
    assert con.execute("SELECT COUNT(*) FROM build_inbox_receipts").fetchone()[0] == (expected_status == 202)
    if warning is not None:
        assert raw not in warning.line()


def test_beta_prefers_newer_server_build_over_stale_github_feed(client, con, tmp_path, gh):
    gh.feeds[builds.BETA_FEEDS["windows"]] = {**LATEST, "version": "0.1.11"}
    pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    assert client.get("/api/updates/windows/beta.json", headers=beta_headers(con)).json()["version"] == "0.1.13"


def test_promoted_release_survives_beta_prune(con, tmp_path, gh):
    beta = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    rel = builds.promote(con, tmp_path, beta.id, "folzy")
    builds.prune(con, tmp_path, "windows", "beta", keep=0)       # бету снесли — файл релиза (жёсткая ссылка) жив
    assert builds.file_path(tmp_path, rel).read_bytes() == EXE


def test_closed_build_files_need_signed_link_or_session(client, con, tmp_path, gh):
    import urllib.parse
    beta = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    path = "/downloads/beta/windows-v0.1.13/Sonar-setup.exe"
    assert client.get(path).status_code == 404                                    # без подписи и сессии — нет
    owner = beta_headers(con)
    url = client.get("/api/updates/windows/beta.json", headers=owner).json()["platforms"]["windows-x86_64"]["url"]
    parts = urllib.parse.urlsplit(url)
    assert parts.path == path and "s=" in parts.query
    assert client.get(f"{path}?{parts.query}").status_code == 200                 # ссылка из ответа работает без сессии
    q = dict(urllib.parse.parse_qsl(parts.query))
    assert client.get(f"{path}?{urllib.parse.urlencode({**q, 'u': 'u_mira'})}").status_code == 404   # чужой u — подпись не та
    assert client.get(f"{path}?{urllib.parse.urlencode({**q, 'e': '1'})}").status_code == 404        # просрочена
    # сессия беты тоже открывает; кнопка «Скачать» беты без сессии — релиз (его нет → 404: запас на GitHub только dev)
    assert client.get(path, headers={"Authorization": owner["Authorization"]}).status_code == 200
    assert client.get("/downloads/beta/Sonar-setup.exe", follow_redirects=False).status_code == 404
    # манифест принимает подписанную ссылку
    r = client.get("/api/updates/manifest.plist", params={"fetchurl": url.replace("/Sonar-setup.exe", "/Sonar.ipa")})
    assert r.status_code == 200
    assert beta.channel == "beta"


def test_beta_link_is_short_lived_and_rechecks_rights(client, con, tmp_path, gh):
    """Ссылка беты живёт полчаса, не кэшируется и не переживает отзыв доступа, бан или отзыв сборки."""
    import urllib.parse
    from sonar.api import updates as upd
    from sonar.db import now_ms
    from test_build_channels import login
    pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    path = "/downloads/beta/windows-v0.1.13/Sonar-setup.exe"
    tester = login(con, "lev", "t" * 40, channel="beta", beta=1)
    feed = client.get("/api/updates/windows/beta.json", headers=tester)
    assert feed.headers["cache-control"] == "private, no-store"     # в ленте — личная ссылка
    url = feed.json()["platforms"]["windows-x86_64"]["url"]
    q = dict(urllib.parse.parse_qsl(urllib.parse.urlsplit(url).query))
    assert q["u"] == "u_lev" and 0 < int(q["e"]) - now_ms() <= upd.LINK_TTL_MS == 30 * 60 * 1000
    r = client.get(f"{path}?{urllib.parse.urlencode(q)}", follow_redirects=False)
    assert r.status_code == 200 and r.headers["cache-control"] == "private, no-store"
    assert client.get(f"{path}?{urllib.parse.urlencode(q)}").status_code == 200       # повтор в пределах срока — тот же человек
    assert client.get(f"{path}?{urllib.parse.urlencode({**q, 's': '0' * 32})}").status_code == 404
    for bad in ({"s": "é" * 32}, {"e": "9" * 5000}, {"e": "²" * 13}, {"s": q["s"].upper()}):   # мусор — 404, не 500
        assert client.get(f"{path}?{urllib.parse.urlencode({**q, **bad})}").status_code == 404
    con.execute("UPDATE users SET beta = 0 WHERE id = 'u_lev'")                         # доступ отозван
    assert client.get(f"{path}?{urllib.parse.urlencode(q)}").status_code == 404
    con.execute("UPDATE users SET beta = 1, banned = 1 WHERE id = 'u_lev'")             # бан
    assert client.get(f"{path}?{urllib.parse.urlencode(q)}").status_code == 404
    con.execute("UPDATE users SET banned = 0 WHERE id = 'u_lev'")
    assert client.get(f"{path}?{urllib.parse.urlencode(q)}").status_code == 200
    con.execute("UPDATE builds SET revoked = 1 WHERE tag = 'windows-v0.1.13'")          # сборку отозвали
    assert client.get(f"{path}?{urllib.parse.urlencode(q)}").status_code == 404


def test_beta_feed_never_reaches_plain_account(client, con, tmp_path, gh):
    from test_build_channels import login
    pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    plain = login(con, "mira", "m" * 40, channel="beta")
    r = client.get("/api/updates/windows/beta.json", headers=plain)
    assert r.status_code != 200 or r.json().get("version") != "0.1.13"
    assert client.get("/downloads/beta/windows-v0.1.13/Sonar-setup.exe", headers={"Authorization": plain["Authorization"]}).status_code == 404


def test_ci_rerun_keeps_owner_edits(client, con, tmp_path, gh, monkeypatch):
    monkeypatch.setenv("SONAR_CI_TOKEN", "c" * 40)
    b = run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "dev", {"ru": "моё", "en": "mine"}, "folzy"))
    with client:
        assert client.post("/api/updates/ci", json={"tag": "windows-v0.1.13"},
                           headers={"Authorization": "Bearer " + "c" * 40}).status_code == 202
        client.get("/api/updates/windows/release.json")
    assert builds.get(con, b.id) == b
    assert con.execute("SELECT COUNT(*) FROM build_inbox_receipts WHERE tag=?", (b.tag,)).fetchone()[0] == 1


def test_broadcast_duplicate_is_refused(con):
    from types import SimpleNamespace
    from sonar.bot import people
    people._recent.clear()
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con))
    assert people.broadcast(ctx, "<b>x</b>", None) == 0
    assert people.broadcast(ctx, "<b>x</b>", None) is None
    assert people.broadcast(ctx, "<b>x</b>", ["u1"]) == 0          # другим людям — можно


def test_admin_configure_percent_shows_tag(client, con, tmp_path, gh):
    token = admin(client, con)
    b = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    r = client.post(f"/admin/builds/{b.id}/configure", data={"csrf": token, "audience": "20%", "minimum": ""},
                    follow_redirects=False)
    assert "m=configured" in r.headers["location"]
    assert builds.get(con, b.id).rollout == 20
    page = client.get("/admin/builds?p=windows&c=beta").text
    assert "20% людей" in page and 'value="20%"' in page
    r = client.post(f"/admin/builds/{b.id}/configure", data={"csrf": token, "audience": "120%", "minimum": ""},
                    follow_redirects=False)
    assert "e=bad_audience" in r.headers["location"]


def _bucket_users(con, n=40, percent=50):
    heads = {f"p{i}": beta_headers(con, login=f"p{i}", token=f"t{i}") for i in range(n)}
    ids = {login: con.execute("SELECT id FROM users WHERE login = ?", (login,)).fetchone()[0] for login in heads}
    inside = next(lg for lg in heads if builds.in_rollout("windows", ids[lg], percent))
    outside = next(lg for lg in heads if not builds.in_rollout("windows", ids[lg], percent))
    return heads, inside, outside


def test_prune_keeps_last_build_for_everyone(con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    for tag in ("windows-v0.1.11", "windows-v0.1.12", "windows-v0.1.13"):
        run(builds.publish(con, tmp_path, gh, tag, "release", NOTES, "folzy", rollout=30))
    tags = {b.tag for b in builds.listing(con)}
    assert "windows-v0.1.10" in tags and len(tags) == 4          # три процентом сверху не выдавили сборку для всех
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.10"
    pub(con, tmp_path, gh, "windows-v0.1.10")                      # повтор — ничего лишнего не удаляет
    assert len(builds.listing(con)) == 4


def test_bad_percent_in_db_is_closed_not_open(con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "windows-v0.1.13")
    for bad in ('{"ids": [], "percent": true}', '{"ids": [], "percent": 100}', '{"ids": [], "percent": "50"}',
                '{"ids": ["u_lev"], "percent": 0}'):
        con.execute("UPDATE builds SET audience_json = ? WHERE id = ?", (bad, b.id))
        got = builds.get(con, b.id)
        assert not builds.visible_to(got, None) and not builds.visible_to(got, "u_mira")
        assert builds.recipient_ids(con, got) is not None
    assert builds.visible_to(builds.get(con, b.id), "u_lev")


def test_rollout_download_by_signed_link_and_session(client, con, tmp_path, gh):
    import urllib.parse
    pub(con, tmp_path, gh, "windows-v0.1.10")
    heads, inside, outside = _bucket_users(con)
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.11", "release", NOTES, "folzy", rollout=50))
    path = "/downloads/release/windows-v0.1.11/Sonar-setup.exe"
    rel = {**heads[inside], "X-Sonar-Channel": "release"}
    url = client.get("/api/updates/windows/release.json", headers=rel).json()["platforms"]["windows-x86_64"]["url"]
    parts = urllib.parse.urlsplit(url)
    assert parts.path == path and "s=" in parts.query
    assert client.get(f"{path}?{parts.query}").status_code == 200
    assert client.get(path).status_code == 404
    assert client.get(path, headers={"Authorization": heads[inside]["Authorization"]}).status_code == 200
    assert client.get(path, headers={"Authorization": heads[outside]["Authorization"]}).status_code == 404


def test_beta_percent_needs_beta_user(client, con, tmp_path, gh):
    heads, inside, _ = _bucket_users(con)
    pub(con, tmp_path, gh, "windows-v0.1.10")
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "beta", NOTES, "folzy", rollout=50))
    feed = client.get("/api/updates/windows/beta.json", headers=heads[inside]).json()
    assert feed["version"] == "0.1.10"                             # в проценте, но не в SONAR_BETA_USERS — беты нет
    owner = beta_headers(con)
    want = "0.1.13" if builds.in_rollout("windows", "u_folzy", 50) else "0.1.10"
    assert client.get("/api/updates/windows/beta.json", headers=owner).json()["version"] == want


def test_bot_text_and_state_for_part_builds(con, tmp_path, gh):
    from types import SimpleNamespace
    from sonar.bot import people, publishing
    b = run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "release", NOTES, "folzy", rollout=20))
    assert "try-sonar.ru" not in people.build_html(b)
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con))
    assert "часть людей" in publishing._branch(ctx, "windows", "release", 0).html
    full = pub(con, tmp_path, gh, "windows-v0.1.12")
    assert "try-sonar.ru" in people.build_html(full)
    assert full.tag in publishing._branch(ctx, "windows", "release", 0).html
    people._recent.clear()
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con))
    assert people.broadcast(ctx, "<b>y</b>", []) == 0
    assert people.broadcast(ctx, "<b>y</b>", None) == 0           # пустой список — не «всем»: ключи разные


# ---- версии на сайте (решение владельца 2026-12-06) ----

def _site(client):
    r = client.get("/api/builds/site")
    assert r.status_code == 200
    return r.json()


def test_site_current_release_is_listed_without_flag_and_hidden_old_is_not(client, con, tmp_path, gh):
    old = pub(con, tmp_path, gh, "windows-v0.1.10")
    new = pub(con, tmp_path, gh, "windows-v0.1.11")
    con.execute("UPDATE builds SET published_at = published_at - 1000 WHERE id = ?", (old.id,))
    r = client.get("/api/builds/site")
    assert r.headers["cache-control"] == "public, max-age=300"
    data = r.json()
    assert [x["tag"] for x in data["windows"]] == ["windows-v0.1.11"]       # старая без флага — не отдаётся
    assert data["ios"] == []
    item = data["windows"][0]
    assert item == {"tag": "windows-v0.1.11", "version": "0.1.11", "published_at": new.published_at, "size": new.size,
                    "notes": {"ru": "Новое", "en": "New", "de": "Neu"}, "current": True,
                    "channel": "release", "url": f"{client.app.state.settings.site_url}/downloads/release/windows-v0.1.11/Sonar-setup.exe"}
    builds.set_on_site(con, old.id, True)
    data = _site(client)
    assert [(x["version"], x["current"]) for x in data["windows"]] == [("0.1.11", True), ("0.1.10", False)]
    assert data["windows"][1]["url"].endswith("/downloads/release/windows-v0.1.10/Sonar-setup.exe")


def test_site_sorts_by_date_and_splits_platforms(client, con, tmp_path, gh):
    for tag in ("windows-v0.1.12", "windows-v0.1.10", "windows-v0.1.11"):
        b = pub(con, tmp_path, gh, tag)
        builds.set_on_site(con, b.id, True)
    pub(con, tmp_path, gh, "ios-build-751")
    data = _site(client)
    assert [x["version"] for x in data["windows"]] == ["0.1.11", "0.1.10", "0.1.12"]
    assert [x["tag"] for x in data["ios"]] == ["ios-build-751"] and data["ios"][0]["current"] is True
    assert data["ios"][0]["url"].endswith("/downloads/release/ios-build-751/Sonar.ipa")


def test_site_skips_revoked_beta_and_closed_audience(client, con, tmp_path, gh):
    base = pub(con, tmp_path, gh, "windows-v0.1.10")
    revoked = pub(con, tmp_path, gh, "windows-v0.1.11")
    beta = pub(con, tmp_path, gh, "windows-v0.1.12", "beta")
    part = run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "release", NOTES, "folzy", rollout=30))
    named = run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "release", NOTES, "folzy", audience=["u1"]))
    builds.set_on_site(con, revoked.id, True)
    builds.set_revoked(con, revoked.id, True)
    builds.set_on_site(con, part.id, True)                              # флаг есть, но сборка не для всех
    assert named.id == part.id
    with pytest.raises(BuildError) as err:
        builds.set_on_site(con, beta.id, True)                          # бета на сайт не ставится совсем
    assert err.value.code == "not_release"
    con.execute("UPDATE builds SET on_site = 1 WHERE id = ?", (beta.id,))   # даже если флаг попал в базу напрямую
    assert [x["tag"] for x in _site(client)["windows"]] == [base.tag]
    builds.set_revoked(con, revoked.id, False)
    builds.set_revoked(con, base.id, True)                              # текущая отозвана — текущей становится предыдущая видимая
    assert [x["tag"] for x in _site(client)["windows"]] == ["windows-v0.1.11"]


def test_site_column_is_added_to_an_old_database(tmp_path):
    import sqlite3

    from sonar import db
    path = tmp_path / "old.db"
    con = sqlite3.connect(path)
    con.execute("CREATE TABLE builds (id INTEGER PRIMARY KEY, platform TEXT, channel TEXT, tag TEXT)")
    con.commit()
    con.close()
    con = db.connect(path)
    cols = {r["name"]: r for r in con.execute("PRAGMA table_info(builds)")}
    assert cols["on_site"]["notnull"] == 1 and cols["on_site"]["dflt_value"] == "0"


def test_admin_site_show_hide_changes_flag_and_writes_audit(client, con, tmp_path, gh):
    token = admin(client, con)
    pub(con, tmp_path, gh, "windows-v0.1.10")
    b = pub(con, tmp_path, gh, "windows-v0.1.11")
    page = client.get("/admin/builds").text
    assert "Показывать на сайте" in page and "текущая" in page and "на сайте" in page
    r = client.post(f"/admin/builds/{b.id}/site_show", data={"csrf": token}, follow_redirects=False)
    assert "m=site_shown" in r.headers["location"] and builds.get(con, b.id).on_site is True
    assert "Скрыть с сайта" in client.get("/admin/builds").text
    r = client.post(f"/admin/builds/{b.id}/site_hide", data={"csrf": token}, follow_redirects=False)
    assert "m=site_hidden" in r.headers["location"] and builds.get(con, b.id).on_site is False
    assert "e=csrf" in client.post(f"/admin/builds/{b.id}/site_show", data={"csrf": "x"},
                                   follow_redirects=False).headers["location"]
    assert builds.get(con, b.id).on_site is False
    beta = pub(con, tmp_path, gh, "windows-v0.1.12", "beta")
    r = client.post(f"/admin/builds/{beta.id}/site_show", data={"csrf": token}, follow_redirects=False)
    assert "e=not_release" in r.headers["location"] and builds.get(con, beta.id).on_site is False
    rows = con.execute("SELECT action, target, admin FROM admin_audit WHERE action LIKE 'site_%' ORDER BY id").fetchall()
    assert [tuple(r) for r in rows] == [("site_show", "windows-v0.1.11", "folzy"), ("site_hide", "windows-v0.1.11", "folzy")]



def test_prune_preserves_latest_public_date(con, tmp_path, gh):
    gh.by_tag["windows-v0.1.13"]["published_at"] = "2099-12-01T00:00:00Z"
    top = pub(con, tmp_path, gh, "windows-v0.1.13")
    for tag in ("windows-v0.1.10", "windows-v0.1.11", "windows-v0.1.12"):
        pub(con, tmp_path, gh, tag)
    assert builds.current(con, "windows", "release").id == top.id
    assert builds.file_path(tmp_path, top).read_bytes() == EXE


@pytest.mark.parametrize("from_beta", [False, True])
def test_restore_pruned_build(con, tmp_path, gh, from_beta):
    old = pub(con, tmp_path, gh, "windows-v0.1.10")
    for tag in ("windows-v0.1.11", "windows-v0.1.12", "windows-v0.1.13"):
        pub(con, tmp_path, gh, tag)
    assert builds.pinned(con, "windows", "release", old.tag) is None
    assert builds.history(con, "windows", "release")[-1].notes == old.notes
    assert not builds.file_path(tmp_path, old).exists()
    if from_beta:
        beta = pub(con, tmp_path, gh, old.tag, "beta")
        restored = builds.promote(con, tmp_path, beta.id, "folzy")
    else:
        restored = pub(con, tmp_path, gh, old.tag)
    assert restored.id == old.id
    assert builds.file_path(tmp_path, restored).read_bytes() == EXE
    assert builds.current(con, "windows", "release").version == "0.1.13"


def test_prune_keeps_builds_shown_on_site(con, tmp_path, gh):
    """Старую версию, оставленную на сайте для выбора, чистка не удаляет, хоть она и за пределом KEEP."""
    old = pub(con, tmp_path, gh, "windows-v0.1.10")
    builds.set_on_site(con, old.id, True)
    for tag in ("windows-v0.1.11", "windows-v0.1.12", "windows-v0.1.13"):
        pub(con, tmp_path, gh, tag)
    tags = {b.tag for b in builds.listing(con)}
    assert "windows-v0.1.10" in tags and len(tags) == 4          # без флага её выдавили бы три новые


def test_prune_drops_revoked_build_even_if_shown_on_site(con, tmp_path, gh):
    """Флаг «на сайте» не держит отозванную сборку: на сайт она не попадает, значит и хранить её незачем."""
    old = pub(con, tmp_path, gh, "windows-v0.1.10")
    builds.set_on_site(con, old.id, True)
    for tag in ("windows-v0.1.11", "windows-v0.1.12"):
        pub(con, tmp_path, gh, tag)
    builds.set_revoked(con, old.id, True)
    pub(con, tmp_path, gh, "windows-v0.1.13")
    assert "windows-v0.1.10" not in {b.tag for b in builds.listing(con)}
    assert not builds.build_dir(tmp_path, "release", "windows", "windows-v0.1.10").exists()


def test_prune_drops_build_after_hidden_from_site(con, tmp_path, gh):
    """«Скрыть с сайта» возвращает сборку в обычную чистку: следующий выпуск удаляет её вместе с папкой."""
    old = pub(con, tmp_path, gh, "windows-v0.1.10")
    builds.set_on_site(con, old.id, True)
    for tag in ("windows-v0.1.11", "windows-v0.1.12"):
        pub(con, tmp_path, gh, tag)
    builds.set_on_site(con, old.id, False)
    pub(con, tmp_path, gh, "windows-v0.1.13")
    assert "windows-v0.1.10" not in {b.tag for b in builds.listing(con)}
    assert not builds.build_dir(tmp_path, "release", "windows", "windows-v0.1.10").exists()


# ---- GET /api/updates/<платформа>/history ----

HIST_NOTES = {"ru": "Добавлено:\n- Друзья\nИсправлено:\n- Крэш", "en": "Added:\n- Friends\nFixed:\n- Crash"}


def _history(client, platform="windows", **params):
    r = client.get(f"/api/updates/{platform}/history", params=params)
    assert r.status_code == 200
    return r.json()["items"]


def test_history_windows_newer_than_since_newest_first_with_sections(client, con, tmp_path, gh):
    for tag in ("windows-v0.1.10", "windows-v0.1.11", "windows-v0.1.12"):
        pub(con, tmp_path, gh, tag, notes=HIST_NOTES)
    r = client.get("/api/updates/windows/history", params={"since": "0.1.10", "lang": "en"})
    assert r.headers["cache-control"] == "no-cache"
    items = r.json()["items"]
    assert [i["version"] for i in items] == ["0.1.12", "0.1.11"]
    assert items[0]["build"] is None and isinstance(items[0]["published_at"], int)
    assert items[0]["notes"] == HIST_NOTES["en"]
    assert items[0]["sections"] == {"added": ["Friends"], "fixed": ["Crash"]}
    ru = _history(client, since="0.1.11", lang="ru")
    assert [i["sections"] for i in ru] == [{"added": ["Друзья"], "fixed": ["Крэш"]}]
    assert [i["version"] for i in _history(client)] == ["0.1.12", "0.1.11", "0.1.10"]     # без since — всё, что хранится


def test_history_omits_sections_for_plain_notes_and_falls_back_to_other_language(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")                       # NOTES: ru «Новое», en «New», uk пусто
    item = _history(client, lang="uk")[0]
    assert item["notes"] == "New" and "sections" not in item        # нет uk — английское
    assert _history(client, lang="")[0]["notes"] == "New"


def test_history_skips_revoked_beta_and_closed_builds_and_stops_at_current(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    revoked = pub(con, tmp_path, gh, "windows-v0.1.11")
    pub(con, tmp_path, gh, "windows-v0.1.12", "beta")
    run(builds.publish(con, tmp_path, gh, "windows-v0.1.13", "release", NOTES, "folzy", audience=["u_other"]))
    builds.set_revoked(con, revoked.id, True)
    assert [i["version"] for i in _history(client)] == ["0.1.10"]
    # бета чужому — как релиз, даже с заголовком канала; владелец видит и бету
    assert [i["version"] for i in _history(client, channel="beta")] == ["0.1.10"]
    headers = beta_headers(con)
    r = client.get("/api/updates/windows/history", headers=headers)
    assert [i["version"] for i in r.json()["items"]] == ["0.1.12", "0.1.10"]


def test_history_beta_and_release_of_same_version_is_one_entry(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "beta")
    b = run(builds.publish(con, tmp_path, gh, "windows-v0.1.10", "beta", NOTES, "folzy"))
    builds.promote(con, tmp_path, b.id, "folzy")
    r = client.get("/api/updates/windows/history", headers=beta_headers(con))
    assert [i["version"] for i in r.json()["items"]] == ["0.1.10"]


def test_history_ios_uses_build_numbers_and_limits_to_50(client, con, tmp_path):
    tags = [f"ios-build-{n}" for n in range(100, 160)]
    fake = FakeGitHub([ios_release(t, f"0.2.{n}") for n, t in enumerate(tags)])
    client.app.state.github = fake
    for tag in tags:
        pub(con, tmp_path, fake, tag, notes=HIST_NOTES)
        con.execute("UPDATE builds SET on_site = 1 WHERE tag = ?", (tag,))     # чистка не трогает отмеченные на сайте
    items = _history(client, "ios")
    assert len(items) == 50 and items[0]["build"] == 159 and items[-1]["build"] == 110
    assert [i["build"] for i in _history(client, "ios", since="157")] == [159, 158]
    assert _history(client, "ios", since="159") == []


def test_history_bad_input(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    assert client.get("/api/updates/linux/history").status_code == 404
    assert client.get("/api/updates/windows/history", params={"channel": "nope"}).status_code == 404
    assert client.get("/api/updates/windows/history", params={"since": "abc"}).status_code == 400
    assert client.get("/api/updates/ios/history", params={"since": "0.2.0"}).status_code == 400
    assert _history(client, "ios") == []                    # сборок iPhone нет — пустой список, не ошибка


# ---- Android: сборки устроены как у iPhone (номер сборки), файл — Sonar.apk ----

def test_tag_re_and_platform_of_know_android():
    assert builds.platform_of("android-build-1234") == "android"
    assert builds.platform_of("ios-build-751") == "ios" and builds.platform_of("windows-v0.1.10") == "windows"
    assert builds.FILES["android"] == "Sonar.apk"
    assert builds.FALLBACK["android"].endswith("/releases/download/android-latest/Sonar.apk")
    for bad in ("android-build-", "android-build-x", "android-v0.1.0", "android-build-1234567890", "android-build-1/../x"):
        assert not builds.TAG_RE.match(bad)
        with pytest.raises(BuildError, match="bad_tag"):
            builds.platform_of(bad)


def test_plan_android_release():
    p = builds.plan(android_release("android-build-1234", "0.1.0"))
    assert (p.platform, p.version, p.build, p.sig_url) == ("android", "0.1.0", 1234, None)
    assert p.url == "https://api.github.com/a/android-build-1234/apk" and p.size == len(APK)


def test_plan_android_needs_apk_and_title():
    with pytest.raises(BuildError, match="no_assets"):
        builds.plan({**android_release("android-build-1"), "assets": []})
    with pytest.raises(BuildError, match="no_assets"):       # ipa вместо apk — не та платформа
        builds.plan({**android_release("android-build-1"), "assets": ios_release("ios-build-1")["assets"]})
    with pytest.raises(BuildError, match="no_version"):
        builds.plan({**android_release("android-build-1"), "name": "whatever"})


def test_clean_minimum_android_is_a_build_number():
    assert builds.clean_minimum("android", " 880 ") == "880"
    assert builds.clean_minimum("android", "") is None and builds.clean_minimum("android", "0") is None
    for bad in ("0.3.0", "abc", "1234567890"):
        with pytest.raises(BuildError, match="bad_minimum"):
            builds.clean_minimum("android", bad)


def test_publish_android_stores_apk_with_size(con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "android-build-12", "beta")
    assert (b.platform, b.channel, b.version, b.build, b.signature) == ("android", "beta", "0.1.0", 12, None)
    assert b.file == "beta/android/android-build-12/Sonar.apk" and b.size == len(APK)
    assert builds.file_path(tmp_path, b).read_bytes() == APK
    assert builds.platform_of(b.tag) == "android"


def test_android_builds_are_ordered_by_build_number(con, tmp_path):
    tags = ["android-build-9", "android-build-10"]
    fake = FakeGitHub([android_release(t, "0.1.0") for t in tags])
    for tag in tags:
        pub(con, tmp_path, fake, tag)
    pub(con, tmp_path, fake, "android-build-9")                  # повторный выпуск старой не делает её текущей
    assert builds.current(con, "android", "release").build == 10


def test_android_feed_format_and_minimum(client, con, tmp_path, gh):
    assert client.get("/api/updates/android/release.json").status_code == 404
    pub(con, tmp_path, gh, "android-build-12")
    j = client.get("/api/updates/android/release.json?lang=ru").json()
    assert j == {"published_at": builds.current(con, "android", "release").published_at, "pinned": False,
                 "enabled": True, "build": 12, "version": "0.1.0", "minimum_build": 0, "title": "Sonar 0.1.0",
                 "notes": "Новое", "apk_url": "https://try-sonar.ru/downloads/release/android-build-12/Sonar.apk",
                 "size": len(APK), "url": "https://try-sonar.ru/#download"}
    assert client.get("/api/updates/android/release.json?lang=de").json()["notes"] == "Neu"
    assert client.get("/api/updates/android/nightly.json").status_code == 404
    b = builds.current(con, "android", "release")
    builds.configure(con, b.id, None, "10")
    assert client.get("/api/updates/android/release.json").json()["minimum_build"] == 10
    assert client.get("/api/updates/android/release.json").headers["cache-control"] == "no-cache"


def test_android_feed_sections_and_closed_build_gets_signed_link(client, con, tmp_path, gh):
    run(builds.publish(con, tmp_path, gh, "android-build-12", "beta", HIST_NOTES, "folzy"))
    headers = beta_headers(con, channel="beta")
    j = client.get("/api/updates/android/beta.json?lang=en", headers=headers).json()
    assert j["sections"] == {"added": ["Friends"], "fixed": ["Crash"]}
    base = "https://try-sonar.ru/downloads/beta/android-build-12/Sonar.apk?"
    assert j["apk_url"].startswith(base) and "&s=" in j["apk_url"] and "u=u_folzy" in j["apk_url"]
    assert client.get("/api/updates/android/release.json").status_code == 404      # без беты — релиза нет
    # закрытый файл: без подписи — 404, с подписью из ленты — отдаётся с типом apk
    assert client.get("/downloads/beta/android-build-12/Sonar.apk").status_code == 404
    r = client.get(j["apk_url"].removeprefix("https://try-sonar.ru"))
    assert r.status_code == 200 and r.content == APK
    assert r.headers["content-type"] == "application/vnd.android.package-archive"


def test_android_downloads_current_and_pinned(client, con, tmp_path, gh):
    assert client.get("/downloads/release/Sonar.apk", follow_redirects=False).status_code == 404
    dev = client.get("/downloads/dev/Sonar.apk", headers=beta_headers(con), follow_redirects=False)
    assert dev.status_code == 302 and dev.headers["location"] == builds.FALLBACK["android"]
    pub(con, tmp_path, gh, "android-build-12")
    for url in ("/downloads/release/Sonar.apk", "/downloads/release/android-build-12/Sonar.apk"):
        r = client.get(url)
        assert r.status_code == 200 and r.content == APK
        assert r.headers["content-type"] == "application/vnd.android.package-archive"
    assert client.get("/downloads/release/android-build-12/Sonar-setup.exe").status_code == 404


def test_history_android_uses_build_numbers(client, con, tmp_path):
    tags = [f"android-build-{n}" for n in (10, 11, 12)]
    fake = FakeGitHub([android_release(t, f"0.1.{n}") for n, t in zip((10, 11, 12), tags)])
    client.app.state.github = fake
    for tag in tags:
        pub(con, tmp_path, fake, tag, notes=HIST_NOTES)
    items = _history(client, "android", lang="en")
    assert [i["build"] for i in items] == [12, 11, 10] and items[0]["version"] == "0.1.12"
    assert items[0]["sections"] == {"added": ["Friends"], "fixed": ["Crash"]}
    assert [i["build"] for i in _history(client, "android", since="10")] == [12, 11]
    assert _history(client, "android", since="12") == []
    assert client.get("/api/updates/android/history", params={"since": "0.1.0"}).status_code == 400


def test_android_in_site_builds_version_and_ci_announce(client, con, tmp_path, gh, monkeypatch):
    assert client.get("/api/builds/site").json()["android"] == []
    pub(con, tmp_path, gh, "android-build-12")
    item = client.get("/api/builds/site").json()["android"][0]
    assert item["tag"] == "android-build-12" and item["size"] == len(APK) and item["current"] is True
    assert item["url"].endswith("/downloads/release/android-build-12/Sonar.apk")
    monkeypatch.setenv("SONAR_CI_TOKEN", "x" * 40)
    r = client.post("/api/updates/ci", json={"tag": "android-build-13"}, headers={"Authorization": "Bearer " + "x" * 40})
    assert r.status_code == 202 and r.json() == {"queued": True, "tag": "android-build-13", "channel": "dev"}


def test_admin_android_tab_lists_and_publishes(client, con, tmp_path, gh):
    token = admin(client, con)
    page = client.get("/admin/builds").text
    assert "p=android" in page and ">Android<" in page and "android-build-12" in page   # вкладка и сборка CI на GitHub
    assert "ничего нет" in client.get("/admin/builds?p=android&c=release").text
    form = client.get("/admin/builds?tag=android-build-12").text
    assert 'name="tag" value="android-build-12"' in form
    data = {"csrf": token, "tag": "android-build-12", "channel": "release", "notes_ru": "Новое", "notes_en": "New",
            "minimum": "5"}
    r = client.post("/admin/builds/publish", data=data, follow_redirects=False)
    assert r.headers["location"] == "/admin/builds?m=published"
    b = builds.current(con, "android", "release")
    assert (b.tag, b.build, b.minimum) == ("android-build-12", 12, "5")
    shown = client.get("/admin/builds?p=android&c=release").text
    assert "android-build-12" in shown and "0.1.0 (12)" in shown and "обязательно ниже 5" in shown
    bad = client.post("/admin/builds/publish", data={**data, "minimum": "0.3.0"}, follow_redirects=False)
    assert "e=bad_minimum" in bad.headers["location"]


# ---- аудитория Deep ----

def deep_for(con, login, token, days=30):
    from sonar import subs
    h = beta_headers(con, login=login, token=token)
    subs.grant(con, f"u_{login}", "ping", days)
    return h


def test_deep_build_is_visible_only_to_current_deep(con, tmp_path, gh):
    from sonar import subs
    pub(con, tmp_path, gh, "windows-v0.1.10")
    deep_for(con, "gold", "g1")
    beta_headers(con, login="mira", token="m1")
    b = pub(con, tmp_path, gh, "windows-v0.1.11", "beta")
    b = builds.configure(con, b.id, None, "", deep=True)
    assert b.deep and b.audience is None and b.rollout is None
    assert builds.visible_to(b, "u_gold", con) and not builds.visible_to(b, "u_mira", con)
    assert not builds.visible_to(b, "u_gold") and not builds.visible_to(b, None, con)     # без базы и без сессии — нет
    assert builds.audience_label(con, b) == "deep"
    assert builds.parse_audience(con, builds.audience_label(con, b)) == (None, None, True)
    # «люди» и Deep — вместе: видно и тем, и другим
    both = builds.configure(con, b.id, ["u_mira"], "", deep=True)
    assert builds.visible_to(both, "u_mira", con) and builds.visible_to(both, "u_gold", con)
    assert builds.audience_label(con, both) == "mira deep"
    # Deep кончился — сборка исчезает (динамически, список на момент выпуска не хранится)
    con.execute("UPDATE subscriptions SET ends_at = 1 WHERE user_id = 'u_gold'")
    assert not builds.visible_to(b, "u_gold", con) and subs.effective(con, "u_gold") is None


def test_current_and_history_give_deep_build_only_to_deep(con, tmp_path, gh):
    deep_for(con, "gold", "g1")
    beta_headers(con, login="mira", token="m1")
    pub(con, tmp_path, gh, "windows-v0.1.10")
    new = pub(con, tmp_path, gh, "windows-v0.1.11")
    builds.configure(con, new.id, None, "", deep=True)
    assert builds.current(con, "windows", "release", "u_gold").tag == "windows-v0.1.11"
    assert builds.current(con, "windows", "release", "u_mira").tag == "windows-v0.1.10"
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.10"
    assert [x.tag for x in builds.history(con, "windows", "release", "u_gold")] == ["windows-v0.1.11", "windows-v0.1.10"]
    assert [x.tag for x in builds.history(con, "windows", "release", "u_mira")] == ["windows-v0.1.10"]
    assert [b.tag for b, _ in builds.site_builds(con, "windows")] == ["windows-v0.1.10"]     # на сайте для всех её нет


def test_deep_build_feed_and_download_only_for_deep(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    gold = deep_for(con, "gold", "g1")
    mira = beta_headers(con, login="mira", token="m1")
    dev_b = pub(con, tmp_path, gh, "windows-v0.1.11", "dev")
    rel = builds.promote(con, tmp_path, dev_b.id, "folzy", "release", deep=True)
    get = lambda h: client.get("/api/updates/windows/release.json", headers={**h, "X-Sonar-Channel": "release"}).json()["version"]  # noqa: E731
    assert get(gold) == "0.1.11" and get(mira) == "0.1.10"
    url = f"/downloads/release/{rel.tag}/Sonar-setup.exe"
    assert client.get(url, headers=gold).status_code == 200
    assert client.get(url, headers=mira).status_code in (401, 403, 404)
    assert client.get(url).status_code in (401, 403, 404)


def test_promote_deep_and_open_to_all(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    beta = builds.promote(con, tmp_path, dev.id, "folzy", "beta", deep=True)      # Deep касается только релиза
    assert not beta.deep and beta.audience is None
    rel = builds.promote(con, tmp_path, dev.id, "folzy", "release", deep=True)
    assert rel.deep and rel.audience is None and rel.rollout is None
    assert con.execute("SELECT audience_json FROM builds WHERE id = ?", (rel.id,)).fetchone()[0] == '{"ids": [], "deep": true}'
    guarded = builds.configure(con, rel.id, None, "0.1.5", deep=True)
    assert guarded.minimum == "0.1.5"
    opened = builds.open_to_all(con, rel.id)
    assert not opened.deep and opened.audience is None and opened.rollout is None and builds.visible_to(opened, None)
    assert opened.minimum == "0.1.5"                                              # «обязательность» сохраняется
    with pytest.raises(BuildError, match="not_release"):
        builds.open_to_all(con, dev.id)
    with pytest.raises(BuildError, match="no_build"):
        builds.open_to_all(con, 9999)


def test_promote_deep_does_not_narrow_a_public_release(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    pub(con, tmp_path, gh, "windows-v0.1.12", "release")                         # уже у всех
    with pytest.raises(BuildError, match="already_public"):
        builds.promote(con, tmp_path, dev.id, "folzy", "release", deep=True)
    assert builds.pinned(con, "windows", "release", "windows-v0.1.12").deep is False
    # сборка для Deep (или людей) — снова выпустить для Deep можно, всем — по-прежнему
    other = pub(con, tmp_path, gh, "windows-v0.1.13", "dev")
    first = builds.promote(con, tmp_path, other.id, "folzy", "release", deep=True)
    assert builds.promote(con, tmp_path, other.id, "folzy", "release", deep=True).id == first.id


def test_deep_user_ids_take_own_subscriptions_and_valid_seats(con):
    from sonar import subs
    for name in ("owner", "mate", "extra", "none"):
        beta_headers(con, login=name, token=f"t_{name}")
    subs.grant(con, "u_owner", "echo", 30)                                         # Echo: владелец + 1 место
    for at, member in enumerate(("mate", "extra"), 1):
        con.execute("INSERT INTO sub_seats (owner_id, member_id, added_at) VALUES (?,?,?)", ("u_owner", f"u_{member}", at))
    assert builds.deep_user_ids(con) == sorted(["u_owner", "u_mate"])              # лишнее место сверх тарифа не действует
    assert subs.all_deep_ids(con) == set(builds.deep_user_ids(con))


def test_open_to_all_also_clears_people_and_percent(con, tmp_path, gh):
    beta_headers(con, login="lev", token="l1")
    b = pub(con, tmp_path, gh, "windows-v0.1.13")
    b = builds.configure(con, b.id, ["u_lev"], "", rollout=10)
    assert b.rollout == 10
    out = builds.open_to_all(con, b.id)
    assert out.audience is None and out.rollout is None and not out.deep


def test_recipient_ids_for_deep_have_no_duplicates(con, tmp_path, gh):
    deep_for(con, "gold", "g1")
    deep_for(con, "silver", "s1")
    beta_headers(con, login="mira", token="m1")
    b = pub(con, tmp_path, gh, "windows-v0.1.13")
    only = builds.configure(con, b.id, None, "", deep=True)
    assert sorted(builds.recipient_ids(con, only)) == ["u_gold", "u_silver"]
    mixed = builds.configure(con, b.id, ["u_gold", "u_mira"], "", deep=True)
    got = builds.recipient_ids(con, mixed)
    assert sorted(got) == ["u_gold", "u_mira", "u_silver"] and len(got) == 3
    assert builds.deep_user_ids(con) == ["u_gold", "u_silver"]
    assert builds.recipient_ids(con, builds.configure(con, b.id, None, "")) is None


def test_deep_audience_json_roundtrip_and_broken_percent():
    assert builds._audience(builds._audience_json(None, None, True)) == (None, None, True)
    assert builds._audience(builds._audience_json(["a"], 30, True)) == (("a",), 30, True)
    assert builds._audience(builds._audience_json(["a"], None)) == (("a",), None, False)
    assert builds._audience('{"ids": [], "percent": 500}') == (None, 0, False)         # битый процент — закрыто
    assert builds._audience('{"ids": [], "deep": "yes"}') == (None, 0, False)          # битое — закрыто, не «всем»
    assert builds._audience('{}') == (None, 0, False)
    assert builds._audience('{"ids": ["a"]}') == (("a",), None, False)
    assert builds._audience_json(None, None) is None


def test_build_html_for_deep_build_has_no_site_tail(con, tmp_path, gh):
    from sonar.bot import people
    b = pub(con, tmp_path, gh, "windows-v0.1.13")
    assert "try-sonar.ru" in people.build_html(b)
    assert "try-sonar.ru" not in people.build_html(builds.configure(con, b.id, None, "", deep=True))


@pytest.mark.parametrize("platform,tag,lower,make", [
    ("android", "android-build-12", "android-build-2", android_release),
    ("ios", "ios-build-751", "ios-build-3", ios_release),
    ("windows", "windows-v0.1.13", "windows-v0.1.10", win_release),
])
def test_date_and_manual_choice(client, con, tmp_path, gh, platform, tag, lower, make):
    gh.by_tag[tag]["published_at"] = "2026-12-01T10:00:00Z"
    gh.by_tag[lower] = dict(make(lower), published_at="2026-12-02T10:00:00Z")
    old = pub(con, tmp_path, gh, tag)
    new = pub(con, tmp_path, gh, lower)
    assert builds.current(con, platform, "release") == new
    if platform == "windows":
        check = "/api/updates/windows/release.json"
        assert client.get(check, headers={"X-Sonar-Installed": new.version}).status_code == 204
        assert client.get(check, headers={"X-Sonar-Installed": old.version}).json()["version"] == new.version
    token = admin(client, con)
    path = f"/admin/builds/{old.id}/"
    client.post(path + "pin", data={"csrf": "bad"})
    assert builds.current(con, platform, "release") == new
    client.post(path + "pin", data={"csrf": token})
    assert builds.current(con, platform, "release") == old
    assert builds.current(con, platform, "beta") == new
    feed = client.get(f"/api/updates/{platform}/release.json?installed={new.build}").json()
    assert feed["pinned"] is True
    if platform == "windows":
        assert "sonar_selected=1" in feed["platforms"]["windows-x86_64"]["url"]
    else:
        assert feed["installed_at"] == new.published_at > feed["published_at"] == old.published_at
    builds.prune(con, tmp_path, platform, "release", keep=1)
    assert builds.file_path(tmp_path, old).is_file()
    client.post(path + "unpin", data={"csrf": token})
    assert builds.current(con, platform, "release") == new
    builds.select_build(con, old.id, True)
    builds.set_revoked(con, old.id, True)
    builds.set_revoked(con, old.id, False)
    assert builds.current(con, platform, "release") == new
