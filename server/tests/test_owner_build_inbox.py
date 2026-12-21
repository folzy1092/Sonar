"""Owner's actual /builds button flow, with synthetic GitHub and an isolated SQLite DB."""
import asyncio

import pytest

from sonar import builds
from sonar.bot import publishing
from test_builds import NOTES, ios_release, win_release
from test_publishing import OWNER, STRANGER, buttons, ctx, press, query, private, release, reviewed  # noqa: F401


@pytest.mark.parametrize("platform,tag", [
    ("ios", "ios-build-776"), ("android", "android-build-14"), ("windows", "windows-v0.3.0"),
])
def test_github_inbox_to_private_to_beta_to_public(ctx, con, platform, tag):
    press(ctx, f"bld:list:{platform}")
    open_inbox = f"bld:in:{platform}:1"
    assert open_inbox in buttons(ctx.shower.shown[-1])
    press(ctx, open_inbox)
    choose = "bld:self:" + tag
    assert choose in buttons(ctx.shower.shown[-1])
    assert builds.listing(con) == []  # no callback registered, yet the inbox is populated
    press(ctx, choose)
    mine = builds.pinned(con, platform, "dev", tag)
    assert mine and mine.published_by == f"telegram:{OWNER}"
    assert builds.selected_id(con, platform, "dev") == mine.id
    assert f"bld:b2:{tag}" in buttons(ctx.shower.shown[-1])
    assert builds.current(con, platform, "beta") is None
    assert builds.site_builds(con, platform) == []
    press(ctx, f"bld:prom:{mine.id}")  # old notification is not consent to skip beta
    assert builds.current(con, platform, "release") is None
    press(ctx, f"bld:br:{platform}:beta:0")
    assert f"bld:b2:{mine.tag}" in buttons(ctx.shower.shown[-1])
    private(ctx, mine.tag)
    beta = builds.pinned(con, platform, "beta", tag)
    assert beta and beta.sha256 == mine.sha256 and builds.site_builds(con, platform) == []
    press(ctx, f"bld:br:{platform}:beta:0")
    assert f"bld:review:{beta.tag}" in buttons(ctx.shower.shown[-1])
    assert f"bld:r2:{beta.tag}" in buttons(ctx.shower.shown[-1])
    press(ctx, f"bld:r2:{beta.tag}")
    assert builds.site_builds(con, platform) == []
    confirm = _confirmation(ctx, "publish2")
    assert press(ctx, confirm, STRANGER).answers == ["Только для владельца"]
    press(ctx, f"bld:br:{platform}:beta:0")
    press(ctx, confirm)
    assert builds.site_builds(con, platform) == []
    release(ctx, tag)
    assert not publishing.subscriber_beta.is_published(con, beta)
    assert builds.current(con, platform, "release").sha256 == mine.sha256
    assert [b.tag for b, _ in builds.site_builds(con, platform)] == [tag]
    assert not con.execute("SELECT 1 FROM admin_audit WHERE action = 'broadcast'").fetchone()


def test_old_ci_import_is_an_inbox_candidate_not_chosen_until_tap(ctx, con):
    tag = "ios-build-776"
    b = asyncio.run(builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "ci"))
    press(ctx, "bld:br:ios:dev:0")
    assert f"bld:b2:{b.tag}" not in buttons(ctx.shower.shown[-1])
    press(ctx, f"bld:b2:{b.tag}")
    assert builds.current(con, "ios", "beta") is None
    press(ctx, f"bld:self:{tag}")
    assert builds.get(con, b.id).notes == b.notes
    private(ctx, b.tag)
    assert builds.pinned(con, "ios", "beta", tag).tag == tag


def test_private_inbox_and_callbacks_dont_publish_for_other_account_or_chat(ctx, con):
    for cmd in ("bld:in:ios:1", "bld:self:ios-build-776"):
        assert press(ctx, cmd, STRANGER).answers == ["Только для владельца"]
        q = query(cmd)
        q.message.chat.id = -100
        asyncio.run(publishing.bld_button(q, ctx))
        assert q.answers == ["Только для владельца"]
    assert builds.listing(con) == [] and not ctx.shower.shown


