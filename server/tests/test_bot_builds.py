"""Бот /builds: каналы, ветки версий, выдача в бету и всем, бета-тестеры (WEB_ACCOUNT Э9)."""
import asyncio
from asyncio import run
from types import SimpleNamespace

from sonar import build_access, builds
from sonar.bot import people
from sonar.bot import publishing as P
from sonar.bot import screens as S
from test_build_channels import login
from test_builds import NOTES
from test_publishing import OWNER, STRANGER, buttons, ctx, press  # noqa: F401  (фикстура ctx)


def dev(ctx, con, tag="windows-v0.3.0"):
    return run(builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "ci"))


def message(ctx, text, uid=OWNER):
    sent = []

    async def send(chat_id, screen, reply_to=None):
        sent.append(screen)
    ctx.shower.send = send
    msg = SimpleNamespace(from_user=SimpleNamespace(id=uid), chat=SimpleNamespace(id=uid), text=text)
    return msg, sent


def test_home_shows_latest_per_channel_and_platforms(ctx, con):
    dev(ctx, con)
    press(ctx, "bld:list")
    screen = ctx.shower.shown[-1]
    assert "Только мне 0.3.0" in screen.html and "Для всех —" in screen.html
    assert buttons(screen)[:2] == ["bld:list:windows", "bld:list:ios"] and "bld:tst" in buttons(screen) and "bld:gh" in buttons(screen)


def test_platform_screen_has_three_channel_buttons(ctx, con):
    press(ctx, "bld:list:windows")
    row = ctx.shower.shown[-1].kb[0]
    assert [b.text for b in row] == ["Для всех", "Бета", "Только мне"]
    assert [b.cb for b in row] == ["bld:br:windows:release:0", "bld:br:windows:beta:0", "bld:br:windows:dev:0"]


def test_branch_screen_lists_builds_and_release_buttons(ctx, con):
    b = dev(ctx, con)
    press(ctx, "bld:br:windows:dev:0")
    screen = ctx.shower.shown[-1]
    assert "0.3.x — 1 сборка" in screen.html and "windows-v0.3.0" in screen.html
    assert buttons(screen)[:3] == [f"bld:prom:{b.id}", f"bld:tobeta:{b.id}", f"bld:prom:{b.id}"]   # свежая, в бету, всем
    assert any(x.text.startswith("Выпустить свежую") and x.style == "success" for row in screen.kb for x in row)


def test_empty_channel_and_junk_arguments(ctx, con):
    press(ctx, "bld:br:windows:beta:0")
    assert "пусто" in ctx.shower.shown[-1].html
    for bad in ("bld:br:windows:nope:0", "bld:br:linux:dev:0", "bld:br:windows:dev:x", "bld:tobeta:x", "bld:cast:x"):
        press(ctx, bad)
    assert builds.listing(con) == []


def test_other_branches_button_and_list(ctx, con):
    dev(ctx, con, "windows-v0.3.0")
    old = dev(ctx, con, "windows-v0.2.9")
    press(ctx, "bld:br:windows:dev:0")
    assert "bld:brs:windows:dev" in buttons(ctx.shower.shown[-1]) and "0.3.x" in ctx.shower.shown[-1].html
    press(ctx, "bld:brs:windows:dev")
    lists = ctx.shower.shown[-1]
    assert [b.text for row in lists.kb for b in row][:2] == ["0.3.x — 1 сборка", "0.2.x — 1 сборка"]
    press(ctx, "bld:br:windows:dev:1")
    assert "windows-v0.2.9" in ctx.shower.shown[-1].html and "0.3.0" not in ctx.shower.shown[-1].html
    assert f"bld:prom:{old.id}" in buttons(ctx.shower.shown[-1])


def test_to_beta_then_to_everyone_with_audit(ctx, con):
    b = dev(ctx, con)
    press(ctx, f"bld:tobeta:{b.id}")
    assert "Канал: Бета" in ctx.shower.shown[-1].html and builds.pinned(con, "windows", "beta", b.tag) is not None
    assert builds.pinned(con, "windows", "release", b.tag) is None
    press(ctx, "bld:br:windows:dev:0")
    assert not any(c.startswith("bld:tobeta") for c in buttons(ctx.shower.shown[-1]))      # в бете уже есть
    press(ctx, f"bld:prom:{b.id}")
    done = ctx.shower.shown[-1]
    assert "Канал: Для всех" in done.html and builds.current(con, "windows", "release").tag == b.tag
    rows = con.execute("SELECT admin, action, detail FROM admin_audit WHERE action = 'promote_build' ORDER BY id").fetchall()
    assert [r["admin"] for r in rows] == [f"telegram:{OWNER}"] * 2 and '"to": "beta"' in rows[0]["detail"]
    assert any(c.startswith("bld:cast:") for c in buttons(done)) and "post:new" in buttons(done)


