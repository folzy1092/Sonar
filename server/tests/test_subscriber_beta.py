"""Две беты: попадание в именной тест не равно подписке, открытие подписчикам — отдельное действие."""
import pytest

from sonar import builds, subs, subscriber_beta, update_signing, update_keys
from sonar.api.updates import _update_scope
from sonar.db import now_ms
from test_build_channels import login
from test_builds import IPA, client, gh, pub, ios_release
from test_signed_updates_api import known_build, signed_releases


def approve(con, b):
    return subscriber_beta.publish_subscriber_beta(con, b.id, "owner1", expected_tag=b.tag, expected_sha256=b.sha256)


def test_separate_feeds_confirmed_file_only(client, con, tmp_path, gh, signed_releases, monkeypatch):
    tester = login(con, "one", "t1", beta=1)
    subscriber = login(con, "sub", "s1")
    uid = "u_sub"
    end = now_ms() + 30_000
    sid = subs.grant(con, uid, "ping", 1, now=now_ms()-100)
    con.execute("UPDATE subscriptions SET ends_at=? WHERE id=?", (end, sid))
    add, ci_keys, server_keys = signed_releases
    tag = "ios-build-751"
    gh.by_tag["ios-build-800"] = ios_release("ios-build-800")
    add(tag, now_ms()-1000, file=IPA, platform="ios")
    add("ios-build-800", now_ms(), file=IPA, platform="ios")
    b = pub(con, tmp_path, gh, tag, "beta")
    b = builds.configure(con, b.id, ["u_one"], None)
    other_tester = login(con, "two", "t2", beta=1)
    newer = pub(con, tmp_path, gh, "ios-build-800", "beta")
    known_build(con, "ios", "ios-build-600", now_ms()-2000, "0.1.0", 600)
    url = "/api/updates/reviewed/ios/beta.json?installed=600"
    before = "/api/updates/signed/ios/beta.json?installed=600"
    cap = "/api/updates/capabilities"
    assert client.get(cap).json() == {"reviewed_beta": False}
    assert client.get(cap, headers=subscriber).json() == {"reviewed_beta": True}
    assert client.get(url, headers=tester).status_code == 403
    assert client.get(url, headers=subscriber).status_code == 204
    assert client.get(before, headers=subscriber).status_code == 204
    assert client.get(before, headers=tester).status_code == 200
    assert client.get("/api/builds/site").json()["ios"] == []
    approve(con, b)
    approve(con, b)  # тот же акт, без повторного выпуска/уведомления
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='publish_subscriber_beta'").fetchone()[0] == 1
    assert client.get("/api/builds/site").json()["ios"] == [] and builds.current(con, "ios", "release") is None
    reply = client.get(url, headers=subscriber)
    assert reply.status_code == 200 and reply.headers['cache-control'] == 'private, no-store'
    body = reply.json()
    artifact, decision = update_signing.verify_manifest(
        {k: body[k] for k in ("artifact", "decision")}, ci_keys, server_keys, now_ms=now_ms(),
        expected_platform="ios", expected_channel="beta", expected_audience=_update_scope("ios", "beta", uid, "600"),
        download_origin=client.app.state.settings.site_url)
    assert artifact["id"] == b.tag != newer.tag and decision["expires_at"] == end
    assert client.get(before, headers=subscriber).status_code == 204
    download = decision["url"].removeprefix(client.app.state.settings.site_url)
    assert client.get(download).content == IPA
    fetch = f"/api/updates/access/ios/{b.build}"
    assert client.get(fetch, headers=subscriber).json()["valid_until_ms"] == end
    assert not client.get(fetch, headers=other_tester).json()["allowed"]  # роль без включения в этот тест

    assert not client.get(f"/api/updates/access/ios/{newer.build}", headers=subscriber).json()["allowed"]
    monkeypatch.setattr("sonar.api.updates.now_ms", lambda: end)
    assert client.get(cap, headers=subscriber).json() == {"reviewed_beta": False}
    assert client.get(url, headers=subscriber).status_code == 403
    assert client.get(download).status_code == 404
    assert not client.get(fetch, headers=subscriber).json()["allowed"]
    assert client.get(fetch, headers=tester).json()["allowed"]
    builds.promote(con, tmp_path, b.id, "owner1", "release")
    assert client.get(fetch, headers=subscriber).json()["reason"] == "public"


