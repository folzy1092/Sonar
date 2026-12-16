import hashlib

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from sonar import builds, update_keys, update_signing
from sonar.api.updates import _update_scope
from sonar.db import now_ms

from test_builds import EXE, NOTES, TAGS, beta_headers, client, gh, pub


@pytest.fixture
def signed_releases(gh, monkeypatch):
    ci, server = Ed25519PrivateKey.generate(), Ed25519PrivateKey.generate()
    ci_public, server_public = ci.public_key(), server.public_key()
    ci_keys = {update_signing.key_id(ci_public): ci_public}
    server_keys = {update_signing.key_id(server_public): server_public}
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: ci_keys)
    monkeypatch.setattr(update_keys, "decision_key", lambda: server)
    envelopes = {}
    download = gh.download

    def add(tag, at, file=EXE):
        url = f"https://api.github.com/a/{tag}/artifact"
        gh.by_tag[tag]["assets"].append({"name": builds.ARTIFACT_SIGNATURE, "url": url})
        envelopes[url] = update_signing.sign_artifact(
            {"platform": "windows", "id": tag, "published_at": at,
             "size": len(file), "sha256": hashlib.sha256(file).hexdigest()}, ci
        ).encode()

    async def download_asset(url, dest, limit=builds.MAX_BYTES):
        if url in envelopes:
            data = envelopes[url]
            assert len(data) <= limit
            dest.write_bytes(data)
            return len(data), hashlib.sha256(data).hexdigest()
        return await download(url, dest, limit)

    monkeypatch.setattr(gh, "download", download_asset)
    return add, ci_keys, server_keys


def test_pinned_rollback_and_repeated_checks(client, con, tmp_path, gh, signed_releases):
    add, ci, server = signed_releases
    add(TAGS[0], 1000)
    add(TAGS[1], 2000)
    older = pub(con, tmp_path, gh, TAGS[0])
    pub(con, tmp_path, gh, TAGS[1])
    installed = "0.1.9"
    url = f"/api/updates/signed/windows/release.json?installed={installed}"

    def manifest():
        response = client.get(url)
        assert response.status_code == 200 and response.headers["cache-control"] == "private, no-store"
        body = response.json()
        assert body["signature"].startswith("SIGNATURE-")
        return update_signing.verify_manifest(
            {name: body[name] for name in ("artifact", "decision")}, ci, server, now_ms=now_ms(),
            expected_platform="windows", expected_channel="release",
            expected_audience=_update_scope("windows", "release", None, installed),
            download_origin="https://try-sonar.ru",
        )

    artifact, decision = manifest()
    assert artifact["id"] == TAGS[1] and artifact["published_at"] == 2000
    assert manifest()[1]["revision"] == decision["revision"]
    builds.select_build(con, older.id, True)
    artifact, rollback = manifest()
    assert artifact["id"] == TAGS[0] and rollback["mode"] == "pinned"
    assert rollback["revision"] > decision["revision"]
    assert client.get(url.replace(installed, older.version)).status_code == 204
    assert client.get("/api/updates/windows/release.json").json()["version"] == older.version


def test_signed_feed_respects_account_and_channel(client, con, tmp_path, gh, signed_releases):
    add, _, server = signed_releases
    add(TAGS[0], 1000)
    add(TAGS[1], 2000)
    pub(con, tmp_path, gh, TAGS[0])
    pub(con, tmp_path, gh, TAGS[1], "dev")
    installed = "0.1.0"
    url = f"/api/updates/signed/windows/dev.json?installed={installed}"
    guest = update_signing.verify_decision(client.get(url).json()["decision"], server, now_ms=now_ms())
    assert guest["artifact_id"] == TAGS[0]
    headers = beta_headers(con)
    member = update_signing.verify_decision(client.get(url, headers=headers).json()["decision"], server, now_ms=now_ms())
    assert member["artifact_id"] == TAGS[1]
    assert member["audience"] == _update_scope("windows", "dev", "u_folzy", installed)
    assert member["audience"] != guest["audience"]
    assert member["url"].startswith(f"https://try-sonar.ru/downloads/dev/{TAGS[1]}/")


def test_failed_signature_preserves_previously_published_file(con, tmp_path, gh, signed_releases):
    add, _, _ = signed_releases
    add(TAGS[0], 1000)
    b = pub(con, tmp_path, gh, TAGS[0])
    add(TAGS[0], 1000, file=b"tampered")
    with pytest.raises(builds.BuildError, match="invalid_artifact_signature"):
        pub(con, tmp_path, gh, TAGS[0], notes={**NOTES, "ru": "Ошибка"})
    assert builds.file_path(tmp_path, b).read_bytes() == EXE
    assert builds.get(con, b.id).notes == b.notes


def test_feed_does_not_offer_unsigned_release(client, con, tmp_path, gh, signed_releases):
    pub(con, tmp_path, gh, TAGS[0])
    assert client.get("/api/updates/signed/windows/release.json?installed=0.1.0").status_code == 204
    assert client.get("/api/updates/windows/release.json").status_code == 200