def test_beta_screen_has_no_announce_button(ctx, con):
    b = dev(ctx, con)
    press(ctx, f"bld:tobeta:{b.id}")
    assert not any(c.startswith("bld:cast:") for c in buttons(ctx.shower.shown[-1]))


def test_promote_errors_are_explained(ctx, con):
    press(ctx, "bld:prom:9999")
    assert "не найдена" in ctx.shower.shown[-1].html


def test_announce_needs_confirmation_and_goes_only_on_button(ctx, con, monkeypatch):
    sent = []
    monkeypatch.setattr(people, "broadcast", lambda c, html, ids: sent.append((html, ids)) or 3)
    b = dev(ctx, con)
    press(ctx, f"bld:prom:{b.id}")
    assert sent == []                                              # выпуск сам ничего не рассылает
    released = builds.pinned(con, "windows", "release", b.tag)
    press(ctx, f"bld:cast:{released.id}")
    assert sent == [] and f"bld:castok:{released.id}" in buttons(ctx.shower.shown[-1])
    press(ctx, f"bld:castok:{released.id}")
    assert len(sent) == 1 and "0.3.0" in sent[0][0] and sent[0][1] is None and "Получателей: 3" in ctx.shower.shown[-1].html
    press(ctx, f"bld:cast:{b.id}")                                 # из dev рассылать нельзя
    assert "только сборку, выпущенную всем" in ctx.shower.shown[-1].html


def test_beta_command_grants_lists_and_revokes(ctx, con):
    login(con, "lev", "t1")
    msg, sent = message(ctx, "/beta @Lev")
    asyncio.run(P.cmd_beta(msg, SimpleNamespace(args="@Lev"), ctx))
    assert [u.login for u in build_access.beta_holders(con)] == ["lev"]
    assert "Бета выдана: @lev" in sent[-1].html and "bld:tstx:lev" in buttons(sent[-1])
    press(ctx, "bld:tst")
    assert "@lev" in ctx.shower.shown[-1].html
    press(ctx, "bld:tstx:lev")
    assert build_access.beta_holders(con) == [] and "убрана" in ctx.shower.shown[-1].html


def test_beta_command_unknown_login_and_no_args(ctx, con):
    msg, sent = message(ctx, "/beta ghost")
    asyncio.run(P.cmd_beta(msg, SimpleNamespace(args="ghost"), ctx))
    assert "Нет аккаунта с таким логином" in sent[-1].html and "ghost" in sent[-1].html
    asyncio.run(P.cmd_beta(msg, SimpleNamespace(args=None), ctx))
    assert "Бета пока никому не выдана" in sent[-1].html


def test_commands_and_buttons_are_owner_only(ctx, con):
    login(con, "lev", "t1")
    msg, sent = message(ctx, "/beta lev", STRANGER)
    asyncio.run(P.cmd_beta(msg, SimpleNamespace(args="lev"), ctx))
    asyncio.run(P.cmd_builds(msg, ctx))
    assert sent == [] and build_access.beta_holders(con) == []
    b = dev(ctx, con)
    for data in (f"bld:tobeta:{b.id}", f"bld:prom:{b.id}", "bld:tst", "bld:tstx:lev", f"bld:cast:{b.id}"):
        assert press(ctx, data, STRANGER).answers == ["Только для владельца"]
    assert builds.pinned(con, "windows", "beta", b.tag) is None


def test_builds_command_opens_home(ctx, con):
    msg, sent = message(ctx, "/builds")
    asyncio.run(P.cmd_builds(msg, ctx))
    assert "Сборки" in sent[-1].html


def test_screens_fit_telegram_and_stay_readable(ctx, con):
    b = dev(ctx, con)
    run(builds.publish(con, ctx.settings.data_dir, ctx.github, "windows-v0.2.9", "dev", NOTES, "ci"))
    login(con, "lev", "t1")
    build_access.grant_beta(con, "lev", True, "x")
    for data in ("bld:list", "bld:list:windows", "bld:br:windows:dev:0", "bld:brs:windows:dev", "bld:tst",
                 f"bld:prom:{b.id}"):
        press(ctx, data)
        screen = ctx.shower.shown[-1]
        assert all(len((x.cb or "").encode()) <= 64 for row in screen.kb for x in row), data
        assert all(len(x.text) <= 13 for row in screen.kb if len(row) > 1 for x in row), data
