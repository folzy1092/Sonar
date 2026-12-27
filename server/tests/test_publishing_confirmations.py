"""SVC-09. Только локальные файлы, SQLite и синтетические ответы бота."""
import asyncio
import hashlib
from types import SimpleNamespace

import pytest

from sonar import build_access, builds
from sonar.bot import publishing
from test_build_channels import login
from test_builds import APK, EXE, IPA, NOTES
from test_publishing import buttons, ctx, press, query  # noqa: F401


def confirmation(ctx, tag, target):
    action, confirm = ("b2", "private") if target == "beta" else ("r2", "publish2")
    press(ctx, f"bld:{action}:{tag}")
    return next(cb for cb in buttons(ctx.shower.shown[-1]) if cb.startswith(f"bld:{confirm}:"))


def select(ctx, tag):
    login(ctx.accounts.con, "tester", "test_fixture", beta=1)
    press(ctx, "bld:self:" + tag)


@pytest.mark.parametrize("tag,package", [
    ("windows-v0.3.0", EXE), ("android-build-14", APK), ("ios-build-776", IPA),
])
def test_only_latest_confirmation_advances_same_file_once(ctx, con, tag, package):
    select(ctx, tag)
    platform = builds.platform_of(tag)
    digest = hashlib.sha256(package).hexdigest()
    ctx.github.by_tag.clear()  # Дальше нужен только уже выбранный пакет.
    for target in ("beta", "release"):
        old = confirmation(ctx, tag, target)
        current = confirmation(ctx, tag, target)
        press(ctx, old)
        assert builds.pinned(con, platform, target, tag) is None
        press(ctx, current)
        press(ctx, current)
        assert "устарело" in ctx.shower.shown[-1].html
    for channel in ("dev", "beta", "release"):
        row = builds.pinned(con, platform, channel, tag)
        assert row.sha256 == digest
        assert builds.file_path(ctx.settings.data_dir, row).read_bytes() == package
    assert con.execute("SELECT count(*) FROM admin_audit WHERE action='promote_build'").fetchone()[0] == 2


def test_revoked_tester_invalidates_confirmation_even_after_regrant(ctx, con):
    tag = "ios-build-776"
    select(ctx, tag)
    cb = confirmation(ctx, tag, "beta")
    build_access.grant_beta(con, "tester", False, "fixture")
    press(ctx, cb)
    build_access.grant_beta(con, "tester", True, "fixture")
    press(ctx, cb)
    assert builds.pinned(con, "ios", "beta", tag) is None
    assert not con.execute("SELECT 1 FROM admin_audit WHERE action='promote_build'").fetchone()
    press(ctx, confirmation(ctx, tag, "beta"))
    assert builds.pinned(con, "ios", "beta", tag).audience == ("u_tester",)


@pytest.mark.parametrize("target", ["beta", "release"])
def test_expired_or_revoked_owner_cannot_confirm(ctx, con, monkeypatch, target):
    tag = "android-build-14"
    select(ctx, tag)
    if target == "release":
        press(ctx, confirmation(ctx, tag, "beta"))
    monkeypatch.setattr(publishing, "monotonic", lambda: 100)
    cb = confirmation(ctx, tag, target)
    monkeypatch.setattr(publishing, "monotonic", lambda: 401)
    press(ctx, cb)
    assert "устарело" in ctx.shower.shown[-1].html
    cb = confirmation(ctx, tag, target)
    ctx.is_owner = lambda uid: False
    assert press(ctx, cb).answers == ["Только для владельца"]
    assert builds.pinned(con, "android", target, tag) is None


@pytest.mark.parametrize("source,target", [("dev", "beta"), ("beta", "release")])
def test_changed_package_of_same_size_is_not_promoted(ctx, con, source, target):
    tag = "windows-v0.3.0"
    select(ctx, tag)
    if source == "beta":
        press(ctx, confirmation(ctx, tag, "beta"))
    cb = confirmation(ctx, tag, target)
    path = builds.file_path(ctx.settings.data_dir, builds.pinned(con, "windows", source, tag))
    path.write_bytes(EXE[:-1] + b"!")
    press(ctx, cb)
    assert builds.pinned(con, "windows", target, tag) is None
    assert not builds.site_builds(con, "windows")


