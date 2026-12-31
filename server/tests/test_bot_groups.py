"""Бот в группах и шаблон кнопок под постами канала (решение владельца 2026-12-06)."""

import asyncio
import json
import pytest
from types import SimpleNamespace

from tests._botme import bot_me
from aiogram.types import Chat, Message, Update, User

from sonar.bot import handlers as H
from sonar.bot import screens as S
from sonar.config import Settings
from sonar.db import connect
from sonar.posts import Draft
from sonar.releases import Releases

CHAT = "https://t.me/sonarchat"
DMG = "https://try-sonar.ru/downloads/release/Sonar.dmg"
LEGACY_DMG = "https://downloads.example.test/Sonar.dmg"


@pytest.fixture(autouse=True)
def verified_mac_fixture(monkeypatch):
    """Mock only the separately tested installer cache boundary; channel checks remain actual DB reads."""
    from sonar import builds
    def verified(con, data_dir):
        table = con.execute("SELECT 1 FROM sqlite_temp_master WHERE name='verified_mac_fixture'").fetchone()
        if table is None:
            return None
        b = builds.current(con, "macos", "release")
        return b if b is not None and b.channel == "release" else None
    monkeypatch.setattr(builds, "public_macos_installer", verified)


class Shower:
    def __init__(self):
        self.shown = []
        self.edited = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append((chat_id, screen, reply_to))

    async def edit(self, msg, screen):
        self.edited.append(screen)


class Bot:
    def __init__(self):
        self.copied = []
        self.sent = []

    async def copy_message(self, to, from_chat, message_id, **kw):
        self.copied.append((to, message_id, kw))
        return SimpleNamespace(message_id=1)

    async def send_message(self, to, text, **kw):
        self.sent.append((to, text, kw))
        return SimpleNamespace(message_id=2)


class State:
    def __init__(self, post=None):
        self.data = {"post": post} if post else {}

    async def get_data(self):
        return dict(self.data)

    async def update_data(self, **kw):
        self.data.update(kw)

    async def set_state(self, s):
        pass


class Query:
    def __init__(self, owner=1):
        self.from_user = SimpleNamespace(id=owner)
        self.message = SimpleNamespace(chat=SimpleNamespace(id=owner))
        self.answers = []
        self.alerts = []

    async def answer(self, text="", show_alert=False):
        self.answers.append(text)
        if show_alert:
            self.alerts.append(text)


def ctx(chat_url=CHAT, con=None, android_build=False, macos_build=False, macos_installer=False, standard_builds=False, macos_verified=False):
    """Фикстуры каналов локальны: DMG на фиктивном хосте, готовый публичный APK в памяти."""
    con = con or connect(":memory:")
    if android_build:
        con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at,"
                    " published_by) VALUES ('android', 'release', 'android-build-1', '0.1.0', '{}', 'f', 1, 'x', 1000,"
                    " 'folzy')")
    if macos_build:
        con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at,"
                    " published_by) VALUES ('macos', 'release', 'macos-v1.2.0+1', '1.2.0+1', '{}', 'f', 1, 'x', 1000,"
                    " 'folzy')")
    if standard_builds:
        for platform, tag, version in (("windows", "windows-v1.2.0+1", "1.2.0+1"), ("ios", "ios-build-1", "1.2.0")):
            con.execute("INSERT INTO builds (platform, channel, tag, version, notes_json, file, size, sha256, published_at,"
                        " published_by) VALUES (?, 'release', ?, ?, '{}', 'f', 1, 'x', 1000, 'folzy')",
                        (platform, tag, version))
    rels = Releases(con)
    if macos_installer:
        rels.add("macos", "1.2.0", LEGACY_DMG)
    if macos_verified:
        con.execute("CREATE TEMP TABLE verified_mac_fixture (ok INTEGER)")
    s = Settings(owner_tg_id=1, chat_url=chat_url)
    return SimpleNamespace(settings=s, shower=Shower(), bot=Bot(), bot_username="SonarMusicApp", releases=rels,
                           accounts=SimpleNamespace(con=con), is_owner=lambda tg: tg == 1)