def test_inbox_all_pages_ignores_drafts_unready_assets_and_other_products(ctx, con):
    ctx.github.by_tag = {f"site-{i}": {"tag_name": f"site-{i}"} for i in range(16)}
    ctx.github.by_tag["ios-build-100"] = {**ios_release("ios-build-100"), "draft": True}
    incomplete = ios_release("ios-build-101")
    incomplete["assets"][0]["state"] = "new"
    ctx.github.by_tag["ios-build-101"] = incomplete
    ctx.github.by_tag["ios-build-102"] = ios_release("ios-build-102")
    press(ctx, "bld:in:ios:1")
    assert "bld:in:ios:2" in buttons(ctx.shower.shown[-1])
    press(ctx, "bld:in:ios:2")
    picks = [b for b in buttons(ctx.shower.shown[-1]) if b.startswith("bld:self:")]
    assert picks == ["bld:self:ios-build-102"]
    for tag in ("ios-build-100", "ios-build-101"):
        press(ctx, f"bld:self:{tag}")
    assert builds.listing(con) == []


def test_explicit_reselect_pins_earlier_build_without_republishing_or_unrevoking(ctx, con):
    ctx.github.by_tag["ios-build-790"] = ios_release("ios-build-790")
    for tag in ("ios-build-776", "ios-build-790", "ios-build-776"):
        press(ctx, "bld:self:" + tag)
    mine = builds.pinned(con, "ios", "dev", "ios-build-776")
    assert builds.selected_id(con, "ios", "dev") == mine.id and len(builds.listing(con)) == 2
    builds.set_revoked(con, mine.id, True)
    press(ctx, "bld:self:ios-build-776")
    assert builds.get(con, mine.id).revoked
    assert not builds.pinned(con, "ios", "dev", mine.tag)


def test_github_error_is_not_presented_as_zero_builds(ctx):
    async def unavailable(page):
        raise builds.BuildError("github")
    ctx.github.inbox_page = unavailable
    press(ctx, "bld:in:ios:1")
    assert "Не удалось получить" in ctx.shower.shown[-1].html
    assert "bld:in:ios:1" in buttons(ctx.shower.shown[-1])


def test_stale_beta_button_cannot_restore_revoked_target(ctx, con):
    tag = "ios-build-776"
    press(ctx, "bld:self:" + tag)
    mine = builds.pinned(con, "ios", "dev", tag)
    private(ctx, mine.tag)
    beta = builds.pinned(con, "ios", "beta", tag)
    builds.set_revoked(con, beta.id, True)
    press(ctx, f"bld:b2:{mine.tag}")
    assert builds.get(con, beta.id).revoked
    assert builds.site_builds(con, "ios") == []


def test_revoke_during_download_cannot_reopen_build(ctx, con, monkeypatch):
    tag = "ios-build-776"
    # Simulate the legacy importer inserting a row and owner revoking it while the inbox tap downloads.
    original = ctx.github.download
    async def download(url, dest, limit=builds.MAX_BYTES):
        result = await original(url, dest, limit)
        monkeypatch.setattr(ctx.github, "download", original)
        b = await builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "ci")
        builds.set_revoked(con, b.id, True)
        return result
    monkeypatch.setattr(ctx.github, "download", download)
    press(ctx, f"bld:self:{tag}")
    assert builds.pinned(con, "ios", "dev", tag, any_state=True).revoked
    assert builds.selected_id(con, "ios", "dev") is None


def test_github_page_query_is_bounded_even_when_no_app_tags(monkeypatch):
    gh = builds.GitHub()
    seen = []
    async def answer(url):
        seen.append(url)
        return [{"tag_name": "site-latest"}] * 16
    monkeypatch.setattr(gh, "_json", answer)
    rows, more = asyncio.run(gh.inbox_page(7))
    assert seen == [f"{builds.API}/releases?per_page=16&page=7"]
    assert more and len(rows) == 16


def test_reused_id_and_changed_personal_pin_do_not_promote_different_or_old_choice(ctx, con):
    old, new = "ios-build-776", "ios-build-780"
    ctx.github.by_tag[new] = ios_release(new)
    press(ctx, "bld:self:" + old)
    a = builds.pinned(con, "ios", "dev", old)
    press(ctx, "bld:self:" + new)
    press(ctx, "bld:b2:" + old)
    assert builds.current(con, "ios", "beta") is None
    press(ctx, "bld:self:" + old)
    press(ctx, "bld:list:ios")
    assert "Только мне: <b>0.3.0 (776)" in ctx.shower.shown[-1].html
    # Delete both fixture rows and insert a different tag under A's old rowid.
    other = builds.pinned(con, "ios", "dev", new)
    for b in (other, a):
        builds.remove(con, ctx.settings.data_dir, b.id)
    press(ctx, "bld:self:" + new)
    assert builds.pinned(con, "ios", "dev", new).id == a.id
    for cb in (f"bld:tobeta:{a.id}", "bld:b2:" + old):
        press(ctx, cb)
        assert not builds.current(con, "ios", "beta")


