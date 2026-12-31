import hashlib
import logging

import pytest
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from sonar import builds, update_keys, update_signing
from sonar.api.updates import _update_scope
from sonar.db import now_ms

from test_builds import EXE, IPA, NOTES, TAGS, beta_headers, client, gh, pub


def known_build(con, platform, tag, published_at, version, build=None):
    """Сборка, выпущенная до подписи: есть в `builds` (в dev — чтобы не стать текущей в release), записи в `update_artifacts` нет."""
    con.execute(
        "INSERT INTO builds (platform, channel, tag, version, build, notes_json, signature, file, size, sha256, "
        "published_at, published_by, audience_json, minimum) VALUES (?, 'dev', ?, ?, ?, '{}', NULL, 'old', 1, 'x', ?, "
        "'folzy', NULL, NULL)", (platform, tag, version, build, published_at))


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

    def add(tag, at, file=EXE, platform="windows", signer=ci, raw=None):
        url = f"https://api.github.com/a/{tag}/artifact"
        gh.by_tag[tag]["assets"].append({"name": builds.ARTIFACT_SIGNATURE, "url": url})
        envelopes[url] = raw if raw is not None else update_signing.sign_artifact(
            {"platform": platform, "id": tag, "published_at": at,
             "size": len(file), "sha256": hashlib.sha256(file).hexdigest()}, signer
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
    known_build(con, "windows", f"windows-v{installed}", 500, installed)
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
    known_build(con, "windows", f"windows-v{installed}", 500, installed)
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


WINDOWS_CASES = ("windows", TAGS[1], 2000, "/api/updates/signed/windows/release.json?installed=",
                 lambda con, n, at: known_build(con, "windows", f"windows-v{n}", at, n))
IOS_CASES = ("ios", TAGS[4], 2000, "/api/updates/signed/ios/release.json?installed=",
             lambda con, n, at: known_build(con, "ios", f"ios-build-{n}", at, "0.2.0", int(n)))


@pytest.mark.parametrize("platform, tag, at, url, known, newer, unknown, older", [
    (*WINDOWS_CASES, "0.1.12", "0.1.5", "0.1.9"),
    (*IOS_CASES, "752", "700", "750"),
])
def test_normal_decision_never_rolls_back(client, con, tmp_path, gh, signed_releases,
                                          platform, tag, at, url, known, newer, unknown, older):
    add, _, server = signed_releases
    file = EXE if platform == "windows" else IPA
    add(tag, at, file=file, platform=platform)
    pub(con, tmp_path, gh, tag)
    known(con, newer, at + 1000)
    known(con, older, at - 1000)

    assert client.get(url + newer).status_code == 204       # установленная новее текущей подписанной
    assert client.get(url + unknown).status_code == 204     # серверу неизвестна
    response = client.get(url + older)                      # установленная старше — как раньше
    assert response.status_code == 200
    decision = update_signing.verify_decision(response.json()["decision"], server, now_ms=now_ms())
    assert decision["artifact_id"] == tag and decision["mode"] == "normal"


def test_import_with_untrusted_key_skips_signed_record(con, tmp_path, gh, signed_releases, caplog):
    add, _, _ = signed_releases
    add(TAGS[0], 1000, signer=Ed25519PrivateKey.generate())
    with caplog.at_level(logging.WARNING, logger="sonar.builds"):
        b = pub(con, tmp_path, gh, TAGS[0])
    assert builds.file_path(tmp_path, b).read_bytes() == EXE
    assert con.execute("SELECT COUNT(*) FROM update_artifacts WHERE tag = ?", (TAGS[0],)).fetchone()[0] == 0
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING and r.name == "sonar.builds"]
    assert len(warnings) == 1 and "eyJ" not in warnings[0].getMessage()


def test_import_with_bad_signature_from_trusted_key_is_rejected(con, tmp_path, gh, signed_releases):
    add, _, _ = signed_releases
    add(TAGS[0], 1000, file=b"other")                       # sha и size не совпадают с файлом
    with pytest.raises(builds.BuildError, match="invalid_artifact_signature"):
        pub(con, tmp_path, gh, TAGS[0])
    add(TAGS[1], 1000, raw=b"not-a-jws")
    with pytest.raises(builds.BuildError, match="invalid_artifact_signature"):
        pub(con, tmp_path, gh, TAGS[1])
    assert con.execute("SELECT COUNT(*) FROM update_artifacts").fetchone()[0] == 0


