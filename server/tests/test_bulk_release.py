"""The owner publishes an official, signed four-platform set directly from CI."""
import asyncio
import hashlib

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import pytest

from sonar import builds, bulk_ci_release, macos_installer, update_keys, update_signing
from sonar.bot import publishing as P
from test_publishing import buttons, ctx, press, query  # noqa: F401

TAGS = ("windows-v1.2.0+42", "ios-build-42", "android-build-42", "macos-v1.2.0+42")
SOURCE = "a" * 40
PUBLISHED = "2027-01-01T10:01:00Z"


@pytest.fixture
def prepared(ctx, monkeypatch):
    key = Ed25519PrivateKey.generate()
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {update_signing.key_id(key.public_key()): key.public_key()})
    github = builds.GitHub()
    root = builds.API + "/releases/assets/"
    payloads, releases, runs = {}, {}, {}
    owner = {"login": "folzy1092", "id": 87141318}

    def asset(name, payload):
        n = len(payloads) + 1
        url = root + str(n)
        payloads[url] = payload
        return {"name": name, "url": url, "id": n, "state": "uploaded", "size": len(payload),
                "digest": "sha256:" + hashlib.sha256(payload).hexdigest()}

    for n, (platform, tag) in enumerate(zip(P.PLATFORMS, TAGS, strict=True), 1):
        name = builds.FILES[platform]
        payload = ("synthetic " + platform).encode()
        assets = [asset(name, payload)]
        if platform == "windows":
            original = "Sonar_1.2.0+42_x64-setup.exe"
            assets += [asset(original, payload), asset(original + ".sig", b"windows signature")]
        elif platform == "macos":
            assets += [asset(name + ".sig", b"macos signature"), asset("Sonar.dmg", b"synthetic DMG")]
        envelope = update_signing.sign_artifact({"platform": platform, "id": tag, "size": len(payload),
                                                 "sha256": hashlib.sha256(payload).hexdigest(), "published_at": 1000}, key)
        assets.append(asset(builds.ARTIFACT_SIGNATURE, envelope.encode("ascii")))
        title = "Sonar 1.2.0 (42)" if platform in builds.BUILD_NUMBERED else "Sonar 1.2.0 (сборка 42)"
        releases[tag] = {"tag_name": tag, "prerelease": True, "draft": False, "id": n,
                         "target_commitish": SOURCE, "published_at": PUBLISHED, "assets": assets, "name": title}
        runs[platform] = {"event": "workflow_dispatch", "head_branch": "main", "head_sha": SOURCE,
                          "path": f".github/workflows/{platform}.yml", "display_title": f"Sonar candidate {SOURCE}",
                          "status": "completed", "conclusion": "success", "id": n, "run_attempt": 1, "run_number": 42,
                          "repository": {"full_name": builds.REPO, "owner": owner},
                          "head_repository": {"full_name": builds.REPO}, "actor": dict(owner), "triggering_actor": dict(owner),
                          "created_at": "2027-01-01T10:00:00Z", "updated_at": "2027-01-01T10:02:00Z"}
    jobs = [{"name": name, "head_sha": SOURCE, "status": "completed", "conclusion": conclusion, "run_id": 4,
             "run_attempt": 1, "started_at": "2027-01-01T10:00:00Z", "completed_at": "2027-01-01T10:02:00Z"}
            for name, conclusion in (("push-request", "skipped"), ("universal", "success"), ("candidate", "success"))]

    async def api(url):
        if url.endswith("/commits/main"):
            return {"sha": SOURCE}
        if "/compare/" in url:
            return {"status": "identical", "base_commit": {"sha": SOURCE}, "merge_base_commit": {"sha": SOURCE}}
        if "/git/ref/tags/" in url:
            return {"object": {"type": "commit", "sha": SOURCE}}
        if "/actions/workflows/" in url:
            platform = url.split("/actions/workflows/")[1].split(".yml")[0]
            return {"total_count": 1, "workflow_runs": [runs[platform]]}
        if url.endswith("/actions/runs/4/attempts/1/jobs?per_page=100"):
            return {"total_count": len(jobs), "jobs": jobs}
        if url.endswith("/releases?per_page=30"):
            return list(releases.values())
        pytest.fail(url)

    async def download(url, dest, limit=builds.MAX_BYTES):
        payload = payloads[url]
        assert len(payload) <= limit
        dest.write_bytes(payload)
        return len(payload), hashlib.sha256(payload).hexdigest()

    monkeypatch.setattr(github, "_json", api)
    monkeypatch.setattr(github, "download", download)
    ctx.github = github
    ctx.releases, ctx.payloads, ctx.runs, ctx.jobs = releases, payloads, runs, jobs
    return ctx


def preview(ctx):
    press(ctx, "bld:releaseall")
    return next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:publishall:"))


def public(con):
    return [builds.pinned(con, platform, "release", tag) for platform, tag in zip(P.PLATFORMS, TAGS, strict=True)]


