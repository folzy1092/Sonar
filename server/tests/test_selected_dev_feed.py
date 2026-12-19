"""Личный выбор — конкретный тег владельца, а не последний артефакт или бета."""
import pytest

from sonar import builds, update_keys, update_signing
from sonar.api.updates import _update_scope
from sonar.db import now_ms
from test_build_channels import login
from test_builds import APK, EXE, IPA, client, gh, pub
from test_signed_updates_api import signed_releases


def owner(con, client):
    h = login(con, "owner1", "t1")
    con.execute("UPDATE users SET tg_id=33 WHERE login='owner1'")
    client.app.state.settings.owner_tg_id = 33
    return h


@pytest.mark.parametrize("p,tag,installed,file", [
    ("ios", "ios-build-751", "730", IPA),
    ("android", "android-build-12", "10", APK),
    ("windows", "windows-v0.1.12", "0.1.10", EXE),
])
def test_owner_only_signed_selected_artifact(client, con, tmp_path, gh, signed_releases, p, tag, installed, file):
    add, ci_keys, server_keys = signed_releases
    add(tag, now_ms() - 3000, file=file, platform=p)
    b = pub(con, tmp_path, gh, tag, "dev")
    url = f"/api/updates/selected/{p}/dev.json?installed={installed}"
    headers = owner(con, client)
    tester = login(con, "tester1", "t2", beta=1)
    dev = login(con, "dev1", "t3", dev=1)
    assert client.get(url, headers=headers).status_code == 204   # ничего не выбрано
    builds.select_build(con, b.id, True)
    for h in ({}, tester, dev):
        assert client.get(url, headers=h).status_code == 403
    reply = client.get(url, headers=headers)
    assert reply.status_code == 200 and reply.headers['cache-control'] == 'private, no-store'
    body = reply.json()
    artifact, decision = update_signing.verify_manifest(
        {k: body[k] for k in ("artifact", "decision")}, ci_keys, server_keys, now_ms=now_ms(),
        expected_platform=p, expected_channel="dev", expected_audience=_update_scope(p, "dev", "u_owner1", installed),
        download_origin=client.app.state.settings.site_url)
    assert decision["mode"] == "pinned" and artifact["id"] == tag
    download = decision["url"].removeprefix(client.app.state.settings.site_url)
    assert client.get(download).content == file   # владелец, даже без произвольного dev-флага
    builds.select_build(con, b.id, False)
    assert client.get(download).status_code == 404 and client.get(url, headers=headers).status_code == 204
    builds.select_build(con, b.id, True)
    client.app.state.settings.owner_tg_id = None
    assert client.get(download).status_code == 404
    assert client.get(url, headers=headers).status_code == 403
    client.app.state.settings.owner_tg_id = 33
    con.execute("UPDATE builds SET published_by='ci' WHERE id=?", (b.id,))
    assert client.get(url, headers=headers).status_code == 204
    builds.set_revoked(con, b.id, True)
    assert client.get(url, headers=headers).status_code == 204 and client.get(download).status_code == 404


def test_selected_never_falls_back_to_untrusted_or_unselected(client, con, tmp_path, gh, monkeypatch):
    headers = owner(con, client)
    b = pub(con, tmp_path, gh, "ios-build-751", "dev")
    builds.select_build(con, b.id, True)
    url = "/api/updates/selected/ios/dev.json?installed=700"
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {})
    assert client.get(url, headers=headers).status_code == 503
    assert gh.feed_calls == 0


def test_selected_without_registered_attestation_reports_unavailable(client, con, tmp_path, gh, signed_releases):
    add, _, _ = signed_releases
    add("ios-build-751", 3000, file=IPA, platform="ios")
    b = pub(con, tmp_path, gh, "ios-build-751", "dev")
    builds.select_build(con, b.id, True)
    con.execute("DELETE FROM update_artifacts WHERE tag=?", (b.tag,))
    url = "/api/updates/selected/ios/dev.json?installed=700"
    assert client.get(url, headers=owner(con, client)).status_code == 503
