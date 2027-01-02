"""Public, manual macOS installer; never the signed updater archive.

Only the current unrestricted server-published release may acquire/serve a
DMG. The existing updater signing and audience model is unchanged. The lazy
backfill is useful for builds published before installers were cached.
"""
from __future__ import annotations

import json
import os
import re
import sqlite3
from dataclasses import dataclass
from pathlib import Path
from tempfile import TemporaryDirectory

from . import builds
from .db import kv_get, kv_set

NAME = "Sonar.dmg"
MARKER = ".manual-installer.json"
DIGEST = re.compile(r"[0-9a-f]{64}\Z")
MAX_MARKER_BYTES = 2048

# Owner-authorized backfill of the already-public macOS 1.2.0 (71).
# This binds the independently verified immutable GitHub asset identity to
# the published updater hash, not to whichever DMG a mutable tag later has.
LEGACY_TAG = "macos-v1.2.0+71"
LEGACY_PIN = {
    "tag": LEGACY_TAG, "updater_sha256": "a185f5bf43290bfe92dd2d0b164d1ba5b4e18dfa9fc4702988b43265431db3df",
    "updater_size": 40175628, "asset_id": 980148052,
    "size": 43527629, "sha256": "418d6c24594a94f1e31b60d3d504f0840a11f0f85f440dc79251050d575c800d",
}


def _pin_key(tag: str) -> str:
    return f"macos_installer:{tag}"


def _valid_pin(raw: object, tag: str, updater_sha256: str, updater_size: int) -> bool:
    return (isinstance(raw, dict)
            and set(raw) == set(LEGACY_PIN)
            and raw.get("tag") == tag and raw.get("updater_sha256") == updater_sha256
            and type(raw.get("updater_size")) is int and raw.get("updater_size") == updater_size
            and type(raw.get("asset_id")) is int and raw["asset_id"] > 0
            and type(raw.get("size")) is int and 0 < raw["size"] <= builds.MAX_BYTES
            and isinstance(raw.get("sha256"), str) and DIGEST.fullmatch(raw["sha256"]) is not None)


def authorized_pin(con: sqlite3.Connection, b: builds.Build) -> dict | None:
    raw = kv_get(con, _pin_key(b.tag))
    try:
        pin = json.loads(raw) if raw is not None else (LEGACY_PIN if b.tag == LEGACY_TAG else None)
    except (ValueError, TypeError):
        return None
    if not _valid_pin(pin, b.tag, b.sha256, b.size):
        return None
    if b.tag == LEGACY_TAG and pin != LEGACY_PIN:
        return None
    return pin




@dataclass(frozen=True)
class Cached:
    build: builds.Build
    path: Path
    size: int
    digest: str


def public_release(con: sqlite3.Connection, data_dir: Path) -> builds.Build | None:
    """Anonymous, current, strictly unrestricted release only, including raw
    audience state so malformed audience JSON cannot be treated as public."""
    b = builds.current(con, "macos", "release", None)
    if (b is None or b.platform != "macos" or b.channel != "release" or b.revoked
            or b.removed or b.published_by == "ci" or not builds.visible_to(b, None)
            or builds.is_paused(con, b.id) or not DIGEST.fullmatch(b.sha256)
            or not 0 < b.size <= builds.MAX_BYTES or authorized_pin(con, b) is None):
        return None
    raw = con.execute("SELECT audience_json FROM builds WHERE id = ?", (b.id,)).fetchone()
    if raw is None or raw[0] is not None:
        return None
    try:
        path = builds.file_path(data_dir, b)
        if path.is_symlink() or not path.is_file() or path.stat().st_size != b.size:
            return None
    except (OSError, builds.BuildError):
        return None
    return b


def _binding(b: builds.Build) -> dict:
    return {"build_id": b.id, "tag": b.tag, "updater_sha256": b.sha256, "updater_size": b.size}


def _path(directory: Path, digest: str) -> Path:
    return directory / f"Sonar-{digest}.dmg"


def cached(con: sqlite3.Connection, data_dir: Path) -> Cached | None:
    b = public_release(con, data_dir)
    if b is None:
        return None
    directory = builds.build_dir(data_dir, b.channel, b.platform, b.tag)
    marker = directory / MARKER
    try:
        if marker.is_symlink() or not marker.is_file() or marker.stat().st_size > MAX_MARKER_BYTES:
            return None
        meta = json.loads(marker.read_text("utf-8"))
        if not isinstance(meta, dict) or any(meta.get(k) != v for k, v in _binding(b).items()):
            return None
        digest, size, asset_id = meta.get("sha256"), meta.get("size"), meta.get("asset_id")
        pin = authorized_pin(con, b)
        if pin is None or any(meta.get(k) != pin[k] for k in ("sha256", "size", "asset_id")):
            return None
        if (not isinstance(digest, str) or not DIGEST.fullmatch(digest)
                or type(size) is not int or not 0 < size <= builds.MAX_BYTES
                or type(asset_id) is not int or asset_id <= 0):
            return None
        path = _path(directory, digest)
        if path.is_symlink() or not path.is_file():
            return None
        stat = path.stat()
        if (stat.st_size != size or stat.st_mtime_ns != meta.get("mtime_ns")
                or stat.st_ino != meta.get("inode") or stat.st_ctime_ns != meta.get("ctime_ns")):
            return None
        return Cached(b, path, size, digest)
    except (OSError, ValueError, UnicodeError):
        return None