def test_publish_direct_with_unrelated_personal_selection(prepared, con):
    con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at, published_by) "
                "VALUES ('windows', 'dev', 'windows-v1.2.0+41', '1.2.0+41', '{}', 'dev/previous', 1, 'old', 1, 'owner')")
    personal = builds.current(con, "windows", "dev")
    builds.select_build(con, personal.id, True)
    con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at, published_by) "
                "VALUES ('windows', 'release', 'windows-v1.2.0+41', '1.2.0+41', '{}', 'release/previous', 1, 'old', 1, 'owner')")
    builds.select_build(con, builds.current(con, "windows", "release").id, True)
    press(prepared, "bld:list")
    assert "bld:releaseall" in buttons(prepared.shower.shown[-1])
    confirm = preview(prepared)
    assert not any(public(con))
    assert press(prepared, confirm, uid=200).answers == ["Только для владельца"]
    press(prepared, confirm)
    assert all(public(con))
    assert builds.selected_id(con, "windows", "dev") == personal.id
    assert builds.current(con, "windows", "release").tag == TAGS[0]
    assert con.execute("SELECT COUNT(*) FROM builds WHERE channel='beta'").fetchone()[0] == 0
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='publish_build'").fetchone()[0] == 4
    assert macos_installer.cached(con, prepared.settings.data_dir).path.read_bytes() == b"synthetic DMG"
    press(prepared, confirm)
    assert "устарело" in prepared.shower.shown[-1].html
    press(prepared, preview(prepared))
    assert "Уже выпущена" in prepared.shower.shown[-1].html
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='publish_build'").fetchone()[0] == 4


@pytest.mark.parametrize("change", ["unsigned", "missing", "new_identity", "tampered", "hold", "old_macos_pin"])
def test_confirmation_rechecks_entire_set(prepared, con, change):
    confirm = preview(prepared)
    if change == "unsigned":
        prepared.releases[TAGS[3]]["assets"].pop()
    elif change == "missing":
        del prepared.releases[TAGS[2]]
    elif change == "new_identity":
        prepared.releases[TAGS[0]]["id"] += 9
    elif change == "tampered":
        a = prepared.releases[TAGS[1]]["assets"][0]
        prepared.payloads[a["url"]] = b"wrong bytes"
    elif change == "old_macos_pin":
        con.execute("INSERT INTO kv(key, value) VALUES (?, ?)", ("macos_installer:" + TAGS[3], "{}"))
    else:
        con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at, published_by, revoked) "
                    "VALUES ('ios', 'beta', ?, '1.2.0', '{}', 'beta/old', 1, 'old', 1, 'owner', 1)", (TAGS[1],))
    press(prepared, confirm)
    assert not any(public(con))
    assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 0


def test_retry_after_disk_failure_has_no_partial_release(prepared, con, monkeypatch):
    def fail(*args):
        raise OSError("fixture disk failure")

    with monkeypatch.context() as m:
        m.setattr(macos_installer, "store_download", fail)
        press(prepared, preview(prepared))
        assert not any(public(con))
        assert not con.execute("SELECT 1 FROM admin_audit WHERE action='publish_build'").fetchone()
    press(prepared, preview(prepared))
    assert all(public(con))


def test_cleanup_failure_keeps_complete_release(prepared, con, monkeypatch):
    def fail(*args, **kwargs):
        raise OSError("fixture disk failure")
    monkeypatch.setattr(builds, "prune", fail)
    press(prepared, preview(prepared))
    assert all(public(con))
    assert "очистка старых файлов не завершена" in prepared.shower.shown[-1].html


@pytest.mark.parametrize("file_name", ["server/sonar/bot/publishing.py", "docs/RELEASE_CANDIDATES.md",
                                      ".github/release-requests/all.txt", "ios/Sonar/Playback/PlaybackEngine.swift"])
def test_server_update_reuses_identical_client_set(file_name, monkeypatch):
    gh = builds.GitHub()
    tip = "b" * 40

    async def api(url):
        if url.endswith("/commits/main"):
            return {"sha": tip}
        return {"status": "ahead", "base_commit": {"sha": SOURCE}, "merge_base_commit": {"sha": SOURCE},
                "total_commits": 1, "commits": [{"sha": tip}], "files": [{"filename": file_name}]}

    monkeypatch.setattr(gh, "_json", api)
    check = gh.check_candidate_sources(tip, ((TAGS[0], SOURCE),))
    if file_name.startswith("ios/"):
        with pytest.raises(builds.BuildError):
            asyncio.run(check)
    else:
        asyncio.run(check)


@pytest.mark.parametrize("change", ["tag", "job", "owner", "signature", "version"])
def test_preview_requires_official_signed_candidates(prepared, con, monkeypatch, change):
    if change == "tag":
        original = prepared.github._json

        async def changed_tag(url):
            if "/git/ref/tags/" in url:
                return {"object": {"type": "commit", "sha": "c" * 40}}
            return await original(url)
        monkeypatch.setattr(prepared.github, "_json", changed_tag)
    elif change == "job":
        prepared.jobs[-1]["conclusion"] = "skipped"
    elif change == "owner":
        prepared.runs["macos"]["triggering_actor"]["id"] = 1
    elif change == "version":
        prepared.releases[TAGS[2]]["name"] = "Sonar 1.2.1 (42)"
    else:
        pair = prepared.releases[TAGS[0]]["assets"][2]
        prepared.payloads[pair["url"]] = b"tampered signature"
    press(prepared, "bld:releaseall")
    assert not any(x.startswith("bld:publishall:") for x in buttons(prepared.shower.shown[-1]))
    assert not any(public(con))


@pytest.mark.parametrize("platform", ["windows", "macos"])
def test_another_tap_does_not_cancel_download_or_allow_modified_files(prepared, con, monkeypatch, platform):
    confirm = preview(prepared)
    original = bulk_ci_release.download

    async def changed(gh, candidates, targets, stage):
        await original(gh, candidates, targets, stage)
        duplicate = query(confirm)
        await P.bld_button(duplicate, prepared)
        assert duplicate.answers == ["Комплект уже проверяется. Дождись результата."]
        name = builds.FILES[platform] + ".sig" if platform == "windows" else "Sonar.dmg"
        (stage / platform / name).write_bytes(b"changed after download")

    monkeypatch.setattr(bulk_ci_release, "download", changed)
    press(prepared, confirm)
    assert not any(public(con))