def test_stale_broadcast_confirmation_does_not_send_to_changed_recipients(ctx, con, monkeypatch):
    from sonar.bot import people
    from test_bot_builds import tg
    sent = []
    monkeypatch.setattr(people, "broadcast", lambda *args: sent.append(args) or 1)
    tag = "ios-build-776"
    press(ctx, "bld:self:" + tag)
    private(ctx, tag)
    release(ctx, tag)
    released = builds.current(con, "ios", "release")
    press(ctx, f"bld:cast:{released.id}")
    confirm = next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:send2:"))
    tg(con, "new_listener", 504)
    press(ctx, confirm)
    assert not sent and "изменились" in ctx.shower.shown[-1].html
    press(ctx, f"bld:castok:{released.id}")  # old keyboard now previews again
    assert not sent


def test_release_outside_main_is_not_selected(ctx, con):
    async def topic_branch(tag):
        return False
    ctx.github.inbox_on_main = topic_branch
    press(ctx, "bld:self:ios-build-776")
    assert not builds.listing(con)


def test_old_unsigned_ci_copy_does_not_skip_configured_verification(ctx, con, monkeypatch):
    from sonar import update_keys
    tag = "ios-build-776"
    b = asyncio.run(builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "ci"))
    monkeypatch.setattr(update_keys, "artifact_keys", lambda: {"configured": object()})
    press(ctx, "bld:self:" + tag)
    assert builds.selected_id(con, "ios", "dev") is None
    assert builds.get(con, b.id).published_by == "ci"


def _confirmation(ctx, action):
    return next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:" + action + ":"))


def test_private_grant_requires_nonempty_unchanged_named_roster(ctx, con):
    from sonar import build_access
    from test_build_channels import login
    tag = "ios-build-776"
    press(ctx, "bld:self:" + tag)
    press(ctx, "bld:b2:" + tag)
    assert "Список тестеров пуст" in ctx.shower.shown[-1].html
    assert not builds.pinned(con, "ios", "beta", tag)
    login(con, "first", "t1", beta=1)
    press(ctx, "bld:b2:" + tag)
    confirm = _confirmation(ctx, "private")
    assert "(1): @first" in ctx.shower.shown[-1].html
    login(con, "second", "t2", beta=1)
    press(ctx, confirm)
    assert "изменились" in ctx.shower.shown[-1].html
    assert not builds.pinned(con, "ios", "beta", tag)
    press(ctx, "bld:b2:" + tag)
    assert "(2): @first, @second" in ctx.shower.shown[-1].html
    go = _confirmation(ctx, "private")
    assert press(ctx, go, STRANGER).answers == ["Только для владельца"]
    assert not builds.pinned(con, "ios", "beta", tag)
    press(ctx, go)
    beta = builds.pinned(con, "ios", "beta", tag)
    assert set(beta.audience) == {"u_first", "u_second"}
    assert "только назначенные тестеры." in ctx.shower.shown[-1].html
    login(con, "new_tester", "t3", beta=1)
    assert not builds.visible_to(beta, "u_new_tester", con)
    build_access.grant_beta(con, "second", False, "test")
    user = build_access._user(con.execute("SELECT * FROM users WHERE id='u_second'").fetchone())
    assert "beta" not in build_access.channels_for(con, user)


def test_review_does_not_change_role_or_release_and_stale_review_is_noop(ctx, con):
    from sonar import subscriber_beta
    tag = "ios-build-776"
    press(ctx, "bld:self:" + tag)
    private(ctx, tag)
    beta = builds.pinned(con, "ios", "beta", tag)
    press(ctx, "bld:review:" + tag)
    cb = _confirmation(ctx, "accept")
    assert "со вторым разработчиком" in ctx.shower.shown[-1].html
    assert press(ctx, cb, STRANGER).answers == ["Только для владельца"]
    assert not subscriber_beta.is_published(con, beta)
    press(ctx, "bld:br:ios:beta:0")  # отмена
    press(ctx, cb)
    assert not subscriber_beta.is_published(con, beta)
    press(ctx, "bld:review:" + tag)
    cb = _confirmation(ctx, "accept")
    con.execute("UPDATE builds SET sha256=? WHERE id=?", ("a" * 64, beta.id))
    press(ctx, cb)
    assert not con.execute("SELECT 1 FROM subscriber_beta_publications").fetchone()
    con.execute("UPDATE builds SET sha256=? WHERE id=?", (beta.sha256, beta.id))
    roles_before = [tuple(r) for r in con.execute("SELECT id,beta,dev FROM users ORDER BY id")]
    reviewed(ctx, tag)
    assert subscriber_beta.is_published(con, beta)
    assert [tuple(r) for r in con.execute("SELECT id,beta,dev FROM users ORDER BY id")] == roles_before
    assert not builds.site_builds(con, "ios")
    press(ctx, "bld:d2:" + tag)
    assert not builds.pinned(con, "ios", "release", tag)

