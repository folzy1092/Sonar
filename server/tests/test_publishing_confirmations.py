"""SVC-09. Только локальные файлы, SQLite и синтетические ответы бота."""
import hashlib

import pytest

from sonar import build_access, builds
from sonar.bot import publishing
from test_build_channels import login
from test_builds import APK, EXE, IPA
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