def test_cached_signed_reply_checks_both_signatures_and_exact_expiration(client, con, tmp_path, gh, signed_releases):
    add, ci, server = signed_releases
    add(TAGS[0], 1000)
    pub(con, tmp_path, gh, TAGS[0])
    installed = "0.1.9"
    known_build(con, "windows", f"windows-v{installed}", 500, installed)
    response = client.get(f"/api/updates/signed/windows/release.json?installed={installed}")
    assert response.status_code == 200
    body = response.json()
    cached = {name: body[name] for name in ("artifact", "decision")}

    def verify(manifest, at):
        return update_signing.verify_manifest(
            manifest, ci, server, now_ms=at, expected_platform="windows", expected_channel="release",
            expected_audience=_update_scope("windows", "release", None, installed),
            download_origin="https://try-sonar.ru",
        )

    expires = verify(cached, now_ms())[1]["expires_at"]
    assert verify(cached, expires - 1)[0]["id"] == TAGS[0]
    for field in cached:
        content, signature = cached[field].rsplit(".", 1)
        changed = ("B" if signature[0] == "A" else "A") + signature[1:]
        with pytest.raises(update_signing.SigningError, match="Неверная подпись"):
            verify({**cached, field: content + "." + changed}, expires - 1)
    for at in (expires, expires + 1):
        with pytest.raises(update_signing.SigningError, match="истёк"):
            verify(cached, at)


def mac_release(gh, tag):
    name = builds.FILES["macos"]
    base = f"https://api.github.com/a/{tag}"
    gh.by_tag[tag] = {"tag_name": tag, "assets": [
        {"name": name, "url": f"{base}/app", "size": len(EXE)},
        {"name": f"{name}.sig", "url": f"{base}/sig", "size": 10},
        {"name": "Sonar.dmg", "url": f"{base}/dmg", "size": 111},
    ]}
    return gh.by_tag[tag]


def test_macos_universal_update_and_history_are_separate(client, con, tmp_path, gh, signed_releases):
    from sonar.installed_build_access import identity

    add, ci, server = signed_releases
    tag = "macos-v1.2.0+42"
    mac_release(gh, tag)
    add(tag, 2000, platform="macos")
    published = pub(con, tmp_path, gh, tag)
    assert (published.platform, published.display_version, published.display_build) == ("macos", "1.2.0", 42)
    assert identity("macos", "42", tag) == (42, tag)
    assert identity("windows", "42", tag) is None
    assert identity("macos", "41", tag) is None
    assert identity("macos", "42", "windows-v1.2.0+42") is None
    installed = "1.2.0+41"
    known_build(con, "macos", f"macos-v{installed}", 1000, installed, 41)
    url = "/api/updates/signed/macos/release.json"
    r = client.get(url, params={"installed": installed})
    assert r.status_code == 200
    body = r.json()
    artifact, decision = update_signing.verify_manifest(
        {name: body[name] for name in ("artifact", "decision")}, ci, server, now_ms=now_ms(),
        expected_platform="macos", expected_channel="release",
        expected_audience=_update_scope("macos", "release", None, installed), download_origin="https://try-sonar.ru")
    assert artifact["id"] == tag
    assert body["signature"].startswith("SIGNATURE-")
    assert decision["url"].endswith(f"/{tag}/Sonar.app.tar.gz")
    assert client.get(decision["url"]).content == EXE
    assert client.get(decision["url"].replace("Sonar.app.tar.gz", "Sonar-setup.exe")).status_code == 404
    assert client.get(url, params={"installed": published.version}).status_code == 204
    assert client.get(url, params={"installed": "garbage"}).status_code == 400
    platforms = client.get("/api/updates/macos/release.json").json()["platforms"]
    assert set(platforms) == {"darwin-aarch64", "darwin-x86_64"}
    assert all(item == {"signature": body["signature"], "url": decision["url"]} for item in platforms.values())
    items = client.get("/api/updates/macos/history", params={"since": installed}).json()["items"]
    assert [(r["version"], r["build"]) for r in items] == [("1.2.0+42", 42)]
    assert client.get("/api/updates/windows/history").json()["items"] == []
    site_builds = client.get("/api/builds/site")
    assert site_builds.status_code == 200
    assert site_builds.json()["macos"] == []  # signed updater is not a verified public installer
    assert "Sonar.app.tar.gz" not in site_builds.text
    assert "/downloads/release/Sonar.dmg" not in site_builds.text


def test_macos_needs_exact_tauri_asset_and_signatures(con, tmp_path, gh, signed_releases):
    tag = "macos-v1.2.0+42"
    release = mac_release(gh, tag)
    assert builds.plan(release).url.endswith("/app")
    with pytest.raises(builds.BuildError, match="invalid_artifact_signature"):
        pub(con, tmp_path, gh, tag)
    release["assets"].pop(1)
    with pytest.raises(builds.BuildError, match="no_assets"):
        builds.plan(release)
    assert not builds.inbox_eligible(release, tag)
