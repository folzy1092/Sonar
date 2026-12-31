from asyncio import run

import pytest

from sonar.bot import screens as S
from sonar.builds import Build
from sonar.config import Settings
from sonar.releases import ReleaseError, Releases, check_url, parse_targets, version_from_url, visible_to

WIN = "https://github.com/folzy1092/Sonar/releases/download/windows-v0.1.42/Sonar-setup.exe"
IPA = "https://github.com/folzy1092/Sonar/releases/download/ios-build-229/Sonar.ipa"


@pytest.fixture
def rels(con):
    return Releases(con)


@pytest.fixture
def users(acc):
    a = run(acc.register("folzy", "password1", tg_id=111111))
    b = run(acc.register("tester", "password1", tg_id=222222))
    c = run(acc.register("noTg", "password1"))
    return a, b, c


def test_parse_targets_normalizes_every_kind():
    assert parse_targets("@Folzy, tester #104634\n123456789 @folzy") == ["u:folzy", "l:tester", "n:104634", "tg:123456789"]
    assert parse_targets("  ") == []


def test_url_and_version_from_url():
    assert version_from_url(WIN) == "windows-v0.1.42"
    assert version_from_url("https://github.com/folzy1092/Sonar/releases/download/ios-latest/Sonar.ipa") is None
    assert version_from_url("https://github.com/folzy1092/Sonar/releases/tag/ios-build-229") == "ios-build-229"
    with pytest.raises(ReleaseError):
        check_url("http://example.com/x.exe")
    with pytest.raises(ReleaseError):
        check_url("не ссылка")


def test_newest_visible_release_wins(rels, users):
    folzy, tester, _ = users
    old = rels.add("ios", "", IPA, audience="all")
    beta = rels.add("ios", "build 230", IPA.replace("229", "230"), audience="only", targets=["u:tester"])
    assert old.version == "ios-build-229"
    assert rels.current("ios", tester).id == beta.id          # тестер видит бету
    assert rels.current("ios", folzy).id == old.id            # остальные — прошлую проверенную
    assert rels.current("ios", None).id == old.id
    assert rels.current("windows", folzy) is None             # своей версии нет — общая ссылка


def test_except_hides_from_listed(rels, users):
    folzy, tester, _ = users
    r = rels.add("windows", "0.1.42", WIN, audience="except", targets=[f"tg:{tester.tg_id}"])
    assert visible_to(r, folzy) and not visible_to(r, tester)


def test_deactivate_and_recipients(rels, users):
    folzy, tester, no_tg = users
    r = rels.add("windows", "0.1.42", WIN, audience="only", targets=[f"n:{folzy.number}", "l:notg"])
    assert [u.login for u in rels.recipients(r)] == ["folzy"]   # без Telegram алерт не получить
    r = rels.set_active(r.id, False)
    assert rels.current("windows", folzy) is None and rels.recipients(r) == []


def test_list_audience_needs_targets(rels):
    with pytest.raises(ReleaseError):
        rels.add("ios", "x", IPA, audience="only", targets=[])


def test_screens_render(rels, users):
    folzy, _, _ = users
    s = Settings()
    r = rels.add("ios", "build 229", IPA, notes="Текст песни", audience="only", targets=["u:folzy", "#1"])
    for screen in [S.versions(s), S.versions(s, None, owner=True), S.rel_admin({"windows": None, "ios": r}, s),
                   S.rel_ask_url("ios"), S.rel_ask_version("ios", "ios-build-229"), S.rel_ask_notes(), S.rel_ask_audience(),
                   S.rel_ask_targets("only"), S.rel_list("ios", [r]), S.rel_item(r, 1), S.rel_alert(r),
                   S.rel_confirm({"platform": "ios", "version": "b", "url": IPA, "audience": "except", "targets": ["u:x"]})]:
        assert screen.html and all(len(b.cb or "") <= 64 for row in screen.kb for b in row)
    kb = S.versions(s).kb[0]
    assert kb[1].url == s.download_url_ios and kb[0].url == s.download_url   # кнопки — файлы с сайта, не закреплённая ссылка