def run_post(c, action, post):
    st, q = State(post.dump()), Query()
    asyncio.run(H.post_button(q, action, st, c))
    return Draft.of(st.data["post"]), q


def buttons(screen):
    return [b for row in screen.kb for b in row]


# ---- /start и /status в группах ----

def test_group_start_screen_has_open_bot_button_and_no_menu():
    scr = S.group_start("SonarMusicApp")
    assert scr.html == "Я работаю в личных сообщениях"
    [btn] = buttons(scr)
    assert btn.text == "Открыть бота" and btn.url == "https://t.me/SonarMusicApp?start="
    assert scr.banner is None


def test_cmd_start_group_replies_with_button_to_the_message():
    c = ctx()
    msg = SimpleNamespace(chat=SimpleNamespace(id=-100, type="supergroup"), message_id=7)
    asyncio.run(H.cmd_start_group(msg, c))
    chat_id, screen, reply_to = c.shower.shown[-1]
    assert (chat_id, reply_to) == (-100, 7)
    assert screen.html == "Я работаю в личных сообщениях" and buttons(screen)[0].url.startswith("https://t.me/SonarMusicApp")


HIT: list[str] = []


def feed(text, chat_type, monkeypatch):
    """Прогоняет `text` через роутер бота. Возвращает имя сработавшего обработчика."""
    hit = HIT
    hit.clear()

    async def fake(name, *a, **kw):
        HIT.append(name)

    for ob in H.router.message.handlers:
        name = getattr(ob.callback, "__name__", "")
        if name in ("cmd_start", "cmd_start_group", "cmd_status") and not getattr(ob.callback, "_probe", False):
            probe = (lambda n: lambda *a, **kw: fake(n))(name)
            probe.__name__, probe._probe = name, True
            monkeypatch.setattr(ob, "callback", probe)
    chat = Chat(id=-100 if chat_type != "private" else 5, type=chat_type)
    n = len(text.split()[0])
    msg = Message(message_id=1, date=0, chat=chat, from_user=User(id=5, is_bot=False, first_name="x"), text=text,
                  entities=[{"type": "bot_command", "offset": 0, "length": n}])
    async def go():
        from aiogram import Bot
        b = Bot("1:AAA")
        b._me = bot_me()
        await H.router.propagate_event("message", msg, bot=b, ctx=ctx(), state=State(), event_update=Update(update_id=1, message=msg))
        await b.session.close()

    asyncio.run(go())
    return list(hit)


def test_router_start_in_group_and_in_private(monkeypatch):
    assert feed("/start", "supergroup", monkeypatch) == ["cmd_start_group"]
    assert feed("/start@SonarMusicApp", "group", monkeypatch) == ["cmd_start_group"]


def test_router_start_in_private_is_unchanged(monkeypatch):
    assert feed("/start", "private", monkeypatch) == ["cmd_start"]
    assert feed("/start link_abc", "private", monkeypatch) == ["cmd_start"]


def test_router_status_works_in_group_with_mention(monkeypatch):
    assert feed("/status", "supergroup", monkeypatch) == ["cmd_status"]
    assert feed("/status@SonarMusicApp", "supergroup", monkeypatch) == ["cmd_status"]


class StatusStub:
    def __init__(self):
        self.seen = []

    async def current(self, max_age_s):
        self.seen.append(max_age_s)
        return {}

    def uptime(self):
        return 99.9

    def never_ok(self):
        return set()


def status_ctx(st):
    c = ctx()
    c.status = st
    c.accounts = SimpleNamespace(listening_now=lambda: 0, users_count=lambda: 3, listeners_24h=lambda: 1)
    return c


def test_status_in_group_is_public_view_without_owner_details():
    st = StatusStub()
    seen = st.seen

    c = status_ctx(st)
    H._status_group_last.clear()
    msg = SimpleNamespace(chat=SimpleNamespace(id=-100, type="supergroup"), message_id=7, from_user=SimpleNamespace(id=1))
    asyncio.run(H.cmd_status(msg, c))
    _, screen, reply_to = c.shower.shown[-1]
    assert reply_to == 7 and "Хранилище" not in screen.html and "lrclib" not in screen.html
    asyncio.run(H.status_screen(c, 1, fresh=True, group=True))
    assert seen[-1] == 60       # из группы проверки не форсируем
    private = asyncio.run(H.status_screen(c, 1))
    assert "Хранилище" in private.html


