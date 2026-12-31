"""Four-platform owner release is a separate preview/confirmation; no live GitHub."""
import asyncio
import hashlib
from types import SimpleNamespace
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import pytest
from sonar import builds, update_keys, update_signing
from sonar.bot import publishing as P
from test_publishing import buttons, ctx, press  # noqa: F401

TAGS = ("windows-v1.2.0+42", "ios-build-42", "android-build-42", "macos-v1.2.0+42")

@pytest.fixture
def prepared(ctx, con, monkeypatch):
    key = Ed25519PrivateKey.generate()
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {update_signing.key_id(key.public_key()): key.public_key()})
    for platform, tag in zip(P.PLATFORMS, TAGS):
        file = builds.FILES[platform]
        rel = f"beta/{platform}/{tag}/{file}"
        folder = builds.build_dir(ctx.settings.data_dir, "beta", platform, tag)
        folder.mkdir(parents=True)
        payload = ("synthetic " + platform).encode()
        (folder / file).write_bytes(payload)
        signature = "synthetic signature " + platform if platform in builds.DESKTOP else None
        if signature:
            (folder / (file + ".sig")).write_text(signature, encoding="utf-8")
        digest = hashlib.sha256(payload).hexdigest()
        version = "1.2.0+42" if platform in builds.DESKTOP else "1.2.0"
        con.execute("INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
                    "published_at, published_by) VALUES (?, 'beta', ?, ?, 42, '{}', ?, ?, ?, ?, 1000, 'owner')",
                    (platform, tag, version, signature, rel, len(payload), digest))
        env = update_signing.sign_artifact({"platform": platform, "id": tag, "size": len(payload),
                                           "sha256": digest, "published_at": 1000}, key)
        con.execute("INSERT INTO update_artifacts (tag, sha256, size, published_at, envelope) VALUES (?, ?, ?, 1000, ?)",
                    (tag, digest, len(payload), env))
    async def train(rows):
        assert tuple(b.tag for b in rows) == TAGS
        return "a" * 40, tuple((b.tag, "a" * 40) for b in rows)
    ctx.github.candidate_train = train
    return ctx


def preview(ctx):
    press(ctx, "bld:releaseall")
    return next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:publishall:"))


def public(con):
    return [builds.pinned(con, platform, "release", tag) for platform, tag in zip(P.PLATFORMS, TAGS)]


def test_bulk_owner_preview_and_one_shot(prepared, con):
    press(prepared, "bld:list")
    assert "bld:releaseall" in buttons(prepared.shower.shown[-1])
    confirm = preview(prepared)
    assert not any(public(con))
    assert press(prepared, confirm, uid=200).answers == ["Только для владельца"]
    press(prepared, confirm)
    assert all(public(con))
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='promote_build'").fetchone()[0] == 4
    press(prepared, confirm)
    assert "устарело" in prepared.shower.shown[-1].html
    press(prepared, preview(prepared))
    assert all(public(con)) and "Уже выпущена" in prepared.shower.shown[-1].html
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='promote_build'").fetchone()[0] == 4


@pytest.mark.parametrize("change", ["unsigned", "missing", "stale", "tampered"])
def test_bulk_blocks_all_before_any_publication(prepared, con, change):
    confirm = preview(prepared)
    if change == "unsigned":
        con.execute("DELETE FROM update_artifacts WHERE tag=?", (TAGS[3],))
    elif change == "missing":
        con.execute("UPDATE builds SET file='' WHERE tag=?", (TAGS[3],))
    elif change == "stale":
        async def changed(rows):
            return "b" * 40, tuple((b.tag, "b" * 40) for b in rows)
        prepared.github.candidate_train = changed
    else:
        row=builds.pinned(con, "ios", "beta", TAGS[1])
        builds.file_path(prepared.settings.data_dir, row).write_bytes(b"tampered")
    press(prepared, confirm)
    assert not any(public(con))


def test_cohort_only_accepts_same_main_or_marker_changes(monkeypatch):
    gh = builds.GitHub()
    tip, old = "a"*40, "b"*40
    files = [{"filename": ".github/release-requests/all.txt"}]
    async def answer(url):
        if url.endswith("/commits/main"):
            return {"sha": tip}
        return {"status": "ahead", "base_commit": {"sha": old}, "merge_base_commit": {"sha": old},
                "total_commits": 1, "commits": [{"sha": tip}], "files": files}
    async def origin(b):
        return b.tag, old
    monkeypatch.setattr(gh, "_json", answer)
    monkeypatch.setattr(gh, "_candidate_origin", origin)
    rows=tuple(SimpleNamespace(tag=tag) for tag in TAGS)
    assert asyncio.run(gh.candidate_train(rows)) == (tip, tuple((tag, old) for tag in TAGS))
    files.append({"filename": "ios/Sonar/Playback/PlaybackEngine.swift"})
    with pytest.raises(builds.BuildError):
        asyncio.run(gh.candidate_train(rows))

