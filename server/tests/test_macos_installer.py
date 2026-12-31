"""Synthetic public macOS manual installer, no network/real build data."""
import hashlib
from asyncio import run

import pytest
from fastapi.testclient import TestClient

from sonar import builds, macos_installer
from sonar.admin.auth import AdminAuth
from sonar.config import Settings
from sonar.web import create_app

TAG = "macos-v1.2.0+72"
UPDATER = b"synthetic-updater" * 10
DMG = b"synthetic-manual-image" * 12
SIG = b"synthetic-signature"
NOTES = {"ru": "Новое", "en": "New"}
URL = "/downloads/release/Sonar.dmg"


def asset(name, number, data):
    return {"name": name, "id": number, "url": f"{builds.API}/releases/assets/{number}",
            "state": "uploaded", "size": len(data), "digest": "sha256:" + hashlib.sha256(data).hexdigest()}


class FakeMac(builds.GitHub):
    def __init__(self):
        super().__init__(None)
        self.release_data = {"tag_name": TAG, "draft": False, "prerelease": True,
                             "assets": [asset(builds.FILES["macos"], 1, UPDATER),
                                        asset(builds.FILES["macos"] + ".sig", 2, SIG),
                                        asset("Sonar.dmg", 3, DMG)]}
        self.calls = []
        self.release_calls = 0
        self.after_dmg = None

    async def release(self, tag):
        assert tag == TAG
        self.release_calls += 1
        return self.release_data

    async def download(self, url, dest, limit=builds.MAX_BYTES):
        number = int(url.rsplit("/", 1)[-1])
        self.calls.append(number)
        data = {1: UPDATER, 2: SIG, 3: DMG}[number]
        assert len(data) <= limit
        dest.write_bytes(data)
        if number == 3 and self.after_dmg:
            self.after_dmg()
        return len(data), hashlib.sha256(data).hexdigest()


@pytest.fixture
def setup(con, tmp_path, monkeypatch):
    monkeypatch.setattr(builds.update_keys, "artifact_keys", lambda: {})
    gh = FakeMac()
    AdminAuth(con).ensure_factory()
    app = create_app(con, Settings(data_dir=tmp_path))
    app.state.github = gh
    client = TestClient(app, base_url="http://testserver")
    return gh, client


def publish(con, tmp_path, gh, channel="release", **kwargs):
    return run(builds.publish(con, tmp_path, gh, TAG, channel, NOTES, "owner", **kwargs))


def test_backfill_head_get_and_site_only_verified_public_installer(con, tmp_path, setup):
    gh, client = setup
    assert client.get(URL).status_code == 404 and gh.calls == []
    b = publish(con, tmp_path, gh, "beta")
    assert client.head(URL).status_code == 404 and gh.calls == [1, 2]
    b = builds.promote(con, tmp_path, b.id, "owner", "release")
    assert builds.public_macos_installer(con, tmp_path) is None
    assert client.get("/api/builds/site").json()["macos"] == []
    response = client.head(URL)
    assert response.status_code == 200 and response.content == b""
    assert int(response.headers["content-length"]) == len(DMG)
    assert response.headers["cache-control"] == "no-store"
    assert client.get(URL).content == DMG and gh.calls == [1, 2, 3]
    assert builds.public_macos_installer(con, tmp_path) == b
    item = client.get("/api/builds/site").json()["macos"][0]
    assert item["url"].endswith(URL) and item["size"] == len(DMG) and item["tag"] == TAG
    assert builds.file_path(tmp_path, b).read_bytes() == UPDATER
    assert client.get(f"/downloads/release/{builds.FILES['macos']}").content == UPDATER
    assert client.get("/downloads/beta/Sonar.dmg").status_code == 404
    assert client.get(f"/downloads/release/{TAG}/Sonar.dmg").status_code == 404


@pytest.mark.parametrize("audience", ['["u_test"]', '{"ids":[],"percent":20}', '{"ids":[],"deep":true}', "not-json"])
def test_any_private_or_malformed_audience_denied_even_with_cache(con, tmp_path, setup, audience):
    gh, client = setup
    b = publish(con, tmp_path, gh)
    assert client.get(URL).status_code == 200
    con.execute("UPDATE builds SET audience_json=? WHERE id=?", (audience, b.id))
    assert client.get(URL, headers={"X-Sonar-Channel": "dev"}).status_code == 404
    assert client.get("/api/builds/site").json()["macos"] == []
    assert gh.calls.count(3) == 1


def test_paused_revoked_removed_and_mid_download_change(con, tmp_path, setup):
    gh, client = setup
    b = publish(con, tmp_path, gh)
    gh.after_dmg = lambda: builds.set_revoked(con, b.id, True)
    assert client.get(URL).status_code == 404
    assert not (builds.build_dir(tmp_path, "release", "macos", TAG) / macos_installer.MARKER).exists()
    builds.set_revoked(con, b.id, False)
    gh.after_dmg = None
    assert client.get(URL).status_code == 200
    con.execute("INSERT INTO build_pauses(build_id,paused_at,paused_by,reason_json) VALUES (?,1,'test','{}')", (b.id,))
    assert client.get(URL).status_code == 404
    con.execute("DELETE FROM build_pauses WHERE build_id=?", (b.id,))
    builds.remove(con, tmp_path, b.id)
    assert client.get(URL).status_code == 404


