"""Выпуск через owner-only callback, на закрытом fake GitHub и настоящей БД сборок."""
import asyncio
import hashlib
from dataclasses import replace

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from sonar import builds, update_keys, update_signing
from sonar.bot import closed_releases as C, publishing as P
from sonar.release_candidates import FileFingerprint, MainRunProof, StagedCandidate

from test_publishing import OWNER, STRANGER, buttons, ctx, query


MAIN = "a" * 40
OTHER = "b" * 40
AT = 1_800_000_000_123
TAGS = {"windows": "windows-v1.0.1+200", "ios": "ios-build-1476", "android": "android-build-1504"}


class FakePrivateGitHub:
    """Сетевое скачивание заменено записями закрытого хранилища. Публичный клиент — другой объект."""

    def __init__(self):
        self.payloads = {}
        self.reads = []
        self.after_read = None

    async def download(self, storage_id, name, dest, limit):
        self.reads.append((storage_id, name, limit))
        data = self.payloads[storage_id][name]
        assert len(data) <= limit
        dest.write_bytes(data)
        if self.after_read:
            self.after_read()


class FakeClosedSource:
    def __init__(self, platforms):
        self.git = FakePrivateGitHub()
        self.snapshots = 0
        self.error = None
        self.signer = Ed25519PrivateKey.generate()
        candidates, proofs = [], []
        for offset, platform in enumerate(platforms):
            tag = TAGS[platform]
            storage = f"object-{platform}"
            run_id, run_number = 501 + offset, 200 + offset
            version = "1.0.1+200" if platform == "windows" else "1.0.1"
            exe = builds.FILES[platform]
            contents = f"fixture executable for {platform}".encode()
            sha256 = hashlib.sha256(contents).hexdigest()
            envelope = update_signing.sign_artifact(
                {"platform": platform, "id": tag, "size": len(contents), "sha256": sha256, "published_at": AT},
                self.signer,
            ).encode()
            files = {exe: contents, builds.ARTIFACT_SIGNATURE: envelope}
            if platform == "windows":
                files[f"{exe}.sig"] = b"fixture signature"
            self.git.payloads[storage] = files
            fingerprints = tuple(FileFingerprint(name, len(data), hashlib.sha256(data).hexdigest()) for name, data in files.items())
            candidates.append(StagedCandidate(storage, platform, tag, MAIN, run_id, 1, run_number, fingerprints, version, AT))
            proofs.append(MainRunProof(builds.REPO, builds.REPO, f".github/workflows/{platform}.yml", "push",
                                       "main", MAIN, "completed", "success", run_id, run_number, 1, tag, fingerprints, version, AT))
        self.view = C.Snapshot(MAIN, tuple(candidates), tuple(proofs))

    async def snapshot(self):
        self.snapshots += 1
        if self.error is not None:
            raise self.error
        return self.view

    async def read(self, storage_id, name, dest, *, limit):
        return await self.git.download(storage_id, name, dest, limit)


def attach(ctx, monkeypatch, platforms=("ios",)):
    source = FakeClosedSource(platforms)
    ci_public = source.signer.public_key()
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {update_signing.key_id(ci_public): ci_public})
    ctx.settings.bot_closed_candidates_enabled = True
    ctx.closed_releases = C.ClosedReleases(source)

    async def unexpected(*args, **kwargs):
        pytest.fail("the legacy public GitHub client must not run in closed mode")

    monkeypatch.setattr(ctx.github, "releases", unexpected)
    monkeypatch.setattr(ctx.github, "release", unexpected)
    monkeypatch.setattr(ctx.github, "download", unexpected)
    return source


def press(ctx, data, uid=OWNER, message_id=1, chat_type="private"):
    q = query(data, uid)
    q.message.chat.type = chat_type
    q.message.message_id = message_id
    asyncio.run(P.bld_button(q, ctx))
    return q


def review(ctx, msg=1):
    press(ctx, "bld:gh", message_id=msg)
    callback, = [cb for cb in buttons(ctx.shower.shown[-1]) if cb.startswith("bld:closed:")]
    assert len(callback.encode()) <= 64
    return callback


def test_one_owner_click_publishes_all_reviewed_platforms_once(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch, ("windows", "ios", "android"))
    callback = review(ctx)
    assert all(tag in ctx.shower.shown[-1].html for tag in TAGS.values())
    assert not builds.listing(con) and not source.git.reads
    press(ctx, callback)
    assert {row.tag for row in builds.listing(con) if row.channel == "release"} == set(TAGS.values())
    assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 3
    assert "Выпущено" in ctx.shower.shown[-1].html
    downloaded = list(source.git.reads)
    press(ctx, callback)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html and source.git.reads == downloaded


