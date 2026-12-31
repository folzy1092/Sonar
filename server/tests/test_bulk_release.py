"""Four-platform owner release is a separate preview/confirmation; no live GitHub."""
import asyncio
import hashlib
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
        digest = hashlib.sha256(payload).hexdigest()
        version = "1.2.0+42" if platform in builds.DESKTOP else "1.2.0"
        con.execute("INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
                    "published_at, published_by) VALUES (?, 'beta', ?, ?, 42, '{}', NULL, ?, ?, ?, 1000, 'owner')",
                    (platform, tag, version, rel, len(payload), digest))
        env = update_signing.sign_artifact({"platform": platform, "id": tag, "size": len(payload),
                                           "sha256": digest, "published_at": 1000}, key)
        con.execute("INSERT INTO update_artifacts (tag, sha256, size, published_at, envelope) VALUES (?, ?, ?, 1000, ?)",
                    (tag, digest, len(payload), env))
    async def train(tags):
        assert tags == TAGS
        return "a" * 40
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
        async def changed(tags):
            return "b" * 40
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
    monkeypatch.setattr(gh, "_json", answer)
    assert asyncio.run(gh.candidate_train(TAGS)) == tip
    files.append({"filename": "ios/Sonar/Playback/PlaybackEngine.swift"})
    with pytest.raises(builds.BuildError):
        asyncio.run(gh.candidate_train(TAGS))

def test_bulk_cleanup_failure_keeps_published_row(prepared, con, monkeypatch):
    def failed(*args, **kwargs):
        raise OSError("fixture disk")
    monkeypatch.setattr(builds, "prune", failed)
    press(prepared, preview(prepared))
    assert all(public(con))
    assert "очистка старых файлов не завершена" in prepared.shower.shown[-1].html