def test_versions_android_only_with_current_build():
    s = Settings()
    build = Build(id=1, platform="android", channel="release", tag="android-build-14", version="0.1.0", build=14,
                  notes={}, signature=None, file="Sonar.apk", size=1, sha256="test", published_at=0,
                  published_by="test", revoked=False)
    without = S.versions(s, {"windows": None, "ios": None, "android": None})
    assert [b.text for b in without.kb[0]] == ["Windows", "iPhone"]       # APK не выпущен — ссылка дала бы 404
    assert "Android: скачай APK" not in without.html and "Android: ещё не выпущено" in without.html
    assert S.versions(s).kb[0] == without.kb[0]
    with_android = S.versions(s, {"windows": None, "ios": None, "android": build})
    apk = with_android.kb[0][2]
    assert apk.text == "Android" and apk.url == "https://try-sonar.ru/downloads/release/Sonar.apk"
    assert "Android: скачай APK" in with_android.html and "Android: <b>0.1.0</b> (14)" in with_android.html



def test_custom_android_link_does_not_bypass_release_gate():
    custom = "https://downloads.example.test/Sonar.apk"
    s = Settings(download_url_android=custom)
    build = Build(id=1, platform="android", channel="release", tag="android-build-14", version="0.1.0", build=14,
                  notes={}, signature=None, file="Sonar.apk", size=1, sha256="test", published_at=0,
                  published_by="test", revoked=False)
    assert all(button.url != custom for row in S.versions(s).kb for button in row)
    assert S.versions(s, {"android": build}).kb[0][2].url == custom


def test_android_is_a_release_platform(rels):
    s = Settings()
    apk = "https://github.com/folzy1092/Sonar/releases/download/android-build-300/Sonar.apk"
    r = rels.add("android", "", apk)
    assert r.version == "android-build-300" and r.platform_name == "Android"
    assert version_from_url("https://github.com/folzy1092/Sonar/releases/download/android-latest/Sonar.apk") is None
    screen = S.rel_admin({"windows": None, "ios": None, "android": r}, s)
    assert "Android</b>: android-build-300" in screen.html
    assert [b.cb for row in screen.kb[:2] for b in row if "android" in (b.cb or "")] == ["rel:new:android", "rel:list:android"]


def _admin_rows(screen) -> dict[str, str]:
    lines = screen.html.split("<b>")[1:]
    return {ln.split("</b>")[0]: ln.split("</b>: ", 1)[1].split("\n")[0].removesuffix("</blockquote>") for ln in lines if "</b>: " in ln}


def test_rel_admin_shows_general_link_only_when_build_is_published(rels):
    from types import SimpleNamespace
    s = Settings()
    pinned = rels.add("ios", "build 229", IPA)
    build = SimpleNamespace(version="0.1.0", build=14)
    screen = S.rel_admin({"windows": None, "ios": pinned, "android": None}, s, {"windows": build, "ios": None, "android": None})
    rows = _admin_rows(screen)
    assert rows["Windows"] == f"общая ссылка ({s.download_url})"      # релиза нет, но сборка выпущена
    assert rows["iOS"] == "build 229 · всем"   # закреплённый релиз важнее
    assert rows["Android"] == "нет сборки"                               # ни релиза, ни сборки — без выдуманной ссылки
    assert "Sonar.apk" not in screen.html


def test_rel_admin_without_published_info_never_invents_a_link():
    s = Settings()
    screen = S.rel_admin({"windows": None, "ios": None, "android": None}, s)
    assert _admin_rows(screen) == {"Windows": "нет сборки", "iOS": "нет сборки", "Android": "нет сборки", "macOS": "нет публичной сборки с проверенным DMG"}
    assert "downloads/release" not in screen.html