def _asset(release: dict, name: str) -> dict:
    rows = [a for a in release.get("assets", ()) if isinstance(a, dict) and a.get("name") == name]
    if len(rows) != 1:
        raise builds.BuildError("no_assets")
    a = rows[0]
    asset_id, size, digest = a.get("id"), a.get("size"), a.get("digest")
    if (type(asset_id) is not int or asset_id <= 0
            or a.get("url") != f"{builds.API}/releases/assets/{asset_id}"
            or a.get("state") != "uploaded"
            or type(size) is not int or not 0 < size <= builds.MAX_BYTES
            or not isinstance(digest, str) or not digest.startswith("sha256:")
            or not DIGEST.fullmatch(digest.removeprefix("sha256:"))):
        raise builds.BuildError("github")
    return a


def _official_asset(release: dict, tag: str, updater_sha256: str, updater_size: int) -> dict:
    # CI intentionally tags macOS as a GitHub prerelease; the server release
    # row, not GitHub's prerelease flag, controls public visibility.
    if not isinstance(release, dict) or release.get("draft") is not False or release.get("tag_name") != tag:
        raise builds.BuildError("bad_tag")
    updater = _asset(release, builds.FILES["macos"])
    if updater["size"] != updater_size or updater["digest"] != f"sha256:{updater_sha256}":
        raise builds.BuildError("invalid_artifact_signature")
    return _asset(release, NAME)


def record_pin(con: sqlite3.Connection, release: dict, tag: str, updater_sha256: str, updater_size: int) -> None:
    """Called inside normal successful updater import transaction, before
    owner promotion. Existing pins are immutable. Old/no-DMG releases keep
    their updater behavior but cannot advertise a manual installer."""
    try:
        asset = _official_asset(release, tag, updater_sha256, updater_size)
    except (builds.BuildError, TypeError, ValueError):
        return
    pin = {"tag": tag, "updater_sha256": updater_sha256, "updater_size": updater_size,
           "asset_id": asset["id"], "size": asset["size"], "sha256": asset["digest"].removeprefix("sha256:")}
    if tag == LEGACY_TAG and pin != LEGACY_PIN:
        return
    if kv_get(con, _pin_key(tag)) is None:
        kv_set(con, _pin_key(tag), json.dumps(pin, separators=(",", ":")))


def _same_public(con: sqlite3.Connection, data_dir: Path, b: builds.Build) -> bool:
    now = public_release(con, data_dir)
    return now is not None and _binding(now) == _binding(b)


async def ensure(con: sqlite3.Connection, data_dir: Path, gh: builds.GitHub) -> Cached | None:
    """Caller serializes concurrent cache fills. Never download for beta/dev,
    a restricted/revoked/paused/removed row, or an arbitrary request URL."""
    if existing := cached(con, data_dir):
        return existing
    b = public_release(con, data_dir)
    if b is None:
        return None
    release = await gh.release(b.tag)
    asset = _official_asset(release, b.tag, b.sha256, b.size)
    pin = authorized_pin(con, b)
    if pin is None or (asset["id"], asset["size"], asset["digest"]) != (pin["asset_id"], pin["size"], f"sha256:{pin['sha256']}"):
        raise builds.BuildError("invalid_artifact_signature")
    if not _same_public(con, data_dir, b):
        return None
    directory = builds.build_dir(data_dir, b.channel, b.platform, b.tag)
    # Stage beside the final directory. The downloaded file is not reachable
    # under the stable URL until verified bytes and the marker are committed.
    with TemporaryDirectory(prefix=".manual-installer-", dir=directory.parent) as temp:
        stage = Path(temp)
        part = stage / NAME
        size, digest = await gh.download(asset["url"], part, limit=builds.MAX_BYTES)
        if (size != asset["size"] or digest != asset["digest"].removeprefix("sha256:")
                or not part.is_file() or part.stat().st_size != size):
            raise builds.BuildError("invalid_artifact_signature")
        if not _same_public(con, data_dir, b) or authorized_pin(con, b) != pin:
            return None
        path = store_download(directory, b, part, asset)
        # Keep at most one installer per retained build directory. Never
        # traverse paths or touch unrelated updater files.
        for old in directory.glob("Sonar-*.dmg"):
            if old != path and DIGEST.fullmatch(old.name.removeprefix("Sonar-").removesuffix(".dmg")):
                old.unlink(missing_ok=True)
    return cached(con, data_dir)


def store_download(directory: Path, b: builds.Build, part: Path, asset: dict) -> Path:
    """Store a verified installer and bind its local file identity to the public updater."""
    digest = asset["digest"].removeprefix("sha256:")
    path = _path(directory, digest)
    os.replace(part, path)
    stat = path.stat()
    meta = {**_binding(b), "asset_id": asset["id"], "size": asset["size"], "sha256": digest,
            "mtime_ns": stat.st_mtime_ns, "ctime_ns": stat.st_ctime_ns, "inode": stat.st_ino}
    marker = part.with_name(MARKER)
    marker.write_text(json.dumps(meta, separators=(",", ":")), encoding="utf-8")
    os.replace(marker, directory / MARKER)
    return path