def test_public_status_route_distinguishes_server_checks_from_client_connectivity():
    from sonar.status import DOWN, OK, Item

    class Samples(StatusStub):
        samples = {}

        async def current(self, max_age_s):
            return self.samples

        def never_ok(self):
            return {k for k, item in self.samples.items() if item.state != OK}

    st = Samples()
    c = status_ctx(st)

    def shown(**samples):
        st.samples = {k: Item(k, value) for k, value in samples.items()}
        return asyncio.run(H.status_screen(c, 5, group=True)).html

    assert "Нет данных о состоянии Sonar" in shown()
    assert "VPN" in shown(main=OK, bot=OK)
    down = shown(main=DOWN, bot=OK)
    assert "Сбой: Основной" in down and "VPN" not in down
    for sample in (dict(main=OK, bot=DOWN), dict(main=OK, bot=OK, soundcloud=DOWN)):
        partial = shown(**sample)
        assert "с перебоями" in partial and "VPN" not in partial


def test_second_status_in_same_group_within_45s_is_ignored(monkeypatch):
    H._status_group_last.clear()
    now = [1000.0]
    monkeypatch.setattr(H.time, "monotonic", lambda: now[0])
    c = status_ctx(StatusStub())

    def send(chat_id, chat_type="supergroup"):
        msg = SimpleNamespace(chat=SimpleNamespace(id=chat_id, type=chat_type), message_id=7, from_user=SimpleNamespace(id=5))
        asyncio.run(H.cmd_status(msg, c))

    send(-100)
    now[0] += 44
    send(-100)
    assert len(c.shower.shown) == 1             # второй за 45 с молча проигнорирован
    send(-200)
    assert len(c.shower.shown) == 2             # другая группа — свой счётчик
    now[0] += 2
    send(-100)
    assert len(c.shower.shown) == 3             # прошло больше 45 с
    send(5, "private")
    send(5, "private")
    assert len(c.shower.shown) == 5             # в личке лимита нет


def test_only_owner_in_private_forces_fresh_status():
    st = StatusStub()
    c = status_ctx(st)
    asyncio.run(H.status_screen(c, 1, fresh=True))
    assert st.seen[-1] == 0                      # владелец, личка
    asyncio.run(H.status_screen(c, 5, fresh=True))
    assert st.seen[-1] == 60                     # не владелец — кэш
    asyncio.run(H.status_screen(c, 1, fresh=True, group=True))
    assert st.seen[-1] == 60                     # владелец в группе — тоже кэш
    asyncio.run(H.status_screen(c, 1))
    assert st.seen[-1] == 60                     # без «Обновить» — кэш


# ---- шаблон и подвал поста ----

def test_template_sets_download_buttons_and_turns_on_footer():
    c = ctx(android_build=True, macos_build=True, macos_verified=True, standard_builds=True)
    d, q = run_post(c, "template", Draft(chat_id=1, message_id=2))
    assert [[t for t, _ in row] for row in d.rows()] == [["Windows", "Mac"], ["Android", "iPhone"]]
    assert d.footer is True and q.alerts == []
    markup = H.post_markup(d).inline_keyboard
    assert [[b.text for b in row] for row in markup] == [["Windows", "Mac"], ["Android", "iPhone"]]
    assert [[b.url for b in row] for row in markup] == [
        [c.settings.download_url, DMG], ["https://try-sonar.ru/downloads/release/Sonar.apk", c.settings.download_url_ios]]
    assert all(not b.callback_data for row in markup for b in row)
    # Both preview and publish use the same send_post markup (all traffic mocked).
    asyncio.run(H.send_post(c, 1, d))
    asyncio.run(H.send_post(c, "@fixture", d))
    assert c.bot.copied[0][2]["reply_markup"] == c.bot.copied[1][2]["reply_markup"]


