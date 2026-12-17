"""Пауза выпуска (RELIABILITY_7 п. 4.3): сборка на паузе не предлагается и не отдаётся на всех путях, пока её не возобновят.

Паузу ставит `build_pauses.py` (параллельная задача) — здесь прямой INSERT в `build_pauses`, действующая пауза — `resumed_at IS NULL`."""
from asyncio import run

import pytest

from sonar import builds, update_signing
from sonar.api.updates import _update_scope
from sonar.builds import BuildError
from sonar.db import kv_set, now_ms

from test_build_channels import SITE_URL, WIN, login, version  # noqa: F401
from test_builds import APK, EXE, NOTES, FakeGitHub, android_release, client, gh, ios_release, pub, win_release  # noqa: F401
from test_signed_updates_api import known_build, signed_releases  # noqa: F401

OLD, NEW = "windows-v0.1.10", "windows-v0.1.11"
PAUSED_BYTES = b"PAUSED-BUILD-FILE"
EXE_PATH = "Sonar-setup.exe"


def pause(con, build, by="auto"):
    con.execute("INSERT INTO build_pauses (build_id, paused_at, paused_by, reason_json) VALUES (?, ?, ?, '{}')",
                (build.id, now_ms(), by))


def resume(con, build):
    con.execute("UPDATE build_pauses SET resumed_at = ?, resumed_by = 'owner' WHERE build_id = ? AND resumed_at IS NULL",
                (now_ms(), build.id))


def paused_pair(con, tmp_path, gh):
    """Две релизные сборки; новую ставим на паузу и подменяем её файл, чтобы по телу ответа было видно, чья отдана."""
    old = pub(con, tmp_path, gh, OLD)
    new = pub(con, tmp_path, gh, NEW)
    builds.file_path(tmp_path, new).write_bytes(PAUSED_BYTES)
    pause(con, new)
    return old, new


# ---- распространение ----

def test_pause_removes_new_build_from_every_path_and_resume_returns_it(client, con, tmp_path, gh):
    old, new = paused_pair(con, tmp_path, gh)

    assert builds.is_paused(con, new.id) and not builds.is_paused(con, old.id)
    assert builds.current(con, "windows", "release").tag == OLD
    assert [b.tag for b in builds.history(con, "windows", "release")] == [OLD]
    assert [(b.tag, cur) for b, cur in builds.site_builds(con, "windows")] == [(OLD, True)]
    assert builds.pinned(con, "windows", "release", NEW) is None
    assert builds.pinned(con, "windows", "release", NEW, any_state=True).id == new.id   # админка видит

    assert version(client) == "0.1.10"
    assert client.get(f"{WIN}/history?channel=release").json()["items"][0]["version"] == "0.1.10"
    assert [b["tag"] for b in client.get("/api/builds/site").json()["windows"]] == [OLD]
    assert client.get("/api/version").json()["builds"]["windows"]["version"] == "0.1.10"
    assert client.get(f"/downloads/release/{EXE_PATH}").content == EXE
    assert client.get(f"/downloads/release/{NEW}/{EXE_PATH}").status_code == 404
    assert client.get(f"/downloads/release/{OLD}/{EXE_PATH}").status_code == 200

    resume(con, new)
    assert builds.current(con, "windows", "release").tag == NEW
    assert [b.tag for b in builds.history(con, "windows", "release")] == [NEW, OLD]
    assert [b["tag"] for b in client.get("/api/builds/site").json()["windows"]] == [NEW]
    assert version(client) == "0.1.11"
    assert client.get("/api/version").json()["builds"]["windows"]["version"] == "0.1.11"
    assert client.get(f"/downloads/release/{EXE_PATH}").content == PAUSED_BYTES
    assert client.get(f"/downloads/release/{NEW}/{EXE_PATH}").status_code == 200


def test_pause_of_only_build_leaves_nothing_to_offer(client, con, tmp_path, gh):
    only = pub(con, tmp_path, gh, OLD)
    pause(con, only)
    assert builds.current(con, "windows", "release") is None
    assert builds.history(con, "windows", "release") == [] and builds.site_builds(con, "windows") == []
    assert version(client) == 404
    assert client.get(f"/downloads/release/{EXE_PATH}").status_code == 404
    assert client.get("/api/builds/site").json()["windows"] == []
    assert client.get("/api/version").json()["builds"]["windows"] is None