def test_private_test_churn_does_not_prune_current_reviewed_subscriber_package(ctx, con):
    from sonar import subscriber_beta
    first = "ios-build-776"
    ctx.github.by_tag[first]["published_at"] = "2026-12-16T12:00:00Z"  # до всех следующих сборок, независимо от даты запуска
    press(ctx, "bld:self:" + first)
    private(ctx, first)
    reviewed(ctx, first)
    old = builds.pinned(con, "ios", "beta", first)
    for i in range(777, 781):
        tag = f"ios-build-{i}"
        ctx.github.by_tag[tag] = {**ios_release(tag), "published_at": f"2026-12-{i-760:02d}T12:00:00Z"}
        press(ctx, "bld:self:" + tag)
        private(ctx, tag)
    builds.prune(con, ctx.settings.data_dir, "ios", "beta", keep=1)
    assert subscriber_beta.newest(con, "ios").id == old.id
    assert builds.file_path(ctx.settings.data_dir, old).is_file()
    assert builds.pinned(con, "ios", "beta", "ios-build-778") is None
    reviewed(ctx, "ios-build-780")
    builds.prune(con, ctx.settings.data_dir, "ios", "beta", keep=1)
    assert subscriber_beta.newest(con, "ios").tag == "ios-build-780"
    assert builds.pinned(con, "ios", "beta", first) is None


def test_publish_confirms_the_beta_package_even_after_another_personal_pick(ctx, con):
    first, newer = "ios-build-776", "ios-build-790"
    ctx.github.by_tag[newer] = ios_release(newer)
    press(ctx, f"bld:self:{first}")
    private(ctx, first)
    press(ctx, f"bld:self:{newer}")
    beta = builds.pinned(con, "ios", "beta", first)

    press(ctx, f"bld:r2:{first}")
    confirm = _confirmation(ctx, "publish2")
    con.execute("UPDATE builds SET sha256 = ? WHERE id = ?", ("a" * 64, beta.id))
    press(ctx, confirm)
    assert builds.site_builds(con, "ios") == []
    con.execute("UPDATE builds SET sha256 = ? WHERE id = ?", (beta.sha256, beta.id))

    release(ctx, first)
    assert builds.pinned(con, "ios", "release", first).sha256 == beta.sha256
    assert builds.pinned(con, "ios", "release", newer) is None
    assert builds.selected_id(con, "ios", "dev") == builds.pinned(con, "ios", "dev", newer).id



def test_windows_catalog_orders_all_pages_by_build_number(ctx):
    windows = [win_release(f"windows-v1.2.0+{i}") for i in range(430, 442)]
    empty = [{"tag_name": f"site-{i}"} for i in range(100)]
    unordered = windows + empty + [win_release("windows-v1.2.0+460")]
    ctx.github.by_tag = {r["tag_name"]: r for r in unordered}
    press(ctx, "bld:in:windows:1")
    screen = ctx.shower.shown[-1]
    picks = [cb for cb in buttons(screen) if cb.startswith("bld:self:")]
    assert picks[0] == "bld:self:windows-v1.2.0+460"
    assert picks[1] == "bld:self:windows-v1.2.0+441"
    assert len(picks) == 8
    assert "bld:in:windows:2" in buttons(screen)
    press(ctx, "bld:in:windows:2")
    remaining = [cb for cb in buttons(ctx.shower.shown[-1]) if cb.startswith("bld:self:")]
    assert len(set(picks + remaining)) == 13
    assert remaining[-1] == "bld:self:windows-v1.2.0+430"
    assert "bld:in:windows:3" not in buttons(ctx.shower.shown[-1])

    ctx.github.by_tag["windows-v1.2.0+461"] = win_release("windows-v1.2.0+461")
    ctx.github.by_tag["windows-v1.2.0+462"] = {"tag_name": "windows-v1.2.0+462", "assets": []}
    press(ctx, "bld:ir:windows:1")
    screen = ctx.shower.shown[-1]
    assert "1.2.0 (462)</code> · недоступна" in screen.html
    assert "bld:self:windows-v1.2.0+462" not in buttons(screen)
    assert next(cb for cb in buttons(screen) if cb.startswith("bld:self:")) == "bld:self:windows-v1.2.0+461"