def test_rel_admin_screen_reads_published_builds_from_db(con, rels):
    from types import SimpleNamespace
    from sonar.bot import handlers as H
    con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at,"
                " published_by) VALUES ('android', 'release', 'android-build-1', '0.1.0', '{}', 'f', 1, 'x', 1000, 'folzy')")
    ctx = SimpleNamespace(accounts=SimpleNamespace(con=con), releases=rels, settings=Settings())
    rows = _admin_rows(H.rel_admin_screen(ctx))
    assert rows["Android"] == "общая ссылка (https://try-sonar.ru/downloads/release/Sonar.apk)"
    assert rows["Windows"] == rows["iOS"] == "нет сборки"
    rels.add("windows", "", WIN)
    assert _admin_rows(H.rel_admin_screen(ctx))["Windows"].startswith("windows-v0.1.42")
    rels.add("windows", "restricted", WIN, audience="except", targets=["l:foo"])
    assert _admin_rows(H.rel_admin_screen(ctx))["Windows"].startswith("windows-v0.1.42")
    rels.add("macos", "1.2.0", "https://downloads.example.test/Sonar.dmg")
    screen = H.rel_admin_screen(ctx)
    assert _admin_rows(screen)["macOS"] == "нет публичной сборки с проверенным DMG"
    assert "https://downloads.example.test/Sonar.dmg" not in screen.html
    assert "/downloads/release/Sonar.dmg" not in screen.html


def test_post_template_fixed_four_platform_order():
    from sonar.posts import Draft
    apk = "https://try-sonar.ru/downloads/release/Sonar.apk"
    dmg = "https://downloads.example.test/Sonar.dmg"
    d = Draft(chat_id=1, message_id=5, buttons=[["x", WIN]])
    d.set_template(WIN, dmg, apk, IPA)
    assert d.buttons == [["Windows", WIN], ["Mac", dmg], ["Android", apk], ["iPhone", IPA]]
    assert d.footer is True and [len(r) for r in d.rows()] == [2, 2]
    assert Draft.of(d.dump()) == d
    saved = d.dump()
    with pytest.raises(ReleaseError):
        d.set_template(WIN, "https://foo.test/Sonar.app.tar.gz", apk, IPA)
    assert d.dump() == saved
    s = Settings()
    builder = S.post_builder(Draft(message_id=2), s.channel).kb
    presets = [[b.text for b in row] for row in builder if row and row[0].cb.startswith("post:preset:")]
    assert presets == [["+ Windows", "+ Mac"], ["+ Android", "+ iPhone"]]


def test_mac_release_owner_only_dmg_link_and_public_lookup(rels):
    dmg = "https://downloads.example.test/Sonar.dmg"
    r = rels.add("macos", "1.2.0", dmg)
    assert r.platform_name == "Mac"
    for audience in ("only", "except"):
        rels.add("macos", audience, dmg.replace(".dmg", "-private.dmg"), audience=audience, targets=["l:test"])
    assert rels.current_public("macos").id == r.id
    rels.set_active(r.id, False)
    assert rels.current_public("macos") is None
    with pytest.raises(ReleaseError):
        rels.add("macos", "1.2.0", "https://downloads.example.test/Sonar.app.tar.gz")
    # Legacy pins remain manageable but do not produce a public installer without a verified release.
    controls = S.rel_admin({"macos": r}, Settings())
    assert any(b.cb == "rel:new:macos" for row in controls.kb for b in row)
    assert any(b.cb == "rel:list:macos" for row in controls.kb for b in row)
    assert "DMG" in S.rel_ask_url("macos").html
    assert all(b.text != "Mac" for row in S.versions(Settings()).kb for b in row)