def test_mobile_feeds_skip_paused_build(client, con, tmp_path, gh):
    gh.by_tag["ios-build-752"] = ios_release("ios-build-752")
    gh.by_tag["android-build-13"] = android_release("android-build-13")
    pub(con, tmp_path, gh, "ios-build-751")
    new_ios = run(builds.publish(con, tmp_path, gh, "ios-build-752", "release", NOTES, "folzy", minimum="752"))
    pub(con, tmp_path, gh, "android-build-12")
    new_apk = pub(con, tmp_path, gh, "android-build-13")
    assert client.get("/api/updates/ios/release.json").json()["minimum_build"] == 752
    pause(con, new_ios)
    pause(con, new_apk)
    ios = client.get("/api/updates/ios/release.json").json()
    assert (ios["build"], ios["minimum_build"]) == (751, 0)      # обязательность — по предложенной сборке, не по паузной
    assert client.get("/api/updates/android/release.json").json()["build"] == 12
    assert client.get("/downloads/release/ios-build-752/Sonar.ipa").status_code == 404
    assert client.get("/downloads/release/android-build-13/Sonar.apk").status_code == 404
    resume(con, new_ios)
    assert client.get("/api/updates/ios/release.json").json()["minimum_build"] == 752


def test_mandatory_follows_offered_build_in_signed_feed(client, con, tmp_path, gh, signed_releases):
    add, ci, server = signed_releases
    add(OLD, 1000)
    add(NEW, 2000)
    pub(con, tmp_path, gh, OLD)
    new = run(builds.publish(con, tmp_path, gh, NEW, "release", NOTES, "folzy", minimum="0.1.11"))
    known_build(con, "windows", "windows-v0.1.9", 500, "0.1.9")
    url = "/api/updates/signed/windows/release.json?installed=0.1.9"

    def decision():
        r = client.get(url)
        if r.status_code != 200:
            return r.status_code
        body = r.json()
        artifact, signed = update_signing.verify_manifest(
            {name: body[name] for name in ("artifact", "decision")}, ci, server, now_ms=now_ms(),
            expected_platform="windows", expected_channel="release",
            expected_audience=_update_scope("windows", "release", None, "0.1.9"), download_origin=SITE_URL)
        return artifact["id"], signed["mandatory"]

    assert decision() == (NEW, True)
    pause(con, new)
    assert decision() == (OLD, False)       # человек не блокируется обязательностью сборки, которой ему не предлагают
    resume(con, new)
    assert decision() == (NEW, True)
    pause(con, new)
    assert builds.current(con, "windows", "release").tag == OLD
    only = builds.pinned(con, "windows", "release", OLD)
    builds.set_revoked(con, only.id, True)
    assert decision() == 204                # предложить нечего — не обязательно и не блокирует


# ---- закрепление ----

def test_pin_on_paused_build_is_inert_but_kept(client, con, tmp_path, gh):
    old = pub(con, tmp_path, gh, OLD)
    new = pub(con, tmp_path, gh, NEW)
    builds.select_build(con, new.id, True)
    assert builds.current(con, "windows", "release").tag == NEW
    pause(con, new)
    assert builds.current(con, "windows", "release").tag == OLD
    assert builds.selected_id(con, "windows", "release") == new.id      # закрепление не стёрто
    body = client.get(f"{WIN}/release.json").json()
    assert body["version"] == "0.1.10" and "pinned" not in body
    resume(con, new)
    body = client.get(f"{WIN}/release.json").json()
    assert body["version"] == "0.1.11" and body["pinned"] is True
    # закрепление, поставленное на паузную сборку после паузы, тоже не действует
    builds.select_build(con, new.id, False)
    pause(con, new)
    kv_set(con, builds._pin_key("windows", "release"), str(new.id))
    assert builds.current(con, "windows", "release").tag == old.tag


# ---- изменения сборки на паузе ----

def test_configure_open_to_all_and_promote_refuse_paused_build(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)
    for call in (lambda: builds.configure(con, dev.id, None, "0.1.11"),
                 lambda: builds.configure(con, dev.id, ["u1"], None, rollout=10),
                 lambda: builds.promote(con, tmp_path, dev.id, "folzy", "beta")):
        with pytest.raises(BuildError) as err:
            call()
        assert err.value.code == "paused"
    assert builds.get(con, dev.id) == dev
    assert builds.pinned(con, "windows", "beta", NEW, any_state=True) is None       # перенос ничего не создал

    rel = pub(con, tmp_path, gh, OLD)
    builds.configure(con, rel.id, ["u1"], None)
    pause(con, rel)
    with pytest.raises(BuildError) as err:
        builds.open_to_all(con, rel.id)
    assert err.value.code == "paused" and builds.get(con, rel.id).audience == ("u1",)
    resume(con, rel)
    assert builds.open_to_all(con, rel.id).audience is None
    resume(con, dev)
    assert builds.promote(con, tmp_path, dev.id, "folzy", "beta").channel == "beta"


