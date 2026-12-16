"""Каналы сборок dev → beta → release (WEB_ACCOUNT Э9): права, видимость, перенос, выдача беты, версии с `+N`."""
import json
from asyncio import run

import pytest

from sonar import build_access, builds
from sonar.builds import BuildError, GitHub
from sonar.db import _migrate
from test_builds import NOTES, FakeGitHub, client, gh, pub, win_release  # noqa: F401  (фикстуры и выпуск сборки)

WIN = "/api/updates/windows"
SITE_URL = "https://try-sonar.ru"


def login(con, name, token, channel="dev", **flags):
    """Пользователь с сессией; `flags` — колонки users (`dev=1`, `beta=1`). → заголовки запроса."""
    from sonar import sessions
    from sonar.db import now_ms
    uid = f"u_{name}"
    con.execute("INSERT OR IGNORE INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, abs(hash(name)) % 10**6, name, name, name, now_ms()))
    for col, val in flags.items():
        con.execute(f"UPDATE users SET {col} = ? WHERE id = ?", (val, uid))
    con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, created_at, last_seen_at)"
                " VALUES (?,?,?,?,?,?,?,?)", (f"s_{token}", uid, sessions._h(token), f"dev-{token}", "ПК", "windows", now_ms(), now_ms()))
    return {"Authorization": f"Bearer {token}", "X-Sonar-Channel": channel}


def version(client, headers=None, platform="windows"):
    r = client.get(f"/api/updates/{platform}/release.json", headers=headers or {})
    return r.json().get("version") if r.status_code == 200 else r.status_code


# ---- права ----

def test_channels_for_each_kind_of_account(con, acc):
    owner = acc.by_id(_user(con, "folzy"))
    beta = acc.by_id(_user(con, "lev", beta=1))
    plain = acc.by_id(_user(con, "mira"))
    flagged = acc.by_id(_user(con, "kolya", dev=1))
    banned = acc.by_id(_user(con, "bad", dev=1, banned=1))
    assert build_access.channels_for(con, owner) == ["dev", "beta", "release"]      # folzy — по умолчанию в SONAR_DEV_USERS
    assert build_access.channels_for(con, flagged) == ["dev", "beta", "release"]
    assert build_access.channels_for(con, beta) == ["beta", "release"]
    assert build_access.channels_for(con, plain) == ["release"]
    assert build_access.channels_for(con, None) == ["release"]
    assert build_access.channels_for(con, banned) == ["release"]