@pytest.mark.parametrize("kind", ["digest", "url", "duplicate", "updater", "missing", "oversize", "draft"])
def test_bad_official_asset_never_cached(con, tmp_path, setup, kind):
    gh, client = setup
    publish(con, tmp_path, gh)
    assets = gh.release_data["assets"]
    if kind == "digest":
        assets[2]["digest"] = "sha256:" + "0" * 64
    elif kind == "url":
        assets[2]["url"] = "https://api.github.com/repos/other/repo/releases/assets/3"
    elif kind == "duplicate":
        assets.append(dict(assets[2]))
    elif kind == "updater":
        assets[0]["digest"] = "sha256:" + "0" * 64
    elif kind == "missing":
        assets.pop()
    elif kind == "oversize":
        assets[2]["size"] = builds.MAX_BYTES + 1
    elif kind == "draft":
        gh.release_data["draft"] = True
    assert client.get(URL).status_code == 503
    assert builds.public_macos_installer(con, tmp_path) is None
    assert gh.calls.count(3) == 0


def test_damaged_cache_is_reverified_not_served(con, tmp_path, setup):
    gh, client = setup
    publish(con, tmp_path, gh)
    assert client.get(URL).content == DMG
    item = macos_installer.cached(con, tmp_path)
    assert item is not None
    item.path.write_bytes(b"bad")
    assert macos_installer.cached(con, tmp_path) is None
    assert client.get(URL).content == DMG and gh.calls.count(3) == 2


def test_publication_pin_is_immutable_and_missing_pin_fails_closed(con, tmp_path, setup):
    gh, client = setup
    b = publish(con, tmp_path, gh)
    original = macos_installer.authorized_pin(con, b)
    assert original is not None
    gh.release_data["assets"][2] = asset("Sonar.dmg", 33, b"replacement")
    again = publish(con, tmp_path, gh)
    assert macos_installer.authorized_pin(con, again) == original
    assert client.get(URL).status_code == 503 and gh.calls.count(3) == 0
    con.execute("DELETE FROM kv WHERE key=?", (macos_installer._pin_key(TAG),))
    assert client.get(URL).status_code == 404


def test_site_background_singleflight_negative_cooldown_then_warm(con, tmp_path, setup):
    gh, client = setup
    publish(con, tmp_path, gh)
    original = gh.release_data["assets"][2]
    gh.release_data["assets"][2] = asset("Sonar.dmg", 33, b"replacement")
    assert client.get("/api/builds/site").json()["macos"] == []
    assert gh.release_calls == 2  # one publish, one bounded warm
    assert client.get("/api/builds/site").json()["macos"] == []
    assert client.head(URL).status_code == 503 and gh.release_calls == 2
    gh.release_data["assets"][2] = original
    client.app.state.macos_installer_failure = ((TAG, "unused"), 0)
    assert client.get("/api/builds/site").json()["macos"] == []
    assert client.get("/api/builds/site").json()["macos"][0]["url"].endswith(URL)
    assert gh.release_calls == 3 and gh.calls.count(3) == 1


def test_already_public_71_exact_legacy_pin_only(con, tmp_path, setup):
    from dataclasses import replace
    gh, _ = setup
    b = publish(con, tmp_path, gh)
    old = replace(b, tag=macos_installer.LEGACY_TAG,
                  sha256=macos_installer.LEGACY_PIN["updater_sha256"],
                  size=macos_installer.LEGACY_PIN["updater_size"])
    assert macos_installer.authorized_pin(con, old) == macos_installer.LEGACY_PIN
    assert macos_installer.authorized_pin(con, replace(old, sha256="0" * 64)) is None


def test_absolute_timeout_sets_keyed_negative_cooldown(con, tmp_path, setup, monkeypatch):
    import asyncio
    from sonar.api import updates
    gh, client = setup
    publish(con, tmp_path, gh)
    original = gh.download
    attempts = 0

    async def slow(url, dest, limit=builds.MAX_BYTES):
        nonlocal attempts
        if url.endswith("/3"):
            attempts += 1
            await asyncio.sleep(.2)
        return await original(url, dest, limit)

    monkeypatch.setattr(gh, "download", slow)
    monkeypatch.setattr(updates, "MAC_INSTALLER_TIMEOUT_S", .01)
    assert client.head(URL).status_code == 503
    assert attempts == 1
    assert client.get(URL).status_code == 503
    assert client.get("/api/builds/site").json()["macos"] == []
    assert attempts == 1   # neither anonymous retry nor site warm refetches
    monkeypatch.setattr(gh, "download", original)
    monkeypatch.setattr(updates, "MAC_INSTALLER_TIMEOUT_S", 90)
    client.app.state.macos_installer_failure = ((TAG, "unused"), 0)
    assert client.get(URL).content == DMG and gh.calls.count(3) == 1