@pytest.mark.parametrize("target", ["beta", "release"])
@pytest.mark.parametrize("change", ["new_card", "owner_revoked"])
def test_confirmation_rechecked_after_reading_package(ctx, con, monkeypatch, target, change):
    tag = "android-build-14"
    select(ctx, tag)
    if target == "release":
        press(ctx, confirmation(ctx, tag, "beta"))
    cb = confirmation(ctx, tag, target)
    original = publishing._package_matches

    async def while_reading(*args):
        result = await original(*args)
        assert result
        if change == "new_card":
            action = "b2" if target == "beta" else "r2"
            await publishing.bld_button(query(f"bld:{action}:{tag}"), ctx)
        else:
            ctx.is_owner = lambda uid: False
        return result

    monkeypatch.setattr(publishing, "_package_matches", while_reading)
    press(ctx, cb)
    assert builds.pinned(con, "android", target, tag) is None
    if change == "new_card":
        monkeypatch.setattr(publishing, "_package_matches", original)
        fresh = next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith(("bld:private:", "bld:publish2:")))
        press(ctx, fresh)
        assert builds.pinned(con, "android", target, tag)


@pytest.mark.parametrize("change", ["owner_on_answer", "owner_on_download", "new_card"])
def test_personal_choice_requires_current_owner_and_card(ctx, con, monkeypatch, change):
    tag = "ios-build-776"
    q = query("bld:self:" + tag)
    owner = ctx.is_owner
    original = ctx.github.download

    async def answer():
        ctx.is_owner = lambda uid: False

    async def downloading(*args, **kwargs):
        result = await original(*args, **kwargs)
        if change == "new_card":
            await publishing.bld_button(query("bld:in:ios:1"), ctx)
        else:
            ctx.is_owner = lambda uid: False
        return result

    if change == "owner_on_answer":
        q.answer = answer
    else:
        monkeypatch.setattr(ctx.github, "download", downloading)
    asyncio.run(publishing.bld_button(q, ctx))
    assert builds.pinned(con, "ios", "dev", tag, any_state=True) is None
    assert builds.selected_id(con, "ios", "dev") is None
    assert not con.execute("SELECT 1 FROM admin_audit WHERE action='select_build'").fetchone()
    assert not any(path.is_file() for path in ctx.settings.data_dir.rglob("*"))
    if change == "new_card":
        assert len(ctx.shower.shown) == 1
        assert q.data in buttons(ctx.shower.shown[-1])

    ctx.is_owner = owner
    monkeypatch.setattr(ctx.github, "download", original)
    press(ctx, q.data)
    assert builds.selected_id(con, "ios", "dev") == builds.pinned(con, "ios", "dev", tag).id


def test_personal_choice_checks_local_copy_before_selecting_it(ctx, con):
    tag = "ios-build-776"
    b = asyncio.run(builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "ci"))
    path = builds.file_path(ctx.settings.data_dir, b)
    path.write_bytes(IPA[:-1] + b"!")
    press(ctx, "bld:self:" + tag)
    assert builds.selected_id(con, "ios", "dev") is None
    assert builds.get(con, b.id).published_by == "ci"
    path.write_bytes(IPA)
    press(ctx, "bld:self:" + tag)
    assert builds.selected_id(con, "ios", "dev") == b.id


def test_double_tap_keeps_one_personal_selection(ctx, con, monkeypatch):
    tag = "ios-build-776"
    second = query("bld:self:" + tag)
    original = ctx.github.download

    async def downloading(*args, **kwargs):
        await publishing.bld_button(second, ctx)
        return await original(*args, **kwargs)

    monkeypatch.setattr(ctx.github, "download", downloading)
    press(ctx, second.data)
    assert len(second.answers) == 1 and "Уже выбираю" in second.answers[0]
    assert len(ctx.shower.shown) == 1
    assert builds.selected_id(con, "ios", "dev") == builds.pinned(con, "ios", "dev", tag).id
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='select_build'").fetchone()[0] == 1


@pytest.mark.parametrize("command", ["/builds", "/beta"])
@pytest.mark.parametrize("target", ["beta", "release"])
def test_reopening_owner_menu_expires_previous_confirmation(ctx, con, command, target):
    from test_bot_builds import message

    tag = "android-build-14"
    select(ctx, tag)
    if target == "release":
        press(ctx, confirmation(ctx, tag, "beta"))
    cb = confirmation(ctx, tag, target)
    msg, sent = message(ctx, command)
    if command == "/builds":
        asyncio.run(publishing.cmd_builds(msg, ctx))
    else:
        asyncio.run(publishing.cmd_beta(msg, SimpleNamespace(args=None), ctx))
    assert sent
    press(ctx, cb)
    assert builds.pinned(con, "android", target, tag) is None
    assert "устарело" in ctx.shower.shown[-1].html
