from asyncio import run

import pytest

from sonar.bot import screens as S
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
    from types import SimpleNamespace
    s = Settings()
    build = SimpleNamespace(version="0.1.0", build=14, notes_for=lambda lang: "")
    without = S.versions(s, {"windows": None, "ios": None, "android": None})
    assert [b.text for b in without.kb[0]] == ["Windows", "iPhone"]       # APK не выпущен — ссылка дала бы 404
    assert "Android: скачай APK" not in without.html and "Android: ещё не выпущено" in without.html
    assert S.versions(s).kb[0] == without.kb[0]
    with_android = S.versions(s, {"windows": None, "ios": None, "android": build})
    apk = with_android.kb[0][2]
    assert apk.text == "Android" and apk.url == "https://try-sonar.ru/downloads/release/Sonar.apk"
    assert "Android: скачай APK" in with_android.html and "Android: <b>0.1.0</b> (14)" in with_android.html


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
    assert _admin_rows(screen) == {"Windows": "нет сборки", "iOS": "нет сборки", "Android": "нет сборки"}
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


def test_post_template_has_android_button():
    from sonar.posts import Draft
    apk = "https://try-sonar.ru/downloads/release/Sonar.apk"
    d = Draft(chat_id=1, message_id=5, buttons=[["x", WIN]])
    d.set_template(WIN, IPA, apk)
    assert d.buttons == [["Windows", WIN], ["iPhone", IPA], ["Android", apk]]
    assert d.footer is True and [len(r) for r in d.rows()] == [3]
    assert Draft.of(d.dump()) == d
    old = Draft()
    old.set_template(WIN, IPA)                                           # старый вызов без Android не ломается
    assert [b[0] for b in old.buttons] == ["Windows", "iPhone"] and old.per_row == 2
    s = Settings()
    builder = [b for row in S.post_builder(Draft(message_id=2), s.channel).kb for b in row]
    android = [b for b in builder if b.cb == "post:preset:android"]
    assert len(android) == 1 and android[0].text == "+ Android" and android[0].icon == "logo_android"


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
