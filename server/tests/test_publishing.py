"""Выпуск сборок из бота и экран «Версии» из выпущенных сборок (BOT.md §2.12е)."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar import builds
from sonar.bot import publishing as P
from sonar.bot import screens as S
from sonar.bot.handlers import versions_screen
from sonar.builds import BuildError
from sonar.config import Settings
from test_builds import APK, EXE, FakeGitHub, android_release, ios_release, win_release

OWNER, STRANGER = 100, 200


class Shower:
    def __init__(self):
        self.shown = []

    async def edit(self, msg, screen):
        self.shown.append(screen)
        return msg


@pytest.fixture
def ctx(con, tmp_path):
    gh = FakeGitHub([win_release("windows-v0.3.0"), win_release("windows-v0.2.9"), ios_release("ios-build-776", "0.3.0"),
                     android_release("android-build-14", "0.1.0")])
    gh.by_tag["windows-v0.3.0"]["body"] = "- Блокировки\n- Обновления с сайта"
    return SimpleNamespace(settings=Settings(owner_tg_id=OWNER, data_dir=tmp_path), shower=Shower(), github=gh,
                           accounts=SimpleNamespace(con=con), is_owner=lambda uid: uid == OWNER)


def query(data, uid=OWNER):
    answers = []

    async def answer(text=None, **kw):
        answers.append(text)
    return SimpleNamespace(data=data, from_user=SimpleNamespace(id=uid), answer=answer, answers=answers,
                           message=SimpleNamespace(chat=SimpleNamespace(id=uid), message_id=1))


def press(ctx, data, uid=OWNER):
    q = query(data, uid)
    asyncio.run(P.bld_button(q, ctx))
    return q


def buttons(screen):
    return [b.cb for row in screen.kb for b in row]


def private(ctx, tag):
    from test_build_channels import login
    from sonar import build_access
    if not build_access.beta_holders(ctx.accounts.con):
        login(ctx.accounts.con, "tester", "t_test")
        build_access.grant_beta(ctx.accounts.con, "tester", True, "fixture")
    press(ctx, "bld:b2:" + tag)
    confirmation = next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:private:"))
    press(ctx, confirmation)


def reviewed(ctx, tag):
    press(ctx, "bld:review:" + tag)
    cb = next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:accept:"))
    press(ctx, cb)


def release(ctx, tag):
    press(ctx, "bld:r2:" + tag)
    confirm = next(x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:publish2:"))
    press(ctx, confirm)


def publish_public(ctx, tag):
    press(ctx, "bld:self:" + tag)
    private(ctx, tag)
    release(ctx, tag)


def test_macos_in_owner_builds_only(ctx):
    from test_signed_updates_api import mac_release

    tag = "macos-v1.2.0+42"
    candidate = mac_release(ctx.github, tag)
    press(ctx, "bld:list")
    assert "bld:list:macos" in buttons(ctx.shower.shown[-1])
    press(ctx, "bld:list:macos")
    assert "bld:in:macos:1" in buttons(ctx.shower.shown[-1])
    press(ctx, "bld:in:macos:1")
    assert [b for b in buttons(ctx.shower.shown[-1]) if b.startswith("bld:self:")] == ["bld:self:" + tag]
    candidate["assets"] = [a for a in candidate["assets"] if a["name"] == "Sonar.dmg"]
    press(ctx, "bld:in:macos:1")
    assert "bld:self:" + tag not in buttons(ctx.shower.shown[-1])
    assert builds.current(ctx.accounts.con, "macos", "release") is None


def test_platforms_never_mix_github_inbox_rows(ctx):
    for platform, expected in (("windows", ["windows-v0.3.0", "windows-v0.2.9"]),
                               ("ios", ["ios-build-776"]), ("android", ["android-build-14"])):
        press(ctx, f"bld:in:{platform}:1")
        assert [x for x in buttons(ctx.shower.shown[-1]) if x.startswith("bld:self:")] == [
            "bld:self:" + tag for tag in expected]


def test_promoted_windows_file_and_owner_audit(ctx, con):
    publish_public(ctx, "windows-v0.3.0")
    b = builds.current(con, "windows", "release")
    assert b.version == "0.3.0" and b.notes_for("ru") == "- Блокировки\n- Обновления с сайта"
    assert builds.file_path(ctx.settings.data_dir, b).read_bytes() == EXE
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='promote_build' AND admin=?",
                       (f"telegram:{OWNER}",)).fetchone()[0] == 2


def test_publish_ios_notes_keep_release_sections(ctx, con):
    ctx.github.by_tag["ios-build-776"]["body"] = (
        "Sonar 0.3.0 (776) для iPhone. Ставится через ESign / Feather.\n\n- feat(ios): новый плеер\n"
        "- fix(sync): курсор\n- fix(server): лимит\n- docs: доки [skip ci]")
    publish_public(ctx, "ios-build-776")
    b = builds.current(con, "ios", "release")
    assert (b.build, b.version) == (776, "0.3.0")
    assert b.notes_for("ru") == "Добавлено:\n- Новый плеер\n\nИсправлено:\n- Курсор"


def test_android_release_preserves_package_and_version(ctx, con):
    publish_public(ctx, "android-build-14")
    b = builds.current(con, "android", "release")
    assert (b.build, b.version, b.tag) == (14, "0.1.0", "android-build-14")
    assert builds.file_path(ctx.settings.data_dir, b).read_bytes() == APK


def test_no_release_notes_still_has_private_description(ctx, con):
    ctx.github.by_tag["windows-v0.2.9"].pop("body", None)
    press(ctx, "bld:self:windows-v0.2.9")
    assert builds.current(con, "windows", "dev").notes_for("ru") == "Сборка windows-v0.2.9"


def test_bad_tags_and_unknown_callbacks_have_no_effect(ctx, con):
    for cb in ("bld:self:../../etc", "bld:r2:windows-v1;rm", "bld:self:", "bld:what"):
        press(ctx, cb)
    assert builds.listing(con) == []


def test_github_down_while_selecting_remains_an_error(ctx, con):
    async def broken(tag):
        raise BuildError("github")
    ctx.github.release = broken
    press(ctx, "bld:self:windows-v0.3.0")
    assert "Не выпустилось" in ctx.shower.shown[-1].html and "GitHub" in ctx.shower.shown[-1].html
    assert builds.listing(con) == []


def test_unconfigured_github_is_not_an_empty_inbox(ctx):
    ctx.github = None
    press(ctx, "bld:in:ios:1")
    assert "недоступен" in ctx.shower.shown[-1].html


def test_versions_screen_reflects_published_builds(ctx, con, tmp_path):
    user = SimpleNamespace()
    before = versions_screen(ctx, user, OWNER)
    assert "Windows: ещё не выпущено" in before.html and "iOS: ещё не выпущено" in before.html and "—" not in before.html
    assert "Android: ещё не выпущено" in before.html
    assert "bld:list" in buttons(before)                                     # владельцу — кнопка выпуска
    publish_public(ctx, "windows-v0.3.0")
    publish_public(ctx, "ios-build-776")
    publish_public(ctx, "android-build-14")
    after = versions_screen(ctx, user, STRANGER)
    assert "Windows: <b>0.3.0</b>" in after.html and "iOS: <b>0.3.0</b> (776)" in after.html
    assert "Android: <b>0.1.0</b> (14)" in after.html
    assert "Блокировки" in after.html and "bld:list" not in buttons(after)    # чужому кнопки выпуска нет, заметки видны
    s = ctx.settings
    assert [b.url for row in after.kb for b in row if b.url] == [s.download_url, s.download_url_ios,
                                                                              f"{s.site_url}/downloads/release/Sonar.apk"]


@pytest.mark.parametrize("old", ["bld:gh", "bld:fresh:all", "bld:fresh:ios", "bld:pub:ios-build-776",
                                   "bld:prom:1", "bld:tobeta:1", "bld:deep:1", "bld:open:1"])
def test_obsolete_publication_buttons_only_open_read_only_screens(ctx, con, old):
    press(ctx, old)
    assert ctx.shower.shown and builds.listing(con) == []
    assert not con.execute("SELECT 1 FROM admin_audit").fetchone()


@pytest.mark.parametrize("cb", ["bld:rev:ios-build-776", "bld:del:ios-build-776"])
def test_obsolete_site_removal_never_deletes_release_or_files(ctx, con, cb):
    publish_public(ctx, "ios-build-776")
    b = builds.current(con, "ios", "release")
    press(ctx, cb)
    assert builds.current(con, "ios", "release").id == b.id
    assert builds.file_path(ctx.settings.data_dir, b).is_file()
    assert press(ctx, cb, STRANGER).answers == ["Только для владельца"]