def test_promote_does_not_overwrite_paused_build_in_target_channel(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, NEW, "dev")
    release = builds.promote(con, tmp_path, dev.id, "folzy", "release")      # та же сборка и в release
    pause(con, release)
    with pytest.raises(BuildError) as err:
        builds.promote(con, tmp_path, dev.id, "folzy", "release")
    assert err.value.code == "paused" and builds.get(con, release.id) == release


def test_republish_of_paused_tag_keeps_pause(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, OLD)
    new = pub(con, tmp_path, gh, NEW)
    pause(con, new)
    again = pub(con, tmp_path, gh, NEW)                # тот же тег: ON CONFLICT … revoked = 0
    assert again.id == new.id and not again.revoked
    assert builds.is_paused(con, new.id)
    assert builds.current(con, "windows", "release").tag == OLD
    assert version(client) == "0.1.10"
    assert client.get(f"/downloads/release/{NEW}/{EXE_PATH}").status_code == 404


def test_pause_and_revoke_are_independent(con, tmp_path, gh):
    pub(con, tmp_path, gh, OLD)
    new = pub(con, tmp_path, gh, NEW)
    pause(con, new)
    builds.set_revoked(con, new.id, True)
    builds.set_revoked(con, new.id, False)               # вернули из отзыва — пауза держит
    assert builds.current(con, "windows", "release").tag == OLD
    resume(con, new)
    assert builds.current(con, "windows", "release").tag == NEW
    pause(con, new)                                      # новая пауза после возобновления: уникален индекс только по действующей
    builds.set_revoked(con, new.id, True)
    resume(con, new)
    assert builds.current(con, "windows", "release").tag == OLD   # пауза снята, отзыв остался


def test_prune_keeps_paused_files_and_the_last_offerable_build(con, tmp_path, gh):
    pub(con, tmp_path, gh, "windows-v0.1.10")
    mid = pub(con, tmp_path, gh, "windows-v0.1.11")
    top = pub(con, tmp_path, gh, "windows-v0.1.12")
    pause(con, top)
    builds.prune(con, tmp_path, "windows", "release", keep=1)
    assert builds.file_path(tmp_path, top).is_file()       # для «Возобновить»
    assert builds.file_path(tmp_path, mid).is_file()       # последняя, которую можно предложить, — не чистится
    assert builds.current(con, "windows", "release").tag == mid.tag


# ---- каналы, платформы, запасной путь ----

def test_pause_is_isolated_by_channel_and_platform(client, con, tmp_path, gh):
    rel = pub(con, tmp_path, gh, OLD, "release")
    beta = pub(con, tmp_path, gh, NEW, "beta")
    ios = pub(con, tmp_path, gh, "ios-build-751", "release")
    lev = login(con, "lev", "t2", channel="beta", beta=1)
    assert version(client, {**lev, "X-Sonar-Channel": "beta"}) == "0.1.11"
    pause(con, beta)
    assert builds.current(con, "windows", "release").id == rel.id                # релиз не тронут
    assert builds.current(con, "windows", "beta").id == rel.id                   # бета падает на релиз
    assert client.get(f"{WIN}/beta.json", headers={"Authorization": lev["Authorization"]}).json()["version"] == "0.1.10"
    assert client.get(f"/downloads/beta/{NEW}/{EXE_PATH}", headers=lev).status_code == 404
    assert builds.current(con, "ios", "release").id == ios.id                    # другая платформа не тронута
    assert client.get("/api/updates/ios/release.json").json()["build"] == 751
    pause(con, rel)                                                              # пауза релиза не трогает бету (она сама на паузе)
    assert builds.current(con, "windows", "beta") is None
    assert builds.current(con, "ios", "release").id == ios.id


def test_dev_channel_pause_does_not_touch_release(client, con, tmp_path, gh):
    pub(con, tmp_path, gh, OLD, "release")
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)
    assert not builds.has_paused(con, "windows", "release") and builds.has_paused(con, "windows", "dev")
    assert builds.current(con, "windows", "dev").tag == OLD
    assert version(client) == "0.1.10"


