"""Publish the current signed client set as one public release."""
from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path

from . import builds, macos_installer
from .admin.users import audit
from .db import tx

PLATFORMS = ("windows", "ios", "android", "macos")


def installer(candidate: builds.Candidate) -> dict:
    b = candidate.build
    return macos_installer._official_asset(candidate.release, b.tag, b.sha256, b.size)


def fingerprint(candidates):
    return tuple((c.build, c.origin, c.plan, c.envelope,
                  installer(c) if c.build.platform == "macos" else None) for c in candidates)


async def latest(gh: builds.GitHub) -> tuple[str, tuple[builds.Candidate, ...]]:
    sha = await gh.main_sha()
    releases = await gh.releases()
    by_platform = {}
    for rel in releases:
        if rel.get("prerelease") is not True:
            continue
        platform = builds.platform_of(rel["tag_name"])
        old = by_platform.get(platform)
        if old is None or (rel.get("published_at") or "") > (old.get("published_at") or ""):
            by_platform[platform] = rel
    if any(p not in by_platform for p in PLATFORMS):
        raise builds.BuildError("no_build")
    candidates = tuple(await asyncio.gather(*(gh.verified_candidate(by_platform[p]) for p in PLATFORMS)))
    if len({c.build.display_version for c in candidates}) != 1:
        raise builds.BuildError("bad_target")
    installer(candidates[-1])
    await gh.check_candidate_sources(sha, tuple(c.origin for c in candidates))
    return sha, candidates


def destinations(con, candidates):
    """Snapshot public targets independently of personal and beta selections."""
    rows = []
    for c in candidates:
        b = c.build
        for channel in builds.CHANNELS:
            row = builds.pinned(con, b.platform, channel, b.tag, any_state=True)
            if row and (row.revoked or builds.is_paused(con, row.id)):
                raise builds.BuildError("paused")
        existing = builds.pinned(con, b.platform, "release", b.tag, any_state=True)
        if existing and (existing.removed or not builds.visible_to(existing, None, con)
                         or (existing.sha256, existing.size, existing.signature, existing.published_at) !=
                         (b.sha256, b.size, b.signature, b.published_at)):
            raise builds.BuildError("bad_target")
        latest_public = builds._latest(con, b.platform, "release")
        if latest_public and latest_public.tag != b.tag and latest_public.published_at >= b.published_at:
            raise builds.BuildError("bad_target")
        rows.append((existing, latest_public, builds.selected_id(con, b.platform, "release")))
    return tuple(rows)


async def download(gh, candidates, targets, stage: Path) -> None:
    for candidate, (existing, _, _) in zip(candidates, targets, strict=True):
        b = candidate.build
        directory = stage / b.platform
        directory.mkdir()
        if existing is None:
            package = directory / b.file
            if await gh.download(candidate.plan.url, package) != (b.size, b.sha256):
                raise builds.BuildError("invalid_artifact_signature")
            if b.signature:
                package.with_name(f"{b.file}.sig").write_text(b.signature, encoding="utf-8")
        if b.platform == "macos":
            asset = installer(candidate)
            size, digest = await gh.download(asset["url"], directory / macos_installer.NAME)
            if (size, f"sha256:{digest}") != (asset["size"], asset["digest"]):
                raise builds.BuildError("invalid_artifact_signature")


def _check_file(path, b):
    with path.open("rb") as stream:
        if (path.stat().st_size != b.size or hashlib.file_digest(stream, "sha256").hexdigest() != b.sha256
                or (b.signature and path.with_name(path.name + ".sig").read_text("utf-8").strip() != b.signature)):
            raise builds.BuildError("invalid_artifact_signature")


def publish(con, data_dir: Path, candidates, targets, stage: Path, who: str):
    results = []
    with tx(con):
        if destinations(con, candidates) != targets:
            raise builds.BuildError("bad_target")
        for candidate, (existing, _, _) in zip(candidates, targets, strict=True):
            b = candidate.build
            package = builds.file_path(data_dir, existing) if existing else stage / b.platform / b.file
            _check_file(package, b)
            if b.platform == "macos":
                asset = installer(candidate)
                with (stage / b.platform / macos_installer.NAME).open("rb") as stream:
                    if f"sha256:{hashlib.file_digest(stream, 'sha256').hexdigest()}" != asset["digest"]:
                        raise builds.BuildError("invalid_artifact_signature")
            previous = con.execute("SELECT sha256, size, published_at FROM update_artifacts WHERE tag=?", (b.tag,)).fetchone()
            if previous is not None and tuple(previous) != (b.sha256, b.size, b.published_at):
                raise builds.BuildError("invalid_artifact_signature")
        for candidate, (existing, _, pinned_id) in zip(candidates, targets, strict=True):
            b = candidate.build
            con.execute("INSERT INTO update_artifacts (tag, sha256, size, published_at, envelope) VALUES (?, ?, ?, ?, ?) "
                        "ON CONFLICT(tag) DO UPDATE SET envelope=excluded.envelope",
                        (b.tag, b.sha256, b.size, b.published_at, candidate.envelope))
            directory = builds.build_dir(data_dir, "release", b.platform, b.tag)
            source = stage / b.platform
            if existing is None:
                directory.mkdir(parents=True, exist_ok=True)
                (source / b.file).replace(directory / b.file)
                if b.signature:
                    name = b.file + ".sig"
                    (source / name).replace(directory / name)
                path = (directory / b.file).relative_to(builds.root(data_dir)).as_posix()
                con.execute("INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, "
                            "sha256, published_at, published_by) VALUES (?, 'release', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            (b.platform, b.tag, b.version, b.build, json.dumps(b.notes, ensure_ascii=False), b.signature,
                             path, b.size, b.sha256, b.published_at, who))
                audit(con, who, "publish_build", b.tag, channel="release", version=b.version, via="bot", bulk=True)
            row = builds.pinned(con, b.platform, "release", b.tag)
            assert row is not None
            if b.platform == "macos":
                asset = installer(candidate)
                macos_installer.record_pin(con, candidate.release, b.tag, b.sha256, b.size)
                pin = macos_installer.authorized_pin(con, row)
                if pin is None or (pin["asset_id"], pin["size"], f"sha256:{pin['sha256']}") != (
                        asset["id"], asset["size"], asset["digest"]):
                    raise builds.BuildError("invalid_artifact_signature")
                macos_installer.store_download(directory, row, source / macos_installer.NAME, asset)
            if pinned_id is not None and pinned_id != row.id:
                builds.select_build(con, row.id, True)
                audit(con, who, "select_build", row.tag, channel="release", via="bot", bulk=True)
            results.append((row, existing is None))
    return results