def test_stranger_or_other_message_cannot_consume_review(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    before = press(ctx, "bld:gh", uid=STRANGER)
    assert before.answers == ["Только для владельца"] and source.snapshots == 0
    callback = review(ctx, msg=8)
    press(ctx, callback, uid=STRANGER, message_id=8)
    press(ctx, callback, message_id=8, chat_type="group")
    press(ctx, callback, message_id=9)
    assert not source.git.reads and not builds.listing(con)
    press(ctx, callback, message_id=8)
    assert len(builds.listing(con)) == 1


@pytest.mark.parametrize("reason", ["dev", "missing_sha", "error", "missing_adapter"])
def test_opt_in_unknown_source_never_falls_back_to_public(ctx, con, monkeypatch, reason):
    source = attach(ctx, monkeypatch)
    if reason == "dev":
        source.view = replace(source.view, proofs=(replace(source.view.proofs[0], branch="dev"),))
    if reason == "missing_sha":
        source.view = replace(source.view, main_sha=None)
    if reason == "error":
        source.error = RuntimeError("internal provider error")
    if reason == "missing_adapter":
        ctx.closed_releases = None
    press(ctx, "bld:gh")
    assert not any(cb.startswith("bld:closed:") for cb in buttons(ctx.shower.shown[-1]))
    press(ctx, "bld:fresh:all")
    press(ctx, "bld:pub:ios-build-776")
    assert not source.git.reads and not builds.listing(con)


@pytest.mark.parametrize("when", ["before_click", "during_download"])
def test_changed_main_never_replaces_review_or_reaches_stable(ctx, con, monkeypatch, when):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    change = lambda: setattr(source, "view", replace(source.view, main_sha=OTHER))
    if when == "before_click":
        change()
    else:
        source.git.after_read = change
    press(ctx, callback)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html
    assert bool(source.git.reads) == (when == "during_download")
    assert not builds.listing(con)


@pytest.mark.parametrize("damage", ["changed_file", "unknown_key"])
def test_closed_download_requires_verified_bytes_and_trusted_signature(ctx, con, monkeypatch, damage):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    if damage == "changed_file":
        name = builds.FILES["ios"]
        original = source.git.payloads["object-ios"][name]
        source.git.payloads["object-ios"][name] = b"x" * len(original)
    else:
        monkeypatch.setattr(update_keys, "artifact_keys", lambda: {})
    press(ctx, callback)
    assert source.git.reads
    assert not builds.listing(con)
    assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 0


def test_default_keeps_legacy_button_even_with_injected_source(ctx, con):
    source = FakeClosedSource(("ios",))
    ctx.closed_releases = C.ClosedReleases(source)
    press(ctx, "bld:gh")
    assert "bld:fresh:all" in buttons(ctx.shower.shown[-1])
    press(ctx, "bld:fresh:all")
    assert builds.pinned(con, "ios", "release", "ios-build-776") is not None
    assert not source.snapshots and not source.git.reads


@pytest.mark.parametrize("existing_file", ["existing", ""])
def test_existing_entitlement_cannot_be_overwritten_during_download(ctx, con, monkeypatch, existing_file):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    tag = TAGS["ios"]

    def insert_entitled_release():
        if builds.pinned(con, "ios", "release", tag, any_state=True) is not None:
            return
        assert con.execute("SELECT COUNT(*) FROM builds").fetchone()[0] == 0
        now = AT - 60_000
        # A concurrent administrative action registered a Deep release while our asset was being read.
        con.execute(
            "INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
            "published_at, published_by, audience_json, minimum) "
            "VALUES ('ios', 'release', ?, '1.0.1', 1476, '{}', NULL, ?, 1, 'x', ?, 'admin', ?, NULL)",
            (tag, existing_file, now, '{"deep":true}'),
        )

    source.git.after_read = insert_entitled_release
    press(ctx, callback)
    existing = builds.pinned(con, "ios", "release", tag, any_state=True)
    assert existing is not None and existing.deep and not builds.visible_to(existing, None)
    assert existing.published_by == "admin"
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html


def test_new_failed_attempt_invalidates_existing_owner_button(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    old = source.view.proofs[0]
    rerun = replace(old, run_attempt=2, conclusion="failure", fingerprints=())
    source.view = replace(source.view, proofs=(old, rerun))
    press(ctx, callback)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html
    assert not builds.listing(con) and not source.git.reads


def test_review_is_time_bound_before_touching_closed_store(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    tick = [1.0]
    ctx.closed_releases.clock = lambda: tick[0]
    callback = review(ctx)
    tick[0] += 301
    press(ctx, callback)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html
    assert not source.git.reads and not builds.listing(con)


def test_review_expiring_during_download_does_not_publish(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    tick = [1.0]
    ctx.closed_releases.clock = lambda: tick[0]
    callback = review(ctx)
    source.git.after_read = lambda: tick.__setitem__(0, 301.0)
    press(ctx, callback)
    assert source.git.reads and not builds.listing(con)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html


def _drift(ctx, source, kind):
    controller = ctx.closed_releases
    if kind == "owner":
        ctx.is_owner = lambda uid: uid == STRANGER
    elif kind == "flag":
        ctx.settings.bot_closed_candidates_enabled = False
    elif kind == "controller":
        ctx.closed_releases = C.ClosedReleases(source)
    elif kind == "adapter":
        controller.source = FakeClosedSource(("ios",))
    elif kind == "confirmation":
        controller.invalidate((OWNER, OWNER, 1))
    elif kind != "unchanged":
        raise AssertionError(kind)


@pytest.mark.parametrize("kind", ["owner", "flag", "controller", "adapter", "confirmation", "unchanged"])
def test_authority_is_rechecked_after_final_source_response(ctx, con, monkeypatch, kind):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    orig = source.snapshot
    hit = []

    async def snapshot():
        answer = await orig()
        # This is the final metadata refresh, after all candidate files were read.
        if len(source.git.reads) == 2 and not hit:
            await asyncio.sleep(0)
            hit.append(kind)
            _drift(ctx, source, kind)
        return answer

    monkeypatch.setattr(source, "snapshot", snapshot)
    press(ctx, callback)
    assert hit == [kind]
    if kind == "unchanged":
        b, = builds.listing(con)
        assert b.tag == TAGS["ios"] and b.channel == "release"
        assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 1
    else:
        assert not builds.listing(con)
        assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 0
        assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html


@pytest.mark.parametrize("kind", ["owner", "flag", "controller", "adapter"])
def test_authority_drift_during_review_produces_no_confirmation(ctx, con, monkeypatch, kind):
    source = attach(ctx, monkeypatch)
    orig = source.snapshot

    async def snapshot():
        answer = await orig()
        await asyncio.sleep(0)
        _drift(ctx, source, kind)
        return answer

    monkeypatch.setattr(source, "snapshot", snapshot)
    press(ctx, "bld:gh")
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html
    assert not any(cb.startswith("bld:closed:") for cb in buttons(ctx.shower.shown[-1]))
    assert not source.git.reads and not builds.listing(con)


def test_closed_callback_disabling_mode_during_answer_never_uses_legacy(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    q = query("bld:fresh:all")
    q.message.chat.type = "private"

    async def answer(*args, **kwargs):
        await asyncio.sleep(0)
        ctx.settings.bot_closed_candidates_enabled = False

    q.answer = answer
    asyncio.run(P.bld_button(q, ctx))
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html
    assert not source.git.reads and not builds.listing(con)


def test_closed_confirmation_stops_when_adapter_changes_while_reading_asset(ctx, con, monkeypatch):
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    source.git.after_read = lambda: _drift(ctx, source, "adapter")
    press(ctx, callback)
    assert len(source.git.reads) == 1 and not builds.listing(con)
    assert C.REVIEW_EXPIRED in ctx.shower.shown[-1].html


def test_closed_deep_button_is_visibly_blocked_not_promoted_to_all(ctx, con, monkeypatch):
    dev = asyncio.run(builds.publish(con, ctx.settings.data_dir, ctx.github, "ios-build-776", "dev",
                                     {"ru": "тест", "en": "test"}, "ci"))
    source = attach(ctx, monkeypatch)
    callback = review(ctx)
    assert "Для всех. Выпуск только для Deep пока недоступен." in ctx.shower.shown[-1].html
    assert callback.startswith("bld:closed:")
    press(ctx, f"bld:deep:{dev.id}")
    assert C.DEEP_BLOCKED in ctx.shower.shown[-1].html
    assert all(row.channel != "release" for row in builds.listing(con))
    assert not source.git.reads