def test_download_fallback_to_github_is_closed_while_channel_has_pause(client, con, tmp_path, gh):
    owner = {"Authorization": login(con, "folzy", "t1")["Authorization"]}
    path = f"/downloads/dev/{EXE_PATH}"
    assert client.get(path, headers=owner, follow_redirects=False).status_code == 302     # сборок нет — запасной путь
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)
    assert client.get(path, headers=owner, follow_redirects=False).status_code == 404     # на GitHub может лежать именно она
    resume(con, dev)
    assert client.get(path, headers=owner, follow_redirects=False).status_code == 200
    builds.remove(con, tmp_path, dev.id)
    assert client.get(path, headers=owner, follow_redirects=False).status_code == 302


def test_github_feed_with_paused_version_is_not_served(client, con, tmp_path, gh):
    feed = {"version": "0.1.11", "notes": "CI", "pub_date": "2999-01-01T00:00:00Z",
            "platforms": {"windows-x86_64": {"signature": "sig", "url": "https://github.com/x/y/Sonar.exe"}}}
    gh.feeds[builds.BETA_FEEDS["windows"]] = feed
    owner = login(con, "folzy", "t1")
    pub(con, tmp_path, gh, OLD, "release")
    beta = pub(con, tmp_path, gh, NEW, "beta")
    assert client.get(f"{WIN}/dev.json", headers=owner).json() == feed
    pause(con, beta)
    body = client.get(f"{WIN}/dev.json", headers=owner).json()
    assert body != feed and body["version"] == "0.1.10"                  # вместо ленты — сборка из админки
    other = {**feed, "version": "0.1.99"}
    gh.feeds[builds.BETA_FEEDS["windows"]] = other
    client.app.state.beta_cache = {}
    assert client.get(f"{WIN}/dev.json", headers=owner).json() == other  # другая версия — лента как раньше
    resume(con, beta)
    gh.feeds[builds.BETA_FEEDS["windows"]] = feed
    client.app.state.beta_cache = {}
    assert client.get(f"{WIN}/dev.json", headers=owner).json() == feed


# ---- ревью п. 4: выпуск, удаление, запасная ссылка ----

def counts(con, tmp_path):
    files = sorted(str(p.relative_to(tmp_path)) for p in tmp_path.rglob("*") if p.is_file())
    return con.execute("SELECT COUNT(*) FROM builds").fetchone()[0], files


def test_publish_of_paused_tag_to_other_channel_is_refused_without_changes(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)
    before = counts(con, tmp_path)

    with pytest.raises(BuildError) as raised:
        pub(con, tmp_path, gh, NEW, "release")

    assert raised.value.code == "paused"
    assert counts(con, tmp_path) == before
    assert builds.is_paused(con, dev.id)


def test_republish_to_same_channel_keeps_pause(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)

    again = pub(con, tmp_path, gh, NEW, "dev")

    assert again.id == dev.id and builds.is_paused(con, dev.id)


def test_remove_paused_build_does_not_leak_pause_or_alerts_to_next_build(con, tmp_path, gh):
    pub(con, tmp_path, gh, OLD)
    last = pub(con, tmp_path, gh, NEW)
    pause(con, last)
    con.execute("INSERT INTO rollout_alerts (build_id, kind, created_at) VALUES (?, 'pause', ?)", (last.id, now_ms()))

    builds.remove(con, tmp_path, last.id)
    fresh = pub(con, tmp_path, gh, "windows-v0.1.12")

    assert fresh.id == last.id                                   # id переиспользован
    assert not builds.is_paused(con, fresh.id)
    assert con.execute("SELECT COUNT(*) FROM rollout_alerts WHERE build_id = ?", (fresh.id,)).fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM build_pauses WHERE build_id = ?", (fresh.id,)).fetchone()[0] == 0


def test_has_paused_ignores_revoked_and_fileless_builds(con, tmp_path, gh):
    dev = pub(con, tmp_path, gh, NEW, "dev")
    pause(con, dev)
    assert builds.has_paused(con, "windows", "dev")

    builds.set_revoked(con, dev.id, True)
    assert not builds.has_paused(con, "windows", "dev")

    builds.set_revoked(con, dev.id, False)
    assert builds.has_paused(con, "windows", "dev")
    con.execute("UPDATE builds SET file = '', size = 0 WHERE id = ?", (dev.id,))
    assert not builds.has_paused(con, "windows", "dev")