def test_post_draft_rows_and_presets():
    from sonar.posts import Draft
    d = Draft(chat_id=1, message_id=5)
    d.add("Windows", WIN)
    d.add("iPhone", IPA)
    d.add("как запустить…", "https://t.me/SonarUpdates/1")
    assert [len(r) for r in d.rows()] == [2, 1]
    d.cycle_row()
    assert [len(r) for r in d.rows()] == [3]
    with pytest.raises(ReleaseError):
        d.add("x", "ftp://bad")
    d.pop()
    assert Draft.of(d.dump()) == d
    s = Settings()
    for screen in [S.post_ask(s.channel), S.post_builder(d, s.channel), S.post_builder(Draft(), s.channel),
                   S.post_ask_button_text(), S.post_ask_button_url("Windows"), S.post_confirm(s.channel, 2)]:
        assert screen.html and all(len(b.cb or "") <= 64 for row in screen.kb for b in row)


# ---- «Что нового» целиком: лимит и разбор поста в подтверждении ----

OWNER_POST = """Sonar 2.4.0

Новый плеер
Теперь плеер сворачивается в мини-режим, а очередь открывается свайпом.

Друзья
- Профиль друга открывается с главной
- Видно, что он слушает сейчас

Добавлено:
- Мини-плеер
- Свайп очереди
- Статистика за год
- Экспорт лайков

Исправлено:
- Крэш при пустой очереди
"""


def test_owner_post_sections_and_title_not_an_item():
    from sonar.builds import split_notes
    parts = split_notes(OWNER_POST)
    assert parts["added"] == ["Мини-плеер", "Свайп очереди", "Статистика за год", "Экспорт лайков"]
    assert parts["fixed"] == ["Крэш при пустой очереди"]
    assert [i.split(":")[0] for i in parts["changed"]] == ["Новый плеер", "Друзья"]
    assert "Видно, что он слушает сейчас" in parts["changed"][1]           # пункты тематического блока не потеряны
    assert not any("2.4.0" in i for items in parts.values() for i in items)  # «Sonar 2.4.0» — название поста


def test_rel_confirm_shows_parsed_notes():
    d = {"platform": "ios", "version": "2.4.0", "url": IPA, "audience": "all", "targets": [], "notes": OWNER_POST}
    html = S.rel_confirm(d).html
    assert "<b>Добавлено</b>: 4" in html and "и ещё 1" in html            # показаны первые три, остальное числом
    assert "<b>Изменено</b>: 2" in html and "<b>Исправлено</b>: 1" in html and "Удалено" not in html
    assert "Мини-плеер" in html and "Экспорт лайков" not in html and "Sonar 2.4.0" not in html
    assert "Разделов нет" not in html and "—" not in html


def test_rel_confirm_without_section_titles_says_so():
    d = {"platform": "ios", "version": "b", "url": IPA, "audience": "all", "targets": [], "notes": "- Новый экран\n- Быстрее поиск"}
    html = S.rel_confirm(d).html
    assert "Разделов нет, пункты пойдут в «Изменено»" in html and "Новый экран" in html


def test_rel_confirm_long_post_fits_telegram(rels):
    long_post = "Добавлено:\n" + "\n".join(f"- Пункт номер {i} " + "очень длинный текст " * 10 for i in range(60))
    saved = rels.add("ios", "2.4.0", IPA, notes=long_post)
    assert len(saved.notes) == 4000                                       # не 1500
    for screen in (S.rel_confirm({"platform": "ios", "version": "v" * 60, "url": IPA, "audience": "all", "targets": [],
                                  "notes": saved.notes}), S.rel_item(saved, 1), S.rel_alert(saved)):
        assert len(screen.html) < 4096


def test_alert_and_item_show_notes_by_sections(rels):
    saved = rels.add("ios", "2.4.0", IPA, notes=OWNER_POST)
    for html in (S.rel_alert(saved).html, S.rel_item(saved, 1).html):
        assert "<b>Добавлено</b>\n• Мини-плеер\n• Свайп очереди\n• Статистика за год\n• Экспорт лайков" in html
        assert "<b>Изменено</b>\n• Новый плеер: Теперь" in html and "<b>Исправлено</b>\n• Крэш при пустой очереди" in html
        assert "Удалено" not in html and "Sonar 2.4.0\n" not in html and "Добавлено:" not in html   # не сырой текст
        assert html.index("Добавлено") < html.index("Изменено") < html.index("Исправлено")


