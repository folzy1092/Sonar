"""Бот /builds: каналы, ветки версий, выдача в бету и всем, бета-тестеры (WEB_ACCOUNT Э9)."""
import asyncio
from asyncio import run
from types import SimpleNamespace

from sonar import build_access, builds, subs
from sonar.bot import people
from sonar.bot import publishing as P
from sonar.bot import screens as S
from test_build_channels import login
from test_builds import NOTES
from test_publishing import OWNER, STRANGER, buttons, ctx, press, private, reviewed  # noqa: F401  (фикстура ctx)


def dev(ctx, con, tag="windows-v0.3.0"):
    b = run(builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev", NOTES, "owner"))
    return builds.select_build(con, b.id, True)


def beta(ctx, con):
    b = dev(ctx, con)
    b = builds.promote(con, ctx.settings.data_dir, b.id, "owner", "beta")
    reviewed(ctx, b.tag)
    return b


def legacy_limited(ctx, con, b):
    # Existing limited stable can still be managed. New owner flow never creates one.
    return builds.promote(con, ctx.settings.data_dir, b.id, "fixture", "release", deep=True)


def confirmation(screen):
    return next(x for x in buttons(screen) if x.startswith("bld:send2:"))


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
    assert buttons(screen)[:2] == ["bld:list:windows", "bld:list:ios"] and "bld:tst" in buttons(screen) and "bld:gh" not in buttons(screen)


def test_platform_screen_has_three_channel_buttons(ctx, con):
    press(ctx, "bld:list:windows")
    row = ctx.shower.shown[-1].kb[0]
    assert [b.text for b in row] == ["Для всех", "Бета", "Только мне"]
    assert [b.cb for b in row] == ["bld:br:windows:release:0", "bld:br:windows:beta:0", "bld:in:windows:1"]


def test_branch_screen_lists_builds_and_release_buttons(ctx, con):
    b = dev(ctx, con)
    press(ctx, "bld:br:windows:dev:0")
    screen = ctx.shower.shown[-1]
    assert "0.3.x — 1 сборка" in screen.html and "windows-v0.3.0" in screen.html
    assert f"bld:b2:{b.tag}" in buttons(screen)
    assert not any(c.startswith(("bld:r2:", "bld:d2:")) for c in buttons(screen))


def test_empty_channel_and_junk_arguments(ctx, con):
    press(ctx, "bld:br:windows:beta:0")
    assert "пусто" in ctx.shower.shown[-1].html
    for bad in ("bld:br:windows:nope:0", "bld:br:linux:dev:0", "bld:br:windows:dev:x", "bld:tobeta:x", "bld:cast:x"):
        press(ctx, bad)
    assert builds.listing(con) == []


def test_other_branches_button_and_list(ctx, con):
    ctx.github.by_tag["windows-v0.3.0"]["published_at"] = "2026-12-02T00:00:00Z"
    ctx.github.by_tag["windows-v0.2.9"]["published_at"] = "2026-12-01T00:00:00Z"
    dev(ctx, con, "windows-v0.3.0")
    old = dev(ctx, con, "windows-v0.2.9")
    press(ctx, "bld:br:windows:dev:0")
    assert "bld:brs:windows:dev" in buttons(ctx.shower.shown[-1]) and "0.3.x" in ctx.shower.shown[-1].html
    press(ctx, "bld:brs:windows:dev")
    lists = ctx.shower.shown[-1]
    assert [b.text for row in lists.kb for b in row][:2] == ["0.3.x — 1 сборка", "0.2.x — 1 сборка"]
    press(ctx, "bld:br:windows:dev:1")
    assert "windows-v0.2.9" in ctx.shower.shown[-1].html and "0.3.0" not in ctx.shower.shown[-1].html
    assert f"bld:b2:{old.tag}" in buttons(ctx.shower.shown[-1])


def test_to_beta_then_to_everyone_with_audit(ctx, con):
    b = dev(ctx, con)
    private(ctx, b.tag)
    assert "Канал: Бета" in ctx.shower.shown[-1].html and builds.pinned(con, "windows", "beta", b.tag) is not None
    assert builds.pinned(con, "windows", "release", b.tag) is None
    press(ctx, "bld:br:windows:dev:0")
    assert not any(c.startswith("bld:b2:") for c in buttons(ctx.shower.shown[-1]))      # в бете уже есть
    reviewed(ctx, b.tag)
    press(ctx, f"bld:r2:{b.tag}")
    done = ctx.shower.shown[-1]
    assert "Канал: Для всех" in done.html and builds.current(con, "windows", "release").tag == b.tag
    rows = con.execute("SELECT admin, action, detail FROM admin_audit WHERE action = 'promote_build' ORDER BY id").fetchall()
    assert [r["admin"] for r in rows] == [f"telegram:{OWNER}"] * 2 and '"to": "beta"' in rows[0]["detail"]
    assert any(c.startswith("bld:cast:") for c in buttons(done)) and "post:new" in buttons(done)


def test_beta_screen_has_no_announce_button(ctx, con):
    b = dev(ctx, con)
    private(ctx, b.tag)
    assert not any(c.startswith("bld:cast:") for c in buttons(ctx.shower.shown[-1]))


def test_promote_errors_are_explained(ctx, con):
    press(ctx, "bld:r2:ios-build-9999")
    assert "не найдена" in ctx.shower.shown[-1].html


def test_announce_needs_confirmation_and_goes_only_on_button(ctx, con, monkeypatch):
    sent = []
    monkeypatch.setattr(people, "broadcast", lambda c, html, ids: sent.append((html, ids)) or 3)
    b = beta(ctx, con)
    press(ctx, f"bld:r2:{b.tag}")
    assert sent == []                                              # выпуск сам ничего не рассылает
    released = builds.pinned(con, "windows", "release", b.tag)
    press(ctx, f"bld:cast:{released.id}")
    assert sent == [] and confirmation(ctx.shower.shown[-1])
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert len(sent) == 1 and "0.3.0" in sent[0][0] and sent[0][1] is None and "Получателей: 3" in ctx.shower.shown[-1].html
    press(ctx, f"bld:cast:{b.id}")                                 # из dev рассылать нельзя
    assert "только сборку из канала «Для всех»" in ctx.shower.shown[-1].html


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
    for data in (f"bld:b2:{b.tag}", f"bld:r2:{b.tag}", "bld:tst", "bld:tstx:lev", f"bld:cast:{b.id}",
                 f"bld:d2:{b.tag}", f"bld:o2:{b.tag}", f"bld:castd:{b.id}", f"bld:castdok:{b.id}"):
        assert press(ctx, data, STRANGER).answers == ["Только для владельца"]
    assert builds.pinned(con, "windows", "beta", b.tag) is None and builds.pinned(con, "windows", "release", b.tag) is None


def test_builds_command_opens_home(ctx, con):
    msg, sent = message(ctx, "/builds")
    asyncio.run(P.cmd_builds(msg, ctx))
    assert "Сборки" in sent[-1].html


def test_screens_fit_telegram_and_stay_readable(ctx, con):
    b = dev(ctx, con)
    run(builds.publish(con, ctx.settings.data_dir, ctx.github, "windows-v0.2.9", "dev", NOTES, "owner"))
    login(con, "lev", "t1")
    build_access.grant_beta(con, "lev", True, "x")
    for data in ("bld:list", "bld:list:windows", "bld:br:windows:dev:0", "bld:brs:windows:dev", "bld:tst",
                 f"bld:r2:{b.tag}", f"bld:d2:{b.tag}"):
        press(ctx, data)
        screen = ctx.shower.shown[-1]
        assert all(len((x.cb or "").encode()) <= 64 for row in screen.kb for x in row), data
        assert all(len(x.text) <= 13 for row in screen.kb if len(row) > 1 for x in row), data


# ---- аудитория Deep: выпуск, «Открыть всем», рассылка ----

def deep_user(con, name):
    login(con, name, f"t_{name}")
    subs.grant(con, f"u_{name}", "ping", 30)
    return f"u_{name}"


def tg(con, name, tg_id):
    login(con, name, f"t_{name}")
    con.execute("UPDATE users SET tg_id = ? WHERE id = ?", (tg_id, f"u_{name}"))
    return f"u_{name}"


def capture(monkeypatch):
    sent = []
    monkeypatch.setattr(people, "broadcast", lambda c, html, ids: sent.append((html, ids)) or 3)
    return sent


def test_old_deep_release_button_only_opens_reviewed_beta_and_preserves_old_controls(ctx, con):
    b = beta(ctx, con)
    press(ctx, f"bld:d2:{b.tag}")
    assert builds.pinned(con, "windows", "release", b.tag) is None
    assert f"bld:d2:{b.tag}" not in buttons(ctx.shower.shown[-1])
    rel = legacy_limited(ctx, con, b)
    done = S.build_published(rel)
    assert rel.deep and "только Deep" in done.html and f"bld:castd:{rel.id}" in buttons(done)
    assert not any(c.startswith("bld:cast:") for c in buttons(done)) and "post:new" in buttons(done)
    press(ctx, "bld:br:windows:release:0")                       # у сборки только для Deep — «Открыть всем»
    cb = buttons(ctx.shower.shown[-1])
    assert f"bld:o2:{rel.tag}" in cb and f"bld:r2:{rel.tag}" not in cb and f"bld:d2:{rel.tag}" not in cb
    press(ctx, f"bld:o2:{rel.tag}")
    opened = builds.get(con, rel.id)
    assert not opened.deep and opened.audience is None and builds.visible_to(opened, None)
    cb = buttons(ctx.shower.shown[-1])
    assert f"bld:cast:{rel.id}" in cb and f"bld:castd:{rel.id}" in cb
    assert con.execute("SELECT detail FROM admin_audit WHERE action = 'configure_build'").fetchone()["detail"].count("все") == 1
    press(ctx, "bld:br:windows:release:0")
    assert not any(c.startswith("bld:o2:") for c in buttons(ctx.shower.shown[-1]))     # открывать больше нечего


def test_open_all_release_has_no_open_button_and_dev_cannot_be_opened(ctx, con):
    b = dev(ctx, con)
    press(ctx, f"bld:o2:{b.tag}")
    assert "не найдена" in ctx.shower.shown[-1].html
    assert builds.get(con, b.id).channel == "dev"
    press(ctx, "bld:o2:ios-build-9999")
    assert "не найдена" in ctx.shower.shown[-1].html


def test_cast_of_partial_build_goes_only_to_its_people_not_everyone(ctx, con, monkeypatch):
    sent = capture(monkeypatch)
    b = beta(ctx, con)
    lev = tg(con, "lev", 501)
    tg(con, "mira", 502)
    press(ctx, f"bld:r2:{b.tag}")
    rel = builds.pinned(con, "windows", "release", b.tag)
    builds.configure(con, rel.id, [lev], "")                                   # людям: только lev
    press(ctx, f"bld:cast:{rel.id}")
    assert "людям сборки" in ctx.shower.shown[-1].html and "получателей: 1" in ctx.shower.shown[-1].html
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert sent[-1][1] == [lev] and "файл — на try-sonar.ru" not in sent[-1][0]
    assert '"audience": "люди"' in con.execute("SELECT detail FROM admin_audit WHERE action = 'broadcast'").fetchone()["detail"]


def test_cast_for_everyone_and_only_deep(ctx, con, monkeypatch):
    sent = capture(monkeypatch)
    b = beta(ctx, con)
    gold = deep_user(con, "gold")
    con.execute("UPDATE users SET tg_id = 601 WHERE id = ?", (gold,))
    tg(con, "mira", 602)
    press(ctx, f"bld:r2:{b.tag}")
    rel = builds.pinned(con, "windows", "release", b.tag)
    press(ctx, f"bld:cast:{rel.id}")
    assert "кому: всем" in ctx.shower.shown[-1].html and "получателей: 2" in ctx.shower.shown[-1].html
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert sent[-1][1] is None
    press(ctx, f"bld:castd:{rel.id}")
    screen = ctx.shower.shown[-1]
    assert "подписчикам Deep" in screen.html and "получателей: 1" in screen.html and confirmation(screen)
    assert sent[-1][1] is None and len(sent) == 1                               # подтверждение само ничего не шлёт
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert sent[-1][1] == [gold] and len(sent) == 2
    audiences = [r["detail"] for r in con.execute("SELECT detail FROM admin_audit WHERE action = 'broadcast' ORDER BY id")]
    assert '"audience": "все"' in audiences[0] and '"audience": "deep"' in audiences[1]


def test_cast_of_deep_build_goes_to_deep_with_own_hint(ctx, con, monkeypatch):
    sent = capture(monkeypatch)
    b = beta(ctx, con)
    gold = deep_user(con, "gold")
    tg(con, "mira", 602)
    legacy_limited(ctx, con, b)
    rel = builds.pinned(con, "windows", "release", b.tag)
    press(ctx, f"bld:cast:{rel.id}")
    assert "подписчикам Deep" in ctx.shower.shown[-1].html and confirmation(ctx.shower.shown[-1])
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert sent[-1][1] == [gold] and "файл — на try-sonar.ru" not in sent[-1][0]


def test_fresh_card_offers_deep_and_open_buttons_fit_telegram(ctx, con):
    b = beta(ctx, con)
    legacy_limited(ctx, con, b)
    for data in ("bld:br:windows:dev:0", "bld:br:windows:release:0", f"bld:castd:{b.id + 1}"):
        press(ctx, data)
        screen = ctx.shower.shown[-1]
        assert all(len((x.cb or "").encode()) <= 64 for row in screen.kb for x in row), data


def test_published_screen_of_partial_build_offers_open_all_and_branch_marks_it(ctx, con):
    b = beta(ctx, con)
    legacy_limited(ctx, con, b)
    rel = builds.pinned(con, "windows", "release", b.tag)
    assert f"bld:o2:{rel.tag}" in buttons(S.build_published(rel))
    press(ctx, "bld:br:windows:release:0")
    assert "· Deep" in ctx.shower.shown[-1].html
    builds.configure(con, rel.id, None, "", rollout=10)
    press(ctx, "bld:br:windows:release:0")
    assert "часть людей" in ctx.shower.shown[-1].html
    press(ctx, f"bld:o2:{rel.tag}")
    assert "Разослать всем" in "".join(x.text for row in ctx.shower.shown[-1].kb for x in row)
    press(ctx, "bld:br:windows:release:0")
    assert "· Deep" not in ctx.shower.shown[-1].html and "часть людей" not in ctx.shower.shown[-1].html


def test_deep_release_from_github_path_keeps_deep(ctx, con):
    b = beta(ctx, con)
    legacy_limited(ctx, con, b)
    press(ctx, f"bld:pub:{b.tag}")                                                  # перевыпуск с GitHub
    assert builds.pinned(con, "windows", "release", b.tag).deep is True


def test_deep_cast_of_partial_build_is_limited_to_people_who_see_it(ctx, con, monkeypatch):
    sent = capture(monkeypatch)
    b = beta(ctx, con)
    gold, silver = deep_user(con, "gold"), deep_user(con, "silver")
    lev = tg(con, "lev", 701)
    press(ctx, f"bld:r2:{b.tag}")
    rel = builds.pinned(con, "windows", "release", b.tag)
    builds.configure(con, rel.id, [gold, lev], "")                                  # людям: gold и lev; silver — Deep, но не из списка
    press(ctx, f"bld:castd:{rel.id}")
    press(ctx, confirmation(ctx.shower.shown[-1]))
    assert sent[-1][1] == [gold] and silver not in sent[-1][1]


def test_promote_deep_of_public_release_is_explained(ctx, con):
    b = beta(ctx, con)
    press(ctx, f"bld:r2:{b.tag}")
    press(ctx, f"bld:d2:{b.tag}")
    assert f"bld:d2:{b.tag}" not in buttons(ctx.shower.shown[-1]) and builds.pinned(con, "windows", "release", b.tag).deep is False
