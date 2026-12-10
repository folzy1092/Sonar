"""Бот: ссылка на трек или плейлист в личке (BOT.md §2.14): разбор URL, карточки, список по страницам, без счётчиков."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar import list_shares, share_lookup, shares
from sonar.bot import h_share as HS
from sonar.bot import handlers as H
from sonar.bot import s_share as SS
from sonar.db import now_ms

CODE = "Ab3dE9x"


class FakeShower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append(("send", screen))
        return SimpleNamespace(chat=SimpleNamespace(id=chat_id))

    async def edit(self, msg, screen):
        self.shown.append(("edit", screen))
        return msg


@pytest.fixture
def ctx(acc):
    return SimpleNamespace(accounts=acc, shower=FakeShower())


def add_user(con, n=1, username="mira"):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                (f"u{n}", n, f"login{n}", username, username, now_ms()))
    return f"u{n}"


def share_track(con, uid="u1", **over):
    body = {"v": 1, "t": "Intro", "a": "The xx", "d": 127, "src": "sc", "sl": "xx/intro",
            "ids": {"sc": "555", "ym": "111", "yt": "abcdefghijk", "sp": "A" * 22}, **over}
    return shares.create(con, uid, body)


def share_list(con, n=25, uid="u1", **over):
    tracks = [{"ref": f"ym:{1000 + i}", "title": f"Песня <{i}>", "artist": "Артист & Ко", "duration_ms": 192_000}
              for i in range(n)]
    return list_shares.create(con, uid, {"kind": "playlist", "name": "Мой <микс>", "tracks": tracks, **over})


def labels(screen):
    return [b.text for row in screen.kb for b in row]


def urls(screen):
    return [b.url for row in screen.kb for b in row if b.url]


# ---- разбор URL ----

@pytest.mark.parametrize("url,want", [
    (f"https://try-sonar.ru/t/{CODE}", ("t", CODE)),
    (f"http://try-sonar.ru/p/{CODE}", ("p", CODE)),
    (f"https://www.try-sonar.ru/en/t/{CODE}/", ("t", CODE)),
    (f"https://try-sonar.ru/uk/p/{CODE}?utm=1", ("p", CODE)),
    (f"https://try-sonar.ru/t/{CODE}#x", ("t", CODE)),
    ("https://soundcloud.com/xx/intro", ("svc", "sc", "xx/intro")),
    ("https://m.soundcloud.com/xx/intro?si=abc&utm_source=a", ("svc", "sc", "xx/intro")),
    ("https://music.yandex.ru/track/111", ("svc", "ym", "111")),
    ("https://music.yandex.ru/album/5/track/111?x=1", ("svc", "ym", "111")),
    ("https://music.youtube.com/watch?v=abcdefghijk&list=RDx", ("svc", "yt", "abcdefghijk")),
    ("https://www.youtube.com/watch?v=abcdefghijk", ("svc", "yt", "abcdefghijk")),
    ("https://youtu.be/abcdefghijk?si=q", ("svc", "yt", "abcdefghijk")),
])
def test_parse_supported_forms(url, want):
    assert share_lookup.parse_url(url) == want


@pytest.mark.parametrize("url", [
    f"https://evil-try-sonar.ru/t/{CODE}",
    f"https://try-sonar.ru.evil.com/t/{CODE}",
    f"https://evil.com/t/{CODE}",
    f"https://user:pw@try-sonar.ru/t/{CODE}",
    f"https://try-sonar.ru:8443/t/{CODE}",
    f"ftp://try-sonar.ru/t/{CODE}",
    f"https://try-sonar.ru/xx/t/{CODE}",          # нет такого языка
    "https://try-sonar.ru/t/short",
    "https://try-sonar.ru/t/#eyJ2IjoxfQ",         # длинная ссылка с хэшем — кодека на сервере нет
    "https://try-sonar.ru/pay",
    "http://soundcloud.com/xx/intro",             # прямые ссылки сервисов — только https
    "https://on.soundcloud.com/AbCd",             # короткая раскрывается запросом — не делаем
    "https://soundcloud.com/xx",                  # профиль, не трек
    "https://soundcloud.com/xx/sets/mix",         # плейлист
    "https://soundcloud.com/discover/sets",       # служебный раздел
    "https://soundcloud.com/xx/likes",            # разделы профиля — не трек
    "https://soundcloud.com/xx/popular-tracks",
    "https://soundcloud.com/xx/Reposts",
    "https://soundcloud.com/xx/spotlight",
    "https://music.yandex.ru/album/5",
    "https://music.yandex.ru/users/a/playlists/1",
    "https://www.youtube.com/watch?v=short",
    "https://www.youtube.com/playlist?list=PLx",
    "https://open.spotify.com/track/" + "A" * 22,  # Spotify не поддерживаем
    "https://soundcloud.com.evil.com/xx/intro",
])
def test_parse_rejects_foreign_broken_unsupported(url):
    assert share_lookup.parse_url(url) is None


def test_find_url_in_text():
    assert share_lookup.find_url("глянь https://try-sonar.ru/t/Ab3dE9x, огонь") == "https://try-sonar.ru/t/Ab3dE9x"
    assert share_lookup.find_url("try-sonar.ru/t/Ab3dE9x") == "https://try-sonar.ru/t/Ab3dE9x"
    assert share_lookup.find_url("evil-try-sonar.ru/t/Ab3dE9x") is None
    assert share_lookup.find_url("привет, как дела") is None
    assert share_lookup.find_url("e.g. вот так") is None


# ---- карточка трека ----

def test_track_card_has_buttons_only_for_found_services(con):
    add_user(con)
    code = share_track(con, ids={"sc": "555", "ym": "111", "sp": "A" * 22})
    screen = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), f"https://try-sonar.ru/t/{code}")
    assert urls(screen) == ["https://music.yandex.ru/track/111", "https://soundcloud.com/xx/intro"]
    assert "YouTube Music" not in labels(screen) and not any("spotify" in u for u in urls(screen))
    assert "<b>Intro</b>" in screen.html and "The xx" in screen.html and "2:07" in screen.html and "@mira" in screen.html


def test_track_card_all_three_and_html_escaped(con):
    add_user(con)
    code = share_track(con, t="A <b>&</b> B", a="X & Y")
    html = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), f"https://try-sonar.ru/t/{code}").html
    assert "A &lt;b&gt;&amp;&lt;/b&gt; B" in html and "X &amp; Y" in html


def test_track_without_ids_has_no_buttons_and_soundcloud_needs_path(con):
    add_user(con)
    code = share_track(con, ids={}, sl=None, src="sp")
    screen = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), f"https://try-sonar.ru/t/{code}")
    assert screen.kb == [] and "Intro" in screen.html
    code2 = share_track(con, ids={"sc": "9", "ym": "2"}, sl=None, t="Other")
    screen2 = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), f"https://try-sonar.ru/t/{code2}")
    assert urls(screen2) == ["https://music.yandex.ru/track/2"]   # без `sl` ссылку SoundCloud честно не построить


def test_missing_code_and_garbage_have_short_message_without_buttons(con):
    c = SimpleNamespace(accounts=SimpleNamespace(con=con))
    for url in ("https://try-sonar.ru/t/Zz9Zz9Z", "https://try-sonar.ru/p/Zz9Zz9Z", "https://evil.com/x"):
        screen = HS.share_screen(c, url)
        assert screen.kb == [] and "Traceback" not in screen.html


def test_no_play_counter_in_text(con):
    add_user(con)
    code = share_track(con, playback_count=12345)
    html = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), f"https://try-sonar.ru/t/{code}").html
    assert "12345" not in html and "прослуш" not in html.lower()


# ---- прямые ссылки ----

def test_direct_link_uses_known_snapshot(con):
    add_user(con)
    share_track(con)
    c = SimpleNamespace(accounts=SimpleNamespace(con=con))
    for url in ("https://soundcloud.com/xx/intro?si=1", "https://music.yandex.ru/track/111",
                "https://youtu.be/abcdefghijk"):
        screen = HS.share_screen(c, url)
        assert "<b>Intro</b>" in screen.html
        assert set(urls(screen)) == {"https://music.yandex.ru/track/111", "https://soundcloud.com/xx/intro",
                                     "https://music.youtube.com/watch?v=abcdefghijk"}


def test_direct_link_server_knows_nothing_gives_only_same_service_button(con):
    c = SimpleNamespace(accounts=SimpleNamespace(con=con))
    ym = HS.share_screen(c, "https://music.yandex.ru/track/999?utm=evil&x=1")
    assert "Сервер не знает этот трек" in ym.html and urls(ym) == ["https://music.yandex.ru/track/999"]
    sc = HS.share_screen(c, "https://soundcloud.com/some/where?si=zz")
    assert urls(sc) == ["https://soundcloud.com/some/where"]
    yt = HS.share_screen(c, "https://www.youtube.com/watch?v=abcdefghijk&t=5")
    assert urls(yt) == ["https://music.youtube.com/watch?v=abcdefghijk"]


def test_direct_link_known_only_from_tracks_table(con):
    con.execute("INSERT INTO tracks (ref, title, artist) VALUES ('ym:777', 'Из базы', 'Артист')")
    screen = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), "https://music.yandex.ru/track/777")
    assert "Из базы" in screen.html and urls(screen) == ["https://music.yandex.ru/track/777"]


def test_direct_link_does_not_reveal_who_shared(con):
    add_user(con)
    share_track(con)
    c = SimpleNamespace(accounts=SimpleNamespace(con=con))
    for url in ("https://soundcloud.com/xx/intro", "https://music.yandex.ru/track/111"):
        screen = HS.share_screen(c, url)
        assert "<b>Intro</b>" in screen.html and "@mira" not in screen.html and "Поделился" not in screen.html


def test_direct_link_title_not_taken_from_other_peoples_sync_or_player(con):
    uid = add_user(con)
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,1,0)",
                (uid, "like", "ym:424242", '{"ref": "ym:424242", "track": {"ref": "ym:424242", "title": "Из чужих лайков"}}'))
    con.execute("INSERT INTO player_state (user_id, state_json) VALUES (?,?)",
                (uid, '{"track": {"ref": "ym:424242", "title": "Из чужого плеера"}}'))
    screen = HS.share_screen(SimpleNamespace(accounts=SimpleNamespace(con=con)), "https://music.yandex.ru/track/424242")
    assert "Из чужих лайков" not in screen.html and "Из чужого плеера" not in screen.html
    assert "Сервер не знает этот трек" in screen.html


# ---- плейлист ----

def test_playlist_pages_and_navigation(con):
    add_user(con)
    code = share_list(con)
    c = SimpleNamespace(accounts=SimpleNamespace(con=con))
    first = HS.share_screen(c, f"https://try-sonar.ru/p/{code}")
    assert "Мой &lt;микс&gt;" in first.html and "25 треков" in first.html and "@mira" in first.html
    assert "1. Песня &lt;0&gt; — Артист &amp; Ко · 3:12" in first.html and "11." not in first.html
    assert labels(first)[:10] == [str(i) for i in range(1, 11)]
    assert "◀" not in labels(first) and "▶" in labels(first) and "1/3" in labels(first)
    assert [b.cb for row in first.kb for b in row if b.text == "▶"] == [f"sh:p:{code}:1"]
    last = SS.list_page(list_shares.get(con, code), code, 2)
    assert "21." in last.html and "25." in last.html and "▶" not in labels(last) and "◀" in labels(last)
    assert labels(last) == ["21", "22", "23", "24", "25", "◀", "3/3"]
    for row in first.kb:
        for b in row:
            assert len((b.cb or "").encode()) <= 64


def test_album_shows_artist_and_total_note(con):
    add_user(con)
    code = share_list(con, n=3, kind="album", artist="Radiohead", total=300)
    screen = SS.list_page(list_shares.get(con, code), code, 0)
    assert "Исполнитель: Radiohead" in screen.html and "300 треков" in screen.html and "первые 3" in screen.html


def test_list_button_flow_page_and_track_with_twin(con, ctx):
    add_user(con)
    code = share_list(con)
    share_track(con, t="Песня 3", ids={"ym": "1003", "sc": "888"}, sl="art/pesnya")   # двойник трека №4 из списка
    answered = []

    async def answer(*a, **k):
        answered.append(1)

    def click(data):
        q = SimpleNamespace(data=data, answer=answer, message=SimpleNamespace(chat=SimpleNamespace(id=1)))
        asyncio.run(HS.share_button(q, ctx))
        return ctx.shower.shown[-1][1]

    page2 = click(f"sh:p:{code}:1")
    assert "11." in page2.html and ctx.shower.shown[-1][0] == "edit"
    card = click(f"sh:t:{code}:3")
    assert set(urls(card)) == {"https://music.yandex.ru/track/1003", "https://soundcloud.com/art/pesnya"}
    assert [b.cb for row in card.kb for b in row if b.cb] == [f"sh:p:{code}:0"]
    other = click(f"sh:t:{code}:12")     # без двойника — только Яндекс (свой ref), и назад на страницу 2
    assert urls(other) == ["https://music.yandex.ru/track/1012"]
    assert [b.cb for row in other.kb for b in row if b.cb] == [f"sh:p:{code}:1"]
    gone = click("sh:p:Zz9Zz9Z:0")
    assert gone.kb == [] and len(answered) == 4


def test_list_button_index_past_end_toasts_and_redraws_page(con, ctx):
    add_user(con)
    code = share_list(con, n=12)
    answers = []

    async def answer(*a, **k):
        answers.append(a)

    q = SimpleNamespace(data=f"sh:t:{code}:15", answer=answer, message=SimpleNamespace(chat=SimpleNamespace(id=1)))
    asyncio.run(HS.share_button(q, ctx))
    kind, screen = ctx.shower.shown[-1]
    assert kind == "edit" and answers == [(SS.LIST_CHANGED,)]
    assert "11." in screen.html and "12." in screen.html and "◀" in labels(screen)


def test_list_button_garbage_is_ignored(con, ctx):
    async def answer(*a, **k):
        pass

    for data in ("sh:x:Ab3dE9x:1", "sh:p:Ab3dE9x", "sh:p:Ab3dE9x:-1", "sh:t:Ab3dE9x:99999999"):
        q = SimpleNamespace(data=data, answer=answer, message=SimpleNamespace(chat=SimpleNamespace(id=1)))
        asyncio.run(HS.share_button(q, ctx))
    assert ctx.shower.shown == []


def test_twins_like_is_not_fooled_by_substring(con):
    add_user(con)
    share_track(con, t="Чужой", ids={"ym": "1111"}, sl=None, src="ym")
    assert share_lookup.twins(con, "ym", "111") == []
    assert share_lookup.twins(con, "ym", "bad id; DROP") == []


def test_conflicting_twins_do_not_show_disputed_service(con, ctx):
    add_user(con, 1)
    add_user(con, 2, "evil")
    share_track(con, "u1", src="ym", sl=None, ids={"ym": "111", "yt": "goodgoodgoo"})
    share_track(con, "u2", src="ym", sl=None, ids={"ym": "111", "yt": "evilevilevi"})
    track = {"ref": "ym:111", "title": "Intro", "artist": "The xx"}
    assert urls(SS.track_card(share_lookup.ref_card(con, track))) == ["https://music.yandex.ru/track/111"]
    direct = share_lookup.direct_card(con, "ym", "111")
    assert "yt" not in direct["ids"] and direct["ids"]["ym"] == "111"


def test_single_honest_twin_adds_service(con):
    add_user(con)
    share_track(con, src="ym", sl=None, ids={"ym": "111", "yt": "goodgoodgoo"})
    track = {"ref": "ym:111", "title": "Intro", "artist": "The xx"}
    assert urls(SS.track_card(share_lookup.ref_card(con, track))) == [
        "https://music.yandex.ru/track/111", "https://music.youtube.com/watch?v=goodgoodgoo"]


def test_twin_that_disagrees_with_known_ids_is_ignored(con):
    add_user(con)
    share_track(con, src="ym", sl="who/else", ids={"ym": "111", "sc": "999", "yt": "goodgoodgoo"})
    ids, sl = share_lookup.with_twins({"ym": "111", "yt": "otherotheri"}, None, share_lookup.twins(con, "ym", "111"))
    assert ids == {"ym": "111", "yt": "otherotheri"} and sl is None


# ---- сообщение в личке ----

def run_message(ctx, text):
    msg = SimpleNamespace(text=text, chat=SimpleNamespace(id=5), message_id=7)
    return asyncio.run(HS.share_message(ctx, msg))


def test_message_with_link_replies_and_plain_text_falls_through(con, ctx):
    add_user(con)
    code = share_track(con)
    assert run_message(ctx, f"слушай {'https://try-sonar.ru/t/' + code}") is True
    assert "Intro" in ctx.shower.shown[-1][1].html
    before = len(ctx.shower.shown)
    assert run_message(ctx, "привет") is False and len(ctx.shower.shown) == before
    assert run_message(ctx, "https://evil.com/x") is True and ctx.shower.shown[-1][1].kb == []


def test_any_message_routes_link_before_not_understood(con, acc):
    add_user(con)
    code = share_track(con)
    shower = FakeShower()
    support = SimpleNamespace(ticket_for_staff_message=lambda m: None, open_ticket=lambda uid: None)
    ctx = SimpleNamespace(accounts=acc, shower=shower, support=support)
    msg = SimpleNamespace(text=f"https://try-sonar.ru/t/{code}", chat=SimpleNamespace(id=5), message_id=7,
                          from_user=SimpleNamespace(id=5))
    asyncio.run(H.any_message(msg, ctx))
    assert "Intro" in shower.shown[-1][1].html and "Не понял" not in shower.shown[-1][1].html
    msg.text = "просто текст"
    asyncio.run(H.any_message(msg, ctx))
    assert "Не понял" in shower.shown[-1][1].html