def _user(con, name, **flags):
    from sonar.db import now_ms
    uid = f"u_{name}"
    con.execute("INSERT OR IGNORE INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (uid, abs(hash(name)) % 10**6, name, name, name, now_ms()))
    for col, val in flags.items():
        con.execute(f"UPDATE users SET {col} = ? WHERE id = ?", (val, uid))
    return uid


def test_dev_logins_only_from_dev_users(con, acc, monkeypatch):
    mira, owner = acc.by_id(_user(con, "mira")), acc.by_id(_user(con, "folzy"))
    monkeypatch.delenv("SONAR_DEV_USERS", raising=False)
    monkeypatch.setenv("SONAR_BETA_USERS", "Mira")                 # прежнее имя dev больше не открывает
    assert build_access.dev_logins() == {"folzy"}
    assert build_access.channels_for(con, mira) == ["release"]
    assert build_access.channels_for(con, owner) == ["dev", "beta", "release"]
    monkeypatch.setenv("SONAR_DEV_USERS", "Mira")
    assert build_access.channels_for(con, mira) == ["dev", "beta", "release"]


def test_startup_syncs_dev_flag_with_env(con, monkeypatch):
    _user(con, "folzy")
    _user(con, "mira", dev=1)                                      # выдан давно, в переменной его нет
    _user(con, "lev")
    monkeypatch.setenv("SONAR_DEV_USERS", "Lev, folzy")
    _migrate(con)
    flags = {r["login"]: r["dev"] for r in con.execute("SELECT login, dev FROM users")}
    assert flags == {"folzy": 1, "mira": 0, "lev": 1}
    monkeypatch.setenv("SONAR_DEV_USERS", "")                      # пустая переменная — разработчиков нет
    _migrate(con)
    assert con.execute("SELECT COUNT(*) FROM users WHERE dev = 1").fetchone()[0] == 0


def test_migration_marks_owner_dev_on_old_base(con):
    _user(con, "folzy")
    _user(con, "mira")
    con.execute("ALTER TABLE users DROP COLUMN dev")               # «старая база»: колонки ещё нет
    _migrate(con)
    flags = {r["login"]: r["dev"] for r in con.execute("SELECT login, dev FROM users")}
    assert flags == {"folzy": 1, "mira": 0}


def test_grant_and_revoke_beta_by_login(con, acc):
    _user(con, "Lev")
    _user(con, "mira")
    user = build_access.grant_beta(con, "@lev", True, "folzy")
    assert user.login == "Lev"
    build_access.grant_beta(con, "mira", True, "folzy")
    assert [u.login for u in build_access.beta_holders(con)] == ["Lev", "mira"]
    assert build_access.channels_for(con, acc.by_id("u_Lev")) == ["beta", "release"]
    build_access.grant_beta(con, "LEV", False, "folzy")
    assert [u.login for u in build_access.beta_holders(con)] == ["mira"]
    audit = con.execute("SELECT admin, action, target, detail FROM admin_audit ORDER BY id").fetchall()
    assert [(r["action"], r["target"]) for r in audit] == [("beta_grant", "u_Lev"), ("beta_grant", "u_mira"),
                                                           ("beta_revoke", "u_Lev")]
    assert audit[0]["admin"] == "folzy" and json.loads(audit[0]["detail"]) == {"login": "Lev"}


def test_grant_beta_unknown_login(con):
    with pytest.raises(BuildError) as err:
        build_access.grant_beta(con, "ghost", True, "folzy")
    assert err.value.code == "no_user"
    assert con.execute("SELECT COUNT(*) FROM admin_audit").fetchone()[0] == 0


# ---- видимость сборок ----

def test_dev_build_is_invisible_without_dev_flag(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    dev = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    ios_dev = pub(con, tmp_path, gh, "ios-build-751", "dev")
    owner, beta = login(con, "folzy", "t1"), login(con, "lev", "t2", beta=1)
    mira = login(con, "mira", "t3")
    path = "/downloads/dev/windows-v0.1.12/Sonar-setup.exe"
    assert version(client, owner) == "0.1.12"                                          # dev видит dev
    assert version(client, beta) == "0.1.10" and version(client, mira) == "0.1.10"      # остальным — релиз
    assert version(client) == "0.1.10"
    assert client.get("/api/updates/ios/dev.json", headers=owner).json()["build"] == ios_dev.build
    for who in (beta, mira, {}):
        assert client.get("/api/updates/ios/dev.json", headers=who).status_code == 404   # релиза у iPhone нет
        assert client.get(path, headers={k: v for k, v in who.items() if k == "Authorization"}).status_code == 404
        assert client.get("/downloads/dev/Sonar-setup.exe", headers=who, follow_redirects=False).status_code == 200
    url = client.get(f"{WIN}/dev.json", headers=owner).json()["platforms"]["windows-x86_64"]["url"]
    assert url.startswith(f"{SITE_URL}/downloads/dev/windows-v0.1.12/")
    assert client.get(url.removeprefix(SITE_URL)).status_code == 200                    # подписанная ссылка — dev-у
    site = client.get("/api/builds/site").json()
    assert [b["tag"] for b in site["windows"]] == ["windows-v0.1.10"] and site["ios"] == []
    assert dev.channel == "dev"


def test_dev_current_download_gives_release_to_others(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    mira = {"Authorization": login(con, "mira", "t3")["Authorization"]}
    body = client.get("/downloads/dev/Sonar-setup.exe", headers=mira).content
    assert body == client.get("/downloads/release/Sonar-setup.exe").content
    owner = {"Authorization": login(con, "folzy", "t1")["Authorization"]}
    assert client.get("/downloads/dev/Sonar-setup.exe", headers=owner).status_code == 200


def test_beta_flag_sees_beta_not_dev(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.11", "beta")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    lev = login(con, "lev", "t2", channel="beta", beta=1)
    assert version(client, lev) == "0.1.11"
    assert version(client, {**lev, "X-Sonar-Channel": "dev"}) == "0.1.11"              # dev понижен до беты, не 404
    assert version(client, {**lev, "X-Sonar-Channel": "release"}) == "0.1.10"
    assert client.get("/downloads/beta/windows-v0.1.11/Sonar-setup.exe", headers=lev).status_code == 200
    assert client.get("/downloads/dev/windows-v0.1.12/Sonar-setup.exe", headers=lev).status_code == 404
    mira = login(con, "mira", "t3", channel="beta")
    assert version(client, mira) == "0.1.10"                                           # без флага бета — как релиз
    assert client.get("/downloads/beta/windows-v0.1.11/Sonar-setup.exe", headers=mira).status_code == 404


def test_dev_channel_sees_newest_of_all_channels(con, tmp_path, gh):
    gh.by_tag["windows-v0.1.13"]["published_at"] = "2026-12-03T00:00:00Z"
    gh.by_tag["windows-v0.1.11"]["published_at"] = "2026-12-01T00:00:00Z"
    gh.by_tag["windows-v0.1.12"]["published_at"] = "2026-12-02T00:00:00Z"
    pub(con, tmp_path, gh, "windows-v0.1.13", "release")
    pub(con, tmp_path, gh, "windows-v0.1.11", "beta")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    assert builds.current(con, "windows", "dev").tag == "windows-v0.1.13"
    assert builds.current(con, "windows", "beta").tag == "windows-v0.1.13"
    assert builds.current(con, "windows", "release").tag == "windows-v0.1.13"
    builds.remove(con, tmp_path, builds.pinned(con, "windows", "release", "windows-v0.1.13").id)
    assert builds.current(con, "windows", "dev").tag == "windows-v0.1.12"           # у каждого канала — своя самая свежая
    assert builds.current(con, "windows", "beta").tag == "windows-v0.1.11"
    assert builds.current(con, "windows", "release") is None


def test_dev_feed_from_github_is_for_dev_only(client, con, gh):
    feed = {"version": "9.9.9", "notes": "CI", "pub_date": "2026-11-26T05:00:00Z",
            "platforms": {"windows-x86_64": {"signature": "sig", "url": "https://github.com/x/y/Sonar.exe"}}}
    gh.feeds[builds.BETA_FEEDS["windows"]] = feed
    owner, lev = login(con, "folzy", "t1"), login(con, "lev", "t2", beta=1)
    assert client.get(f"{WIN}/dev.json", headers=owner).json() == feed
    assert client.get(f"{WIN}/beta.json", headers={**owner, "X-Sonar-Channel": "beta"}).status_code == 404   # у беты своей ленты с GitHub нет
    assert client.get(f"{WIN}/dev.json", headers=lev).status_code == 404


# ---- перенос ----

def test_promote_dev_to_beta_to_release_and_no_demotion(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    beta = builds.promote(con, tmp_path, dev.id, "folzy", "beta")
    assert beta.channel == "beta" and beta.audience is None and beta.notes == dev.notes
    assert builds.file_path(tmp_path, beta).read_bytes() == builds.file_path(tmp_path, dev).read_bytes()
    rel = builds.promote(con, tmp_path, beta.id, "folzy", "release")
    assert rel.channel == "release" and builds.current(con, "windows", "release").tag == dev.tag
    assert builds.get(con, dev.id) is not None and builds.get(con, beta.id) is not None   # ступени остаются
    for src, target in ((rel, "beta"), (rel, "dev"), (beta, "dev"), (dev, "dev"), (rel, "release"), (beta, "beta")):
        with pytest.raises(BuildError) as err:
            builds.promote(con, tmp_path, src.id, "folzy", target)
        assert err.value.code == "bad_target"
    with pytest.raises(BuildError, match="bad_target"):
        builds.promote(con, tmp_path, dev.id, "folzy", "nightly")


def test_promote_dev_straight_to_release_and_old_call(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    rel = builds.promote(con, tmp_path, dev.id, "folzy", "release")
    assert rel.channel == "release"
    old = pub(con, tmp_path, gh, "windows-v0.1.13", "beta")
    assert builds.promote(con, tmp_path, old.id, "folzy").channel == "release"          # без target — в релиз, как раньше


# ---- GET /me ----

def test_me_has_build_channels(client, con):
    heads = {"dev": login(con, "folzy", "t1"), "beta": login(con, "lev", "t2", beta=1), "none": login(con, "mira", "t3")}
    got = {k: client.get("/api/me", headers=h).json()["build_channels"] for k, h in heads.items()}
    assert got == {"dev": ["dev", "beta", "release"], "beta": ["beta", "release"], "none": ["release"]}


# ---- версии Windows с номером сборки CI: 1.2.3+45 ----

def test_windows_key_orders_by_xyz_then_ci_number():
    keys = [builds.windows_key(v) for v in ("1.2.3+9", "1.2.3+10", "1.2.4", "1.10.0")]
    assert keys == sorted(keys) and len(set(keys)) == 4
    assert builds.windows_key("1.2.3") < builds.windows_key("1.2.3+1")                  # без +N — это N = 0
    assert builds.windows_key("0.4.354") == (0, 4, 354, 0)                              # старый формат как раньше
    assert builds.windows_key("0.4.9") < builds.windows_key("0.4.354") < builds.windows_key("0.5.0")


def test_plus_tags_publish_sort_and_download(client, con, tmp_path):
    tags = ["windows-v1.2.2", "windows-v1.2.3+9", "windows-v1.2.3+10"]   # в порядке выпуска
    gh2 = FakeGitHub([win_release(t) for t in tags])
    client.app.state.github = gh2
    assert all(builds.TAG_RE.match(t) for t in tags)
    for t in tags:
        run(builds.publish(con, tmp_path, gh2, t, "dev", NOTES, "ci"))
    owner = login(con, "folzy", "t1")
    feed = client.get(f"{WIN}/dev.json", headers=owner).json()
    assert feed["version"] == "1.2.3+10"                                               # +9 < +10 (а не строкой)
    url = feed["platforms"]["windows-x86_64"]["url"]
    assert "/windows-v1.2.3+10/" in url                                                 # `+` в пути как есть
    assert client.get(url.removeprefix(SITE_URL)).status_code == 200                    # подпись и путь с `+` живы
    assert client.get(url.removeprefix(SITE_URL).split("?")[0]).status_code == 404       # без подписи dev не отдаётся
    assert builds.file_path(tmp_path, builds.pinned(con, "windows", "dev", "windows-v1.2.3+9")).is_file()


def test_github_release_url_encodes_plus(monkeypatch):
    seen = []

    async def fake(self, url):
        seen.append(url)
        return {}
    monkeypatch.setattr(GitHub, "_json", fake)
    run(GitHub().release("windows-v1.2.3+45"))
    assert seen == [f"{builds.API}/releases/tags/windows-v1.2.3%2B45"]


def test_windows_ci_uses_original_release_date_across_channels(client, con, tmp_path):
    def release(v, n, day):
        return {**win_release("windows-v" + v), "name": f"Sonar {v} для Windows (сборка {n})",
                "published_at": f"2026-12-{day}T08:30:00Z"}

    gh = FakeGitHub([release("1.0.418", 417, 16), release("1.0.1+2", 2, 17), release("9.0.0", 999, 15)])
    bridge = pub(con, tmp_path, gh, "windows-v1.0.418")
    fresh = pub(con, tmp_path, gh, "windows-v1.0.1+2", "beta")
    pub(con, tmp_path, gh, "windows-v9.0.0")
    assert builds.current(con, "windows", "beta").id == fresh.id
    assert builds.current(con, "windows", "release").id == bridge.id
    promoted = builds.promote(con, tmp_path, fresh.id, "folzy")
    assert promoted.published_at == fresh.published_at
    feed = client.get(f"{WIN}/release.json").json()
    assert feed["version"] == "1.0.1+2" and feed["pub_date"] == "2026-12-17T08:30:00Z"
    assert builds.history(con, "windows", "release", since=builds.windows_key("1.0.418")) == [promoted]


def test_older_branch_released_later_wins(tmp_path):
    """Сборка старой ветки, выпущенная позже, становится текущей вместо более высокой версии того же канала."""
    from sonar.db import connect
    con = connect(tmp_path / "s.db")
    for i, (tag, ver) in enumerate([("windows-v1.2.0+5", "1.2.0+5"), ("windows-v1.1.4+6", "1.1.4+6")]):
        con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at,"
                    " published_by) VALUES ('windows', 'release', ?, ?, '{}', 'f', 1, 'x', ?, 'folzy')",
                    (tag, ver, 1000 + i))
    assert builds.current(con, "windows", "release").version == "1.1.4+6"


# ---- запасной редирект на *-latest: только dev ----

def test_fallback_redirect_only_for_dev_channel(client, con):
    """Без живых сборок `*-latest` (туда CI кладёт каждую сборку, то есть dev) — только тем, у кого есть dev."""
    owner = {"Authorization": login(con, "folzy", "t1")["Authorization"]}
    beta = {"Authorization": login(con, "lev", "t2", beta=1)["Authorization"]}
    for name, platform in (("Sonar.ipa", "ios"), ("Sonar-setup.exe", "windows")):
        for who in ({}, beta, owner):
            for chan in ("release", "beta"):
                assert client.get(f"/downloads/{chan}/{name}", headers=who, follow_redirects=False).status_code == 404
        r = client.get(f"/downloads/dev/{name}", headers=owner, follow_redirects=False)
        assert (r.status_code, r.headers["location"]) == (302, builds.FALLBACK[platform])
        # не-dev просит dev — получает то, что положено (релиз), а релиза нет → 404
        assert client.get(f"/downloads/dev/{name}", headers=beta, follow_redirects=False).status_code == 404


def test_revoking_all_releases_closes_fallback(client, con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "windows-v0.1.10")
    assert client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False).status_code == 200
    builds.set_revoked(con, b.id, True)
    assert client.get("/downloads/release/Sonar-setup.exe", follow_redirects=False).status_code == 404


# ---- токен браузера как Bearer и каналы на сайте ----

def web_login(con, name, token, **flags):
    """Пользователь с веб-сессией (`platform = browser`). → (заголовки с cookie, заголовки с тем же токеном как Bearer)."""
    from sonar import sessions
    from sonar.db import now_ms
    uid = _user(con, name, **flags)
    con.execute("INSERT INTO sessions (id, user_id, token_hash, device_id, device_name, platform, created_at, last_seen_at)"
                " VALUES (?,?,?,?,?,?,?,?)", (f"w_{token}", uid, sessions._h(token), f"web-{token}", "Браузер", "browser",
                                              now_ms(), now_ms()))
    return {"Cookie": f"sonar_web={token}"}, {"Authorization": f"Bearer {token}", "X-Sonar-Channel": "dev"}


def test_app_session_refuses_browser_token(con):
    from sonar import sessions
    web_login(con, "folzy", "wtok")
    login(con, "lev", "atok")
    assert sessions.by_token(con, "wtok") is not None                      # by_token токен браузера знает
    assert sessions.app_session(con, "wtok") is None
    assert sessions.app_session(con, "atok").platform == "windows"
    assert sessions.web_by_token(con, "atok") is None and sessions.web_by_token(con, "wtok") is not None


def test_browser_token_as_bearer_is_a_guest_everywhere(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    _, bearer = web_login(con, "folzy", "wtok", dev=1)
    assert version(client, bearer) == "0.1.10"                             # /updates — как гость, не dev
    assert client.get("/api/plays/import", headers=bearer).status_code in (404, 405)
    assert client.post("/api/plays/import", headers=bearer, content=b"{}").status_code == 401
    assert client.get("/api/public/users/folzy", headers=bearer).headers["Cache-Control"].startswith("public")
    with client.websocket_connect("/api/live", headers=bearer) as ws:
        with pytest.raises(Exception):
            ws.receive_json()
    with client.websocket_connect("/api/live") as ws:
        ws.send_json({"type": "auth", "token": "wtok"})
        with pytest.raises(Exception):
            ws.receive_json()


def test_site_builds_guest_gets_release_only(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    r = client.get("/api/builds/site")
    assert r.headers["Cache-Control"] == "public, max-age=300"
    body = r.json()
    assert body["channels"] == ["release"]
    assert [(b["tag"], b["channel"], b["current"]) for b in body["windows"]] == [("windows-v0.1.10", "release", True)]


def test_site_builds_show_viewer_channels(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.11", "beta")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    dev, _ = web_login(con, "folzy", "w1")
    beta, _ = web_login(con, "lev", "w2", beta=1)
    plain, _ = web_login(con, "mira", "w3")
    r = client.get("/api/builds/site", headers=dev)
    assert r.headers["Cache-Control"] == "private, no-store"
    body = r.json()
    assert body["channels"] == ["dev", "beta", "release"]
    assert [(b["tag"], b["channel"], b["current"]) for b in body["windows"]] == [
        ("windows-v0.1.12", "dev", True), ("windows-v0.1.11", "beta", True), ("windows-v0.1.10", "release", True)]
    assert "u=" in body["windows"][0]["url"]                               # закрытая сборка — с подписью
    r = client.get("/api/builds/site", headers=beta)
    assert r.headers["Cache-Control"] == "private, no-store" and r.json()["channels"] == ["beta", "release"]
    assert [b["channel"] for b in r.json()["windows"]] == ["beta", "release"]
    r = client.get("/api/builds/site", headers=plain)                      # вошёл, но каналов больше нет — как гость
    assert r.headers["Cache-Control"] == "public, max-age=300" and r.json()["channels"] == ["release"]
    assert [b["channel"] for b in r.json()["windows"]] == ["release"]


def test_download_by_site_cookie_gives_channel_build(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10", "release")
    pub(con, tmp_path, gh, "windows-v0.1.12", "dev")
    dev, _ = web_login(con, "folzy", "w1")
    path = "/downloads/dev/windows-v0.1.12/Sonar-setup.exe"
    assert client.get(path, headers=dev).status_code == 200                # cookie вошедшего dev-а
    assert client.get(path).status_code == 404                             # гость
    assert client.get("/downloads/dev/Sonar-setup.exe", headers=dev).status_code == 200
    assert client.get("/downloads/dev/Sonar-setup.exe").status_code == 200    # гостю текущий dev — релиз
    bearer = {"Authorization": "Bearer w1"}                                # токен браузера как Bearer — гость
    assert client.get(path, headers=bearer).status_code == 404
