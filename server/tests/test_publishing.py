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


def test_list_starts_with_platforms_and_each_shows_only_its_builds(ctx, con, tmp_path):
    press(ctx, "bld:gh")
    menu = ctx.shower.shown[-1]
    assert buttons(menu)[1:4] == ["bld:gh:windows", "bld:gh:ios", "bld:gh:android"]   # [0] — «свежие везде»
    assert "windows-v0.3.0" not in menu.html                                  # сначала — только платформы
    press(ctx, "bld:gh:windows")
    screen = ctx.shower.shown[-1]
    assert "windows-v0.3.0" in screen.html and "ios-build-776" not in screen.html and "не выпущена" in screen.html
    assert "bld:pub:windows-v0.3.0" in buttons(screen) and "bld:pub:ios-build-776" not in buttons(screen)
    press(ctx, "bld:gh:ios")
    assert "bld:pub:ios-build-776" in buttons(ctx.shower.shown[-1]) and "windows" not in ctx.shower.shown[-1].html
    press(ctx, "bld:gh:android")
    screen = ctx.shower.shown[-1]
    assert "android-build-14" in screen.html and "не выпущена" in screen.html and "windows" not in screen.html
    assert "bld:pub:android-build-14" in buttons(screen) and "bld:fresh:android" in buttons(screen)
    asyncio.run(builds.publish(con, tmp_path, ctx.github, "windows-v0.3.0", "release", {"ru": "а", "en": "b"}, "x"))
    press(ctx, "bld:gh:windows")
    again = ctx.shower.shown[-1]
    assert "на сайте" in again.html and "bld:pub:windows-v0.3.0" not in buttons(again)      # выпущенную второй раз не предлагаем
    assert "bld:pub:windows-v0.2.9" in buttons(again)


def test_publish_makes_a_release_with_notes_and_writes_the_journal(ctx, con, tmp_path):
    press(ctx, "bld:pub:windows-v0.3.0")
    shown = ctx.shower.shown
    assert "Скачиваю" in shown[-2].html and "Выпущено" in shown[-1].html and "0.3.0" in shown[-1].html
    b = builds.current(con, "windows", "release")
    assert (b.tag, b.version, b.channel) == ("windows-v0.3.0", "0.3.0", "release")
    assert b.notes_for("ru") == "- Блокировки\n- Обновления с сайта" == b.notes_for("en")
    assert builds.file_path(tmp_path, b).read_bytes() == EXE
    row = con.execute("SELECT admin, action, target, detail FROM admin_audit WHERE action = 'publish_build'").fetchone()
    assert (row["admin"], row["target"]) == (f"telegram:{OWNER}", "windows-v0.3.0") and '"via": "bot"' in row["detail"]


def test_publish_ios_build(ctx, con):
    press(ctx, "bld:pub:ios-build-776")
    b = builds.current(con, "ios", "release")
    assert (b.build, b.version) == (776, "0.3.0")


def test_publish_ios_build_notes_are_sections_without_install_text(ctx, con):
    ctx.github.by_tag["ios-build-776"]["body"] = (
        "Sonar 0.3.0 (776) для iPhone. Ставится через ESign / Feather.\n\n- feat(ios): новый плеер\n"
        "- fix(sync): курсор\n- fix(server): лимит\n- docs: доки [skip ci]")
    press(ctx, "bld:pub:ios-build-776")
    notes = builds.current(con, "ios", "release").notes_for("ru")
    assert notes == "Добавлено:\n- Новый плеер\n\nИсправлено:\n- Курсор" and "ESign" not in notes


def test_publish_android_build_from_bot(ctx, con, tmp_path):
    press(ctx, "bld:pub:android-build-14")
    shown = ctx.shower.shown
    assert "Выпущено" in shown[-1].html and "Android" in shown[-1].html and "0.1.0" in shown[-1].html
    b = builds.current(con, "android", "release")
    assert (b.build, b.version, b.tag) == (14, "0.1.0", "android-build-14")
    assert builds.file_path(tmp_path, b).read_bytes() == APK
    press(ctx, "bld:gh:android")
    assert "на сайте" in ctx.shower.shown[-1].html and "bld:del:android-build-14" in buttons(ctx.shower.shown[-1])


def test_missing_body_still_gets_a_description(ctx, con):
    ctx.github.by_tag["windows-v0.2.9"].pop("body", None)
    press(ctx, "bld:pub:windows-v0.2.9")
    assert builds.current(con, "windows", "release").notes_for("ru") == "Сборка windows-v0.2.9"


def test_only_the_owner_can_publish(ctx, con):
    q = press(ctx, "bld:pub:windows-v0.3.0", STRANGER)
    assert q.answers == ["Только для владельца"] and ctx.shower.shown == [] and builds.current(con, "windows", "release") is None


def test_junk_tags_are_ignored(ctx, con):
    for bad in ("bld:pub:../../etc", "bld:pub:windows-v1;rm", "bld:pub:", "bld:what"):
        press(ctx, bad)
    assert builds.listing(con) == []