def test_reviewer_matches_identity_and_current_state(client, con, tmp_path, gh):
    b = pub(con, tmp_path, gh, "ios-build-751", "beta")
    with pytest.raises(builds.BuildError, match="bad_target"):
        subscriber_beta.publish_subscriber_beta(con, b.id, "owner1", expected_tag=b.tag, expected_sha256="0"*64)
    con.execute("INSERT INTO build_pauses(build_id,paused_at,paused_by,reason_json) VALUES(?,?,?,?)",
                (b.id, now_ms(), "owner", "{}"))
    with pytest.raises(builds.BuildError, match="paused"):
        approve(con, b)
    con.execute("DELETE FROM build_pauses")
    approve(con, b)
    assert subscriber_beta.newest(con, b.platform).tag == b.tag
    con.execute("UPDATE builds SET sha256=? WHERE id=?", ("0"*64, b.id))
    assert subscriber_beta.newest(con, b.platform) is None
    assert not subscriber_beta.is_published(con, builds.get(con,b.id))


def test_reviewed_start_requires_both_signatures(client, con, tmp_path, gh, monkeypatch):
    subscriber = login(con, "sub", "s1")
    subs.grant(con, "u_sub", "ping", 1)
    approve(con, pub(con, tmp_path, gh, "ios-build-751", "beta"))
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {})
    assert client.get("/api/updates/reviewed/ios/beta.json?installed=700", headers=subscriber).status_code == 503


def test_subscription_and_personal_test_invitation_are_independent_after_revocation(client, con, tmp_path, gh):
    both = login(con, "both", "bt", beta=1)
    subscriber = login(con, "paid", "pt")
    for uid in ("u_both", "u_paid"):
        subs.grant(con, uid, "ping", 1)
    b = builds.configure(con, pub(con, tmp_path, gh, "ios-build-751", "beta").id, ["u_both"], None)
    approve(con, b)
    path = "/api/updates/access/ios/751"
    for h in (both, subscriber):
        assert client.get(path, headers=h).json()["allowed"]
    subs.revoke(con, "u_both")
    subs.revoke(con, "u_paid")
    assert client.get(path, headers=both).json()["allowed"]  # отдельное, не купленное место тестера
    assert not client.get(path, headers=subscriber).json()["allowed"]
    con.execute("UPDATE users SET beta=0 WHERE id='u_both'")
    assert not client.get(path, headers=both).json()["allowed"]


def test_private_and_reviewed_same_file_share_monotone_wire_revision(client, con, tmp_path, gh, signed_releases):
    both = login(con, "both", "bt", beta=1)
    subs.grant(con, "u_both", "ping", 1)
    add, ci_keys, server_keys = signed_releases
    now = now_ms()
    add("ios-build-751", now-1000, file=IPA, platform="ios")
    b = builds.configure(con, pub(con, tmp_path, gh, "ios-build-751", "beta").id, ["u_both"], None)
    approve(con, b)
    known_build(con, "ios", "ios-build-600", now-2100, "0.1.0", 600)
    def read(prefix):
        r = client.get(f"/api/updates/{prefix}/ios/beta.json?installed=600", headers=both)
        assert r.status_code == 200
        data = r.json()
        _, verdict = update_signing.verify_manifest(
            {k: data[k] for k in ("artifact", "decision")}, ci_keys, server_keys, now_ms=now_ms(),
            expected_platform="ios", expected_channel="beta", expected_audience=_update_scope("ios", "beta", "u_both", "600"),
            download_origin=client.app.state.settings.site_url)
        return verdict["revision"]
    a, b_rev, a2 = read("signed"), read("reviewed"), read("signed")
    assert a < b_rev < a2
    assert read("signed") == a2