def test_alert_without_items_keeps_raw_text(rels):
    saved = rels.add("ios", "2.4.0", IPA, notes="Sonar 2.4.0")        # одно название поста: пунктов нет
    assert "Sonar 2.4.0" in S.rel_alert(saved).html.split("</b>", 2)[-1]


def test_alert_long_post_with_sections_fits_telegram(rels):
    post = ("Добавлено:\n" + "\n".join(f"- Новая штука номер {i} " + "подробное описание " * 8 for i in range(40))
            + "\n\nИсправлено:\n" + "\n".join(f"- Починили {i} " + "ещё один длинный текст " * 8 for i in range(40)))
    saved = rels.add("ios", "v" * 60, IPA, notes=post)
    for screen in (S.rel_alert(saved), S.rel_item(saved, 1)):
        assert len(screen.html) < 4096 and "…" in screen.html


def test_rel_item_clips_long_url(rels):
    saved = rels.add("ios", "2.4.0", IPA + "?" + "a" * 800, notes=OWNER_POST)
    html = S.rel_item(saved, 1).html
    assert "a" * 301 not in html and len(html) < 4096
    long_notes = rels.add("ios", "2.5.0", IPA + "?" + "a" * 800, notes="Добавлено:\n" + "\n".join(f"- Пункт {i} " + "текст " * 40 for i in range(40)))
    assert len(S.rel_item(long_notes, 1).html) < 4096


def test_post_callback_feedback_is_visible_after_generic_ack(monkeypatch):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from sonar.bot import handlers  # noqa: F401 - preserve router registration order
    from sonar.bot import h_releases as H
    from sonar.posts import Draft

    original = Draft(message_id=7, buttons=[["existing", WIN]])
    data = {"post": original.dump()}
    state = SimpleNamespace(get_data=AsyncMock(return_value=data), update_data=AsyncMock(),
                            set_state=AsyncMock())
    q = SimpleNamespace(from_user=SimpleNamespace(id=1), message=object(), answer=AsyncMock())
    ctx = SimpleNamespace(is_owner=lambda _: True, settings=Settings(), shower=SimpleNamespace(edit=AsyncMock()))
    urls = {"windows": WIN, "macos": None, "android": None, "ios": IPA}
    monkeypatch.setattr(H, "published_url", lambda ctx, platform: urls[platform])

    for action, expected in (("preset:macos", "Нет публичной ссылки: Mac."),
                             ("template", "Нет публичной ссылки: Mac, Android.")):
        run(H.post_button(q, action, state, ctx))
        screen = ctx.shower.edit.call_args.args[1]
        assert expected in screen.html and "DMG" in screen.html
        assert "Черновик сохранен" in screen.html
        assert state.update_data.call_args.kwargs["post"] == original.dump()
        q.answer.assert_not_awaited()  # the router has already acknowledged the callback

    urls.update(macos="https://downloads.example.test/Sonar.dmg",
                android="https://downloads.example.test/Sonar.apk")
    run(H.post_button(q, "template", state, ctx))
    result = Draft.of(state.update_data.call_args.kwargs["post"])
    assert [[name for name, _ in row] for row in result.rows()] == [["Windows", "Mac"], ["Android", "iPhone"]]
    assert "Шаблон применён" in ctx.shower.edit.call_args.args[1].html

    run(H.post_button(q, "preset:macos", state, ctx))
    assert "Кнопка Mac добавлена" in ctx.shower.edit.call_args.args[1].html
    assert Draft.of(state.update_data.call_args.kwargs["post"]).buttons[-1] == ["Mac", urls["macos"]]
