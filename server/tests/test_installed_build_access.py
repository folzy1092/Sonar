"""Без сети: вход с приложением → повтор с той же сессией → изменение аудитории того же бинарника."""
import pytest

from sonar import builds, subs
from sonar.db import _migrate, now_ms
from test_build_channels import login
from test_builds import client, gh, pub, win_release  # noqa: F401


def get(client, platform="ios", number=751, who=None, tag=None):
    r = client.get(f"/api/updates/access/{platform}/{number}", headers=who or {}, params={"tag": tag} if tag else {})
    assert r.status_code == 200 and r.headers["cache-control"] == "private, no-store"
    return r.json()


def test_same_binary_requires_explicit_owner_choice_then_promotions(client, con, tmp_path, gh):
    tag = "ios-build-751"
    owner = login(con, "owner1", "o1")
    con.execute("UPDATE users SET tg_id=33 WHERE login='owner1'")
    client.app.state.settings.owner_tg_id = 33
    another_dev = login(con, "other", "o2", dev=1)
    tester = login(con, "test1", "t1", beta=1)
    ordinary = login(con, "free1", "f1")
    assert get(client, who=owner)["reason"] == "unpublished"
    b = pub(con, tmp_path, gh, tag, "dev")
    con.execute("UPDATE builds SET published_by='ci' WHERE id=?", (b.id,))
    assert not get(client, who=owner)["allowed"]
    con.execute("UPDATE builds SET published_by='owner1' WHERE id=?", (b.id,))
    assert get(client, who=owner)["channel"] == "dev"
    for h in (another_dev, ordinary, tester, None):
        assert not get(client, who=h)["allowed"]
    client.app.state.settings.owner_tg_id = None
    assert not get(client, who=owner)["allowed"]
    client.app.state.settings.owner_tg_id = 33
    beta = builds.promote(con, tmp_path, b.id, "owner1", "beta")
    assert get(client, who=tester)["channel"] == "beta"
    assert not get(client, who=ordinary)["allowed"]
    builds.promote(con, tmp_path, beta.id, "owner1", "release")
    for h in (ordinary, None, another_dev):
        v = get(client, who=h)
        assert v["allowed"] and v["reason"] == "public" and v["fallback_channel"] == "release"


def test_revalidates_current_role_and_expiring_paid_seat(client, con, tmp_path, gh, monkeypatch):
    tester = login(con, "test1", "t1", beta=1)
    buyer = login(con, "buyer1", "b1")
    b = pub(con, tmp_path, gh, "ios-build-751", "beta")
    from sonar import subscriber_beta
    end = now_ms() + 30_000
    subscriber = login(con, "listener", "s1")
    assert get(client, who=tester)["allowed"]  # заранее назначенный тестер, без покупки
    sid = subs.grant(con, "u_buyer1", "echo", 1, now=now_ms()-100)
    con.execute("UPDATE subscriptions SET ends_at=? WHERE id=?", (end, sid))
    con.execute("INSERT INTO sub_seats(owner_id,member_id,added_at) VALUES(?,?,?)",
                ("u_buyer1", "u_listener", now_ms()))
    assert not get(client, who=buyer)["allowed"]  # до проверки подписка не открывает тестовую сборку
    subscriber_beta.publish_subscriber_beta(con, b.id, "owner1", expected_tag=b.tag, expected_sha256=b.sha256)
    assert get(client, who=buyer)["valid_until_ms"] == end
    assert get(client, who=subscriber)["valid_until_ms"] == end
    monkeypatch.setattr("sonar.api.updates.now_ms", lambda: end)
    for h in (buyer, subscriber):
        assert not get(client, who=h)["allowed"]  # истекла своя подписка или место, сессия осталась
    assert get(client, who=tester)["allowed"]
    con.execute("UPDATE users SET beta=0 WHERE id='u_test1'")
    assert not get(client, who=tester)["allowed"]
    con.execute("UPDATE users SET beta=1,banned=1 WHERE id='u_test1'")
    assert not get(client, who=tester)["allowed"]
    assert builds.get(con, b.id) is not None


def test_restricted_release_is_not_public_until_opened(client, con, tmp_path, gh):
    from asyncio import run
    from test_builds import NOTES
    h = login(con, "one", "t1")
    other = login(con, "two", "t2")
    b = run(builds.publish(con, tmp_path, gh, "ios-build-751", "release", NOTES, "owner", audience=["u_one"]))
    assert get(client, who=h)["channel"] == "release"
    assert not get(client, who=other)["allowed"]
    assert not get(client)["allowed"]
    con.execute("INSERT INTO build_pauses(build_id,paused_at,paused_by,reason_json) VALUES(?,?,?,?)",
                (b.id, now_ms(), "owner", "{}"))
    assert not get(client, who=h)["allowed"]
    con.execute("DELETE FROM build_pauses WHERE build_id=?", (b.id,))
    builds.set_revoked(con, b.id, True)
    assert not get(client, who=h)["allowed"]
    builds.set_revoked(con, b.id, False)
    builds.open_to_all(con, b.id)
    assert get(client)["reason"] == "public"
    builds.remove(con, tmp_path, b.id)
    assert get(client)["reason"] == "public"  # отозвать раздачу — не запереть старый публичный клиент


def test_migration_of_known_stable_excludes_restricted_or_ci_rows(client, con, tmp_path, gh):
    stable = pub(con, tmp_path, gh, "ios-build-751", "release")
    pub(con, tmp_path, gh, "android-build-12", "dev")
    con.execute("UPDATE builds SET file='' WHERE id=?", (stable.id,))
    con.execute("DELETE FROM public_build_history")
    _migrate(con)
    _migrate(con)
    assert get(client)["reason"] == "public"
    assert not get(client, "android", 12)["allowed"]
    assert con.execute("SELECT COUNT(*) FROM public_build_history").fetchone()[0] == 1


def test_windows_numeric_identity_does_not_match_another_product_version(client, con, tmp_path, gh):
    tag = "windows-v1.2.0+423"
    gh.by_tag[tag] = win_release(tag)
    pub(con, tmp_path, gh, tag)
    assert get(client, "windows", 423, tag=tag)["allowed"]
    assert not get(client, "windows", 423, tag="windows-v2.0.0+423")["allowed"]
    for path in ("/windows/423", "/windows/424?tag=windows-v1.2.0%2B423", "/ios/751?tag=android-build-751",
                 "/ios/000751", "/other/123", "/ios/0", "/ios/9999999999"):
        assert client.get("/api/updates/access" + path).status_code == 400