def test_github_failure_is_explained_not_swallowed(ctx, con):
    async def broken(tag):
        raise BuildError("github")
    ctx.github.release = broken
    press(ctx, "bld:pub:windows-v0.3.0")
    assert "Не выпустилось" in ctx.shower.shown[-1].html and "GitHub" in ctx.shower.shown[-1].html
    assert builds.listing(con) == []


def test_no_github_client_says_so(ctx):
    ctx.github = None
    press(ctx, "bld:gh")
    assert "недоступен" in ctx.shower.shown[-1].html


def test_versions_screen_reflects_published_builds(ctx, con, tmp_path):
    user = SimpleNamespace()
    before = versions_screen(ctx, user, OWNER)
    assert "Windows: ещё не выпущено" in before.html and "iOS: ещё не выпущено" in before.html and "—" not in before.html
    assert "Android: ещё не выпущено" in before.html
    assert "bld:list" in buttons(before)                                     # владельцу — кнопка выпуска
    press(ctx, "bld:pub:windows-v0.3.0")
    press(ctx, "bld:pub:ios-build-776")
    press(ctx, "bld:pub:android-build-14")
    after = versions_screen(ctx, user, STRANGER)
    assert "Windows: <b>0.3.0</b>" in after.html and "iOS: <b>0.3.0</b> (776)" in after.html
    assert "Android: <b>0.1.0</b> (14)" in after.html
    assert "Блокировки" in after.html and "bld:list" not in buttons(after)    # чужому кнопки выпуска нет, заметки видны
    s = ctx.settings
    assert [b.url for row in after.kb for b in row if b.url] == [s.download_url, s.download_url_ios,
                                                                              f"{s.site_url}/downloads/release/Sonar.apk"]


def test_callbacks_fit_telegram_limit():
    rows = [{"tag": "windows-v0.3.12345", "platform": "windows", "version": "x", "state": "new"},
            {"tag": "ios-build-123456789", "platform": "ios", "version": "y", "state": "new"}]
    assert all(len((b.cb or "").encode()) <= 64 for row in S.builds_list(rows, "windows").kb for b in row)


def test_remove_deletes_the_build_and_its_files(ctx, con):
    press(ctx, "bld:pub:ios-build-776")
    b = builds.current(con, "ios", "release")
    path = builds.file_path(ctx.settings.data_dir, b)
    press(ctx, "bld:gh:ios")
    assert "bld:del:ios-build-776" in buttons(ctx.shower.shown[-1]) and not any("res:" in (c or "") for c in buttons(ctx.shower.shown[-1]))
    press(ctx, "bld:del:ios-build-776")
    assert builds.current(con, "ios", "release") is None and builds.listing(con) == [] and not path.exists()
    assert "bld:pub:ios-build-776" in buttons(ctx.shower.shown[-1])        # снова «не выпущена» — можно выпустить заново
    actions = [r["action"] for r in con.execute("SELECT action FROM admin_audit ORDER BY id")]
    assert actions[-1] == "delete_build"


def test_fresh_button_publishes_the_newest_build_of_a_platform(ctx, con):
    press(ctx, "bld:gh:windows")
    top = ctx.shower.shown[-1].kb[0][0]
    assert (top.cb, top.style) == ("bld:fresh:windows", "success") and "windows-v0.3.0" in top.text
    press(ctx, "bld:fresh:windows")
    assert builds.current(con, "windows", "release").tag == "windows-v0.3.0"
    assert builds.current(con, "ios", "release") is None
    press(ctx, "bld:gh:windows")
    assert ctx.shower.shown[-1].kb[0][0].cb != "bld:fresh:windows"            # свежая уже на сайте — зелёной нет


def test_fresh_everywhere_publishes_newest_of_each_platform(ctx, con):
    press(ctx, "bld:gh")
    top = ctx.shower.shown[-1].kb[0][0]
    assert (top.cb, top.style) == ("bld:fresh:all", "success")
    press(ctx, "bld:fresh:all")
    assert builds.current(con, "windows", "release").tag == "windows-v0.3.0"
    assert builds.current(con, "ios", "release").tag == "ios-build-776"
    assert builds.current(con, "android", "release").tag == "android-build-14"
    assert "Выпущено" in ctx.shower.shown[-1].html
    assert {b.tag for b in builds.listing(con)} == {"windows-v0.3.0", "ios-build-776", "android-build-14"}   # старую 0.2.9 не трогали
    press(ctx, "bld:gh")
    assert ctx.shower.shown[-1].kb[0][0].cb != "bld:fresh:all"


def test_revoke_unknown_build_is_explained(ctx):
    press(ctx, "bld:rev:windows-v0.9.9")
    assert "нет в релизе" in ctx.shower.shown[-1].html


def test_only_the_owner_can_revoke(ctx, con):
    press(ctx, "bld:pub:ios-build-776")
    q = press(ctx, "bld:rev:ios-build-776", uid=123)
    assert builds.current(con, "ios", "release") is not None and q.answers == ["Только для владельца"]