def test_template_without_mac_or_android_keeps_old_draft():
    old = Draft(chat_id=1, message_id=2, buttons=[["Свой", "https://a.ru/x"]], per_row=3)
    for c, missing in ((ctx(standard_builds=True), "Mac, Android"), (ctx(android_build=True, standard_builds=True), "Mac"),
                       (ctx(macos_build=True, macos_verified=True, standard_builds=True), "Android"),
                       (ctx(android_build=True, macos_build=True, standard_builds=True), "Mac"),
                       (ctx(android_build=True, macos_installer=True, standard_builds=True), "Mac"),
                       (ctx(android_build=True, macos_build=True, macos_verified=True), "Windows, iPhone")):
        d, q = run_post(c, "template", old)
        assert d == old and q.alerts == []
        screen = c.shower.edited[-1].html
        assert f"Нет публичной ссылки: {missing}." in screen and "Черновик сохранен" in screen
        if "Mac" in missing:
            assert "проверенным DMG для всех" in screen
        assert c.bot.copied == [] and c.bot.sent == []


def test_template_replaces_old_buttons_and_resets_row_width():
    old = Draft(chat_id=1, message_id=2, buttons=[["Свой", "https://a.ru/x"]], per_row=3)
    d, _ = run_post(ctx(android_build=True, macos_build=True, macos_verified=True, standard_builds=True), "template", old)
    assert len(d.buttons) == 4 and d.per_row == 2


def test_public_post_never_uses_restricted_mac_or_android_release():
    c = ctx(android_build=True, macos_build=True, macos_verified=True, standard_builds=True)
    rels = c.releases
    android = "https://downloads.example.test/public.apk"
    rels.add("android", "1", android)
    rels.add("macos", "1", LEGACY_DMG)
    for platform, path in (("macos", "private.dmg"), ("android", "private.apk")):
        rels.add(platform, "2", f"https://downloads.example.test/only-{path}", audience="only", targets=["l:foo"])
        rels.add(platform, "3", f"https://downloads.example.test/except-{path}", audience="except", targets=["l:foo"])
    d, q = run_post(c, "template", Draft(chat_id=1, message_id=2))
    assert q.alerts == [] and d.buttons[1][1] == DMG and d.buttons[2][1] == android
    assert "private" not in repr(d.buttons)
    c = ctx(android_build=True, macos_build=True, macos_installer=True, standard_builds=True)
    c.releases.add("macos", "3", LEGACY_DMG, audience="except", targets=["l:foo"])
    d, q = run_post(c, "template", Draft(chat_id=1, message_id=2))
    assert not d.buttons and q.alerts == []
    assert "Нет публичной ссылки: Mac." in c.shower.edited[-1].html
    assert "Черновик сохранен" in c.shower.edited[-1].html


def test_mac_dev_or_beta_build_cannot_enable_public_post():
    c = ctx(android_build=True, macos_build=True, macos_verified=True, standard_builds=True)
    for channel in ("dev", "beta"):
        c.accounts.con.execute("UPDATE builds SET channel=? WHERE platform='macos'", (channel,))
        d, q = run_post(c, "template", Draft(chat_id=1, message_id=2))
        assert not d.buttons and q.alerts == []
        assert "Нет публичной ссылки: Mac." in c.shower.edited[-1].html
        assert "Черновик сохранен" in c.shower.edited[-1].html


def test_no_chat_button_preset():
    d, _ = run_post(ctx(), "preset:chat", Draft(chat_id=1, message_id=2))
    assert d.buttons == []
    labels = [b.text for b in buttons(S.post_builder(Draft(message_id=2), "@c", CHAT))]
    assert "+ Чат" not in labels and "Шаблон Sonar" in labels


def test_android_and_mac_preset_handlers():
    d, q = run_post(ctx(android_build=True), "preset:android", Draft(chat_id=1, message_id=2))
    assert d.buttons == [["Android", "https://try-sonar.ru/downloads/release/Sonar.apk"]] and q.alerts == []
    d, q = run_post(ctx(macos_build=True, macos_verified=True), "preset:macos", Draft(chat_id=1, message_id=2))
    assert d.buttons == [["Mac", DMG]] and q.alerts == []
    c = ctx(macos_build=True, macos_installer=True)
    d, q = run_post(c, "preset:macos", Draft(chat_id=1, message_id=2))
    assert not d.buttons and q.alerts == []
    assert "Нет публичной ссылки: Mac." in c.shower.edited[-1].html
    assert "проверенным DMG" in c.shower.edited[-1].html