def test_bulk_cleanup_failure_keeps_published_row(prepared, con, monkeypatch):
    def failed(*args, **kwargs):
        raise OSError("fixture disk")
    monkeypatch.setattr(builds, "prune", failed)
    press(prepared, preview(prepared))
    assert all(public(con))
    assert "очистка старых файлов не завершена" in prepared.shower.shown[-1].html

def test_bulk_rechecks_bytes_after_last_network_await(prepared, con):
    confirm=preview(prepared)
    original=prepared.github.candidate_train
    async def mutate(rows):
        result=await original(rows)
        p=builds.file_path(prepared.settings.data_dir, rows[0])
        data=p.read_bytes()
        p.write_bytes(data[:-1]+b"!")
        return result
    prepared.github.candidate_train=mutate
    press(prepared, confirm)
    assert not any(public(con))


def test_bulk_same_main_changed_tag_identity_rejected(prepared, con):
    confirm=preview(prepared)
    async def changed(rows):
        return "a"*40, tuple((b.tag, "b"*40) for b in rows)
    prepared.github.candidate_train=changed
    press(prepared, confirm)
    assert not any(public(con))


def test_bulk_partial_failure_replay_and_new_confirmation(prepared, con, monkeypatch):
    original=builds.promote
    def fail_android(con, data_dir, build_id, *args, **kwargs):
        if builds.get(con, build_id).platform=="android":
            raise OSError("fixture disk")
        return original(con, data_dir, build_id, *args, **kwargs)
    monkeypatch.setattr(builds, "promote", fail_android)
    confirm=preview(prepared)
    press(prepared, confirm)
    assert [b is not None for b in public(con)] == [True, True, False, True]
    assert "Не выпущена" in prepared.shower.shown[-1].html
    press(prepared, confirm)
    assert "устарело" in prepared.shower.shown[-1].html
    monkeypatch.setattr(builds, "promote", original)
    press(prepared, preview(prepared))
    assert all(public(con))
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='promote_build'").fetchone()[0] == 4


def test_candidate_origin_pins_signed_bytes_tag_and_run(prepared, con, monkeypatch):
    gh=builds.GitHub()
    b=builds.pinned(con, "android", "beta", TAGS[2])
    source="a"*40
    envelope=con.execute("SELECT envelope FROM update_artifacts WHERE tag=?", (b.tag,)).fetchone()[0].encode("ascii")
    base="https://api.github.com/repos/folzy1092/Sonar/releases/assets/"
    release={"tag_name":b.tag,"prerelease":True,"id":2,"target_commitish":source,
             "published_at":"2026-12-31T12:00:00Z","name":"Sonar 1.2.0 (42) для Android",
             "assets":[{"name":builds.FILES["android"],"id":3,"state":"uploaded","size":b.size,
                        "digest":"sha256:"+b.sha256,"url":base+"3"},
                       {"name":builds.ARTIFACT_SIGNATURE,"id":4,"state":"uploaded","size":len(envelope),
                        "digest":"sha256:"+hashlib.sha256(envelope).hexdigest(),"url":base+"4"}]}
    tag_object={"type":"commit","sha":source}
    async def rel(tag):
        assert tag==b.tag
        return release
    async def download(url, path, limit):
        assert url==base+"4" and len(envelope)<=limit
        path.write_bytes(envelope)
        return len(envelope),hashlib.sha256(envelope).hexdigest()
    async def api(url):
        if "/git/ref/tags/" in url:
            return {"object":tag_object}
        return {"total_count":1,"workflow_runs":[{"event":"workflow_dispatch","head_branch":"main",
                 "head_sha":source,"path":".github/workflows/android.yml","display_title":f"Sonar candidate {source}",
                 "status":"completed","conclusion":"success","repository":{"full_name":builds.REPO},
                 "head_repository":{"full_name":builds.REPO},"created_at":"2026-12-31T11:00:00Z",
                 "updated_at":"2026-12-31T13:00:00Z","id":5,"run_attempt":1}]}
    monkeypatch.setattr(gh,"release",rel);monkeypatch.setattr(gh,"download",download);monkeypatch.setattr(gh,"_json",api)
    assert asyncio.run(gh._candidate_origin(b)) == (b.tag, source, 2, release["published_at"], 3, 4, None, 5, 1)
    tag_object["sha"]="c"*40
    with pytest.raises(builds.BuildError):
        asyncio.run(gh._candidate_origin(b))