def test_android_preset_without_build_shows_feedback_and_adds_no_button():
    c = ctx()
    d, q = run_post(c, "preset:android", Draft(chat_id=1, message_id=2))
    assert d.buttons == [] and q.alerts == []
    assert "Нет публичной ссылки: Android." in c.shower.edited[-1].html
    assert "Черновик сохранен" in c.shower.edited[-1].html


def test_post_callback_route_acknowledges_once_and_edits_visible_feedback():
    from sonar.bot.h_buttons import on_button

    original = Draft(chat_id=1, message_id=2, buttons=[["Свой", "https://a.ru/x"]], per_row=3)
    for c, action, expected, success in (
        (ctx(standard_builds=True), "template", "Нет публичной ссылки: Mac, Android.", False),
        (ctx(macos_build=True), "preset:macos", "Нет публичной ссылки: Mac.", False),
        (ctx(android_build=True, macos_build=True, macos_verified=True, standard_builds=True),
         "template", "Шаблон применён", True),
        (ctx(macos_build=True, macos_verified=True), "preset:macos", "Кнопка Mac добавлена.", True),
    ):
        c.accounts.by_tg = lambda _: object()
        st, q = State(original.dump()), Query()
        q.data = f"post:{action}"
        asyncio.run(on_button(q, st, c))
        assert q.answers == [""] and q.alerts == []  # generic ACK, no lost second answer
        assert len(c.shower.edited) == 1 and expected in c.shower.edited[0].html
        result = Draft.of(st.data["post"])
        if not success:
            assert result == original and "Черновик сохранен" in c.shower.edited[0].html
        elif action == "template":
            assert [[name for name, _ in row] for row in result.rows()] == [["Windows", "Mac"], ["Android", "iPhone"]]
        else:
            assert result.buttons[-1] == ["Mac", DMG]
        assert not c.bot.copied and not c.bot.sent


def test_windows_and_ios_presets_keep_settings_link_without_build():
    d, q = run_post(ctx(), "preset:windows", Draft(chat_id=1, message_id=2))
    assert len(d.buttons) == 1 and q.alerts == []


def test_footer_toggle_and_builder_label():
    d, _ = run_post(ctx(), "footer", Draft(chat_id=1, message_id=2))
    assert d.footer is True
    assert "Подвал: вкл" in [b.text for b in buttons(S.post_builder(d, "@c"))]
    d, _ = run_post(ctx(), "footer", d)
    assert d.footer is False


def test_footer_lines_without_emoji():
    f = H.post_footer(ctx())
    assert "tg-emoji" not in f
    lines = f.split(chr(10))
    assert lines[1:] == ["bot: @SonarMusicApp", 'site: <a href="https://try-sonar.ru">try-sonar.ru</a>',
                         '<a href="https://t.me/SonarMusicApp?start=report">Отправить баг или идею</a>']
    assert lines[0].startswith("chat: ")
    assert not H.post_footer(ctx(None)).startswith("chat:")


def test_footer_chat_handle_or_invite_link():
    assert H._tg_handle("https://t.me/sonarchat") == "@sonarchat"
    assert H._tg_handle("https://t.me/+AbCdEf123") is None
    assert H._tg_handle("https://t.me/joinchat/AbCdEf") is None
    assert H.post_footer(ctx("https://t.me/sonarchat")).split(chr(10))[0] == "chat: @sonarchat"
    assert 'chat: <a href="https://t.me/+AbC">click</a>' in H.post_footer(ctx("https://t.me/+AbC"))


def test_footer_is_appended_to_text_post_and_same_in_preview():
    c = ctx()
    d = Draft(chat_id=1, message_id=2, html="<b>Привет</b>", is_text=True, footer=True)
    asyncio.run(H.send_post(c, "@chan", d))
    asyncio.run(H.send_post(c, 99, d))
    (to, text, kw), (_, preview, _) = c.bot.sent
    assert to == "@chan" and text == preview
    assert text.startswith("<b>Привет</b>\n\n") and text.endswith(H.post_footer(c)) and kw["parse_mode"] == "HTML"
    assert c.bot.copied == []


def test_footer_goes_to_caption_of_media_post_and_without_footer_copy_is_untouched():
    c = ctx()
    d = Draft(chat_id=1, message_id=2, html="Подпись", footer=True)
    asyncio.run(H.send_post(c, "@chan", d))
    _, _, kw = c.bot.copied[-1]
    assert kw["caption"] == "Подпись\n\n" + H.post_footer(c) and kw["parse_mode"] == "HTML"
    d.footer = False
    asyncio.run(H.send_post(c, "@chan", d))
    assert "caption" not in c.bot.copied[-1][2] and c.bot.sent == []


def test_media_without_caption_gets_footer_only():
    c = ctx()
    asyncio.run(H.send_post(c, "@chan", Draft(chat_id=1, message_id=2, footer=True)))
    assert c.bot.copied[-1][2]["caption"] == H.post_footer(c)


def test_text_post_with_footer_has_link_preview_disabled_by_default():
    c = ctx()
    asyncio.run(H.send_post(c, "@chan", Draft(chat_id=1, message_id=2, html="Привет", is_text=True, footer=True)))
    assert c.bot.sent[-1][2]["link_preview_options"].is_disabled is True


def test_text_post_with_footer_keeps_saved_link_preview():
    c = ctx()
    d = Draft(chat_id=1, message_id=2, html="Привет", is_text=True, footer=True,
              link_preview={"url": "https://a.ru/x", "prefer_large_media": True})
    asyncio.run(H.send_post(c, "@chan", Draft.of(d.dump())))
    lp = c.bot.sent[-1][2]["link_preview_options"]
    assert lp.url == "https://a.ru/x" and lp.prefer_large_media is True and lp.is_disabled is not True


def test_post_message_saves_link_preview_of_source_message():
    from aiogram.types import LinkPreviewOptions
    saved = []

    class Shown:
        async def send(self, chat_id, screen, reply_to=None):
            saved.append(screen)

    c = ctx()
    c.shower = Shown()

    def run(opts):
        st = State()
        msg = SimpleNamespace(from_user=SimpleNamespace(id=1), chat=SimpleNamespace(id=1), message_id=3, html_text="т",
                              text="т", link_preview_options=opts)
        asyncio.run(H.post_message(msg, st, c))
        return Draft.of(st.data["post"])

    assert run(None).link_preview is None
    d = run(LinkPreviewOptions(is_disabled=True))
    assert d.link_preview == {"is_disabled": True}
    d = run(LinkPreviewOptions(url="https://a.ru/x", prefer_large_media=True))
    assert d.link_preview == {"prefer_large_media": True, "url": "https://a.ru/x"}
    json.dumps(d.dump())                         # состояние сериализуемо


def test_old_draft_without_link_preview_opens():
    assert Draft.of({"chat_id": 1, "message_id": 2, "footer": True, "is_text": True}).link_preview is None


def test_draft_roundtrip_keeps_footer_fields():
    d = Draft(chat_id=1, message_id=2, html="x", is_text=True, footer=True)
    assert Draft.of(d.dump()) == d
    assert Draft.of({"chat_id": 1, "message_id": 2}).footer is False   # старый черновик без новых полей


def test_versions_verified_mac_links_to_own_site_not_legacy_pin():
    c = ctx(android_build=True, macos_build=True, macos_verified=True, macos_installer=True, standard_builds=True)
    screen = H.versions_screen(c, None, 1)
    assert [[btn.text for btn in row] for row in screen.kb[:2]] == [["Windows", "Mac"], ["Android", "iPhone"]]
    assert screen.kb[0][1].url == DMG and LEGACY_DMG not in repr(screen.kb)
    c = ctx(macos_build=True, macos_installer=True)
    screen = H.versions_screen(c, None, 1)
    assert all(btn.text != "Mac" for row in screen.kb for btn in row)