@pytest.mark.parametrize("event", ["push", "workflow_dispatch"])
def test_macos_origin_uses_shipped_owner_gated_candidate_job(prepared, con, monkeypatch, event):
    gh=builds.GitHub()
    b=builds.pinned(con, "macos", "beta", TAGS[3])
    source="a"*40
    envelope=con.execute("SELECT envelope FROM update_artifacts WHERE tag=?", (b.tag,)).fetchone()[0].encode("ascii")
    signature=b.signature.encode("utf-8")
    base="https://api.github.com/repos/folzy1092/Sonar/releases/assets/"
    release={"tag_name":b.tag,"prerelease":True,"id":2,"target_commitish":source,
             "published_at":"2026-12-31T12:00:00Z",
             "assets":[{"name":builds.FILES["macos"],"id":3,"state":"uploaded","size":b.size,
                        "digest":"sha256:"+b.sha256,"url":base+"3"},
                       {"name":builds.ARTIFACT_SIGNATURE,"id":4,"state":"uploaded","size":len(envelope),
                        "digest":"sha256:"+hashlib.sha256(envelope).hexdigest(),"url":base+"4"},
                       {"name":builds.FILES["macos"]+".sig","id":6,"state":"uploaded","size":len(signature),
                        "digest":"sha256:"+hashlib.sha256(signature).hexdigest(),"url":base+"6"}]}
    owner={"login":"folzy1092","id":87141318}
    run={"event":event,"head_branch":"main","head_sha":source,"path":".github/workflows/macos.yml",
         "display_title":"ci: request macOS candidate" if event=="push" else "macOS",
         "status":"completed","conclusion":"success","repository":{"full_name":builds.REPO,"owner":owner},
         "head_repository":{"full_name":builds.REPO},"actor":dict(owner),"triggering_actor":dict(owner),
         "created_at":"2026-12-31T11:00:00Z","updated_at":"2026-12-31T13:00:00Z",
         "id":5,"run_attempt":1,"run_number":42}
    jobs=[{"name":name,"status":"completed","conclusion":conclusion,"head_sha":source,
           "run_id":5,"run_attempt":1,"started_at":"2026-12-31T11:59:00Z","completed_at":"2026-12-31T12:01:00Z"}
          for name, conclusion in (("push-request","success" if event=="push" else "skipped"),
                                   ("universal","success"),("candidate","success"))]
    async def rel(tag):
        assert tag==b.tag
        return release
    async def download(url, path, limit):
        raw={base+"4":envelope,base+"6":signature}[url]
        assert len(raw)<=limit
        path.write_bytes(raw)
        return len(raw),hashlib.sha256(raw).hexdigest()
    async def api(url):
        if "/git/ref/tags/" in url:
            return {"object":{"type":"commit","sha":source}}
        if "/attempts/1/jobs" in url:
            return {"total_count":3,"jobs":jobs}
        return {"total_count":1,"workflow_runs":[run]}
    monkeypatch.setattr(gh,"release",rel);monkeypatch.setattr(gh,"download",download);monkeypatch.setattr(gh,"_json",api)
    assert asyncio.run(gh._candidate_origin(b)) == (b.tag, source, 2, release["published_at"], 3, 4, 6, 5, 1)
    jobs[-1]["conclusion"]="skipped"
    with pytest.raises(builds.BuildError):
        asyncio.run(gh._candidate_origin(b))
    jobs[-1]["conclusion"]="success"
    run["triggering_actor"]["id"]=1
    with pytest.raises(builds.BuildError):
        asyncio.run(gh._candidate_origin(b))


@pytest.mark.parametrize("change", ["late_tamper", "absent"])
def test_bulk_desktop_signature_is_required_after_network(prepared, con, change):
    confirm=preview(prepared)
    original=prepared.github.candidate_train
    b=builds.pinned(con, "windows", "beta", TAGS[0])
    path=builds.file_path(prepared.settings.data_dir, b)
    sidecar=path.with_name(path.name+".sig")
    if change=="absent":
        sidecar.unlink()
    else:
        async def late(rows):
            result=await original(rows)
            sidecar.write_text("changed signature", encoding="utf-8")
            return result
        prepared.github.candidate_train=late
    press(prepared, confirm)
    assert not any(public(con))


def test_bulk_cannot_reconfirm_corrupt_public_desktop_signature(prepared, con):
    press(prepared, preview(prepared))
    b=builds.pinned(con, "macos", "release", TAGS[3])
    path=builds.file_path(prepared.settings.data_dir, b)
    path.with_name(path.name+".sig").write_text("changed", encoding="utf-8")
    press(prepared, "bld:releaseall")
    assert not any(x.startswith("bld:publishall:") for x in buttons(prepared.shower.shown[-1]))
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='promote_build'").fetchone()[0] == 4
