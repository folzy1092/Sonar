"""Инлайн-режим бота (PACK_2 §9): разбор запроса, приватность глазами гостя, свой профиль, ссылка «Слушать»."""
import asyncio
import json
from types import SimpleNamespace

import pytest

from sonar.bot import inline as I
from sonar.db import now_ms

NOW = 1_800_000_000_000
COVER = "https://avatars.yandex.net/get-music-content/1/a/200x200"


def add_user(con, n, username, tg_id=None, banned=0):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id, banned)"
                " VALUES (?,?,?,?,?,?,?,?)", (f"u{n}", n, f"login{n}", username, username, now_ms(), tg_id, banned))
    return f"u{n}"


def setting(con, uid, key, value):
    con.execute("INSERT OR REPLACE INTO sync_rows (user_id, type, key, value_json, rev, client_ts)"
                " VALUES (?, 'setting', ?, ?, 1, 0)", (uid, key, json.dumps(value)))


def play(con, uid, ref="ym:123", playing=True, at=NOW - 2000, position=60_000, cover=COVER, duration=180_000):
    state = {"ref": ref, "is_playing": playing, "position_ms": position,
             "track": {"title": "Трек <1>", "artist": "Артист", "duration_ms": duration, "cover_url": cover}}
    con.execute("INSERT OR REPLACE INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?,?,?,?)",
                (uid, int(playing), at, json.dumps(state)))


@pytest.mark.parametrize("query, nick", [
    ("folzy", "folzy"), ("  @folzy  ", "folzy"), ("folzy что-то ещё", "folzy"),
    ("https://try-sonar.ru/@folzy", "folzy"), ("try-sonar.ru/en/@nick.name/", "nick.name"),
    ("", ""), ("   ", ""), ("ab", None), ("<b>", None), ("@@", None), ("evil.example/@folzy", None),
])
def test_parse(query, nick):
    assert I.parse(query) == nick


def test_progress_and_clock():
    assert I.progress(83_000, 225_000) == "1:23 ▰▰▰▰▱▱▱▱▱▱ 3:45"
    assert I.progress(999_000, 60_000) == "1:00 ▰▰▰▰▰▰▰▰▰▰ 1:00"   # позиция не больше длины
    assert I.progress(5_000, None) == "0:05"
    assert I.clock(3_725_000) == "1:02:05"
    assert I.ago(30_000) == "только что" and I.ago(5 * 60_000) == "5 мин назад" and I.ago(3 * 3600_000) == "3 ч назад"


def test_playing_card_with_cover_progress_and_listen_link(con):
    uid = add_user(con, 1, "folzy")
    play(con, uid)
    (c,) = I.answer(con, "@folzy", tg_id=999, now=NOW).cards
    assert c.title == "@folzy слушает"
    assert "Трек &lt;1&gt; — Артист" in c.html               # HTML экранирован
    assert "1:02" in c.html                                      # позиция досчитана на возраст снимка
    assert c.photo == COVER.replace("200x200", "600x600") and c.thumb == COVER
    labels = dict(c.buttons)
    assert labels["Профиль"] == "https://try-sonar.ru/@folzy"
    assert labels["Слушать"].startswith("https://try-sonar.ru/t/")
    again = I.answer(con, "folzy", tg_id=999, now=NOW).cards[0]
    assert dict(again.buttons)["Слушать"] == labels["Слушать"]   # тот же трек — тот же код
    assert con.execute("SELECT COUNT(*) FROM shares").fetchone()[0] == 1


def test_last_track_without_cover_is_article_and_local_track_has_no_listen(con):
    uid = add_user(con, 1, "folzy")
    play(con, uid, ref="local:abc", playing=False, at=NOW - 10 * 60_000, cover="http://insecure/x.jpg")
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert c.title == "Последний трек @folzy"
    assert "10 мин назад" in c.html
    assert c.photo is None and c.thumb is None
    assert [t for t, _ in c.buttons] == ["Профиль"]


def test_nothing_played_yet(con):
    add_user(con, 1, "folzy")
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert I.NOTHING in c.html


@pytest.mark.parametrize("audience", ["nobody", "friends"])
def test_hidden_now_playing_is_closed_for_everyone(con, audience):
    uid = add_user(con, 1, "folzy")
    play(con, uid)
    setting(con, uid, "privacy.now_playing", audience)
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert c.title == I.CLOSED and "Трек" not in c.html


def test_unknown_banned_and_garbage_look_the_same(con):
    uid = add_user(con, 1, "bad", banned=1)
    play(con, uid)
    for q in ("bad", "nobody_here", "<b>"):
        a = I.answer(con, q, tg_id=999, now=NOW)
        assert [c.title for c in a.cards] == [I.CLOSED] and not a.personal


def test_empty_query_unlinked_offers_link_button(con):
    a = I.answer(con, "", tg_id=999, now=NOW)
    assert a.cards == () and a.button == I.LINK_TEXT and a.personal


def test_empty_query_shows_own_profile_personally(con):
    uid = add_user(con, 1, "folzy", tg_id=555)
    play(con, uid)
    a = I.answer(con, "", tg_id=555, now=NOW)
    assert a.personal and a.cards[0].title == "@folzy слушает"


def test_empty_query_own_hidden_says_why(con):
    uid = add_user(con, 1, "folzy", tg_id=555)
    setting(con, uid, "privacy.now_playing", "friends")
    a = I.answer(con, "", tg_id=555, now=NOW)
    assert a.cards == () and a.button == I.SELF_CLOSED and a.personal   # закрытую карточку в чат не отправить


def test_empty_query_banned_owner_is_not_linked(con):
    add_user(con, 1, "folzy", tg_id=555, banned=1)
    a = I.answer(con, "", tg_id=555, now=NOW)
    assert a.cards == () and a.button is None


def test_handler_answers_with_photo_and_button(con):
    uid = add_user(con, 1, "folzy")
    play(con, uid)
    sent = {}

    async def reply(results, **kw):
        sent.update(results=results, **kw)

    q = SimpleNamespace(query="folzy", from_user=SimpleNamespace(id=999), answer=reply)
    asyncio.run(I.on_inline(q, SimpleNamespace(accounts=SimpleNamespace(con=con))))
    (r,) = sent["results"]
    assert r.type == "photo" and r.parse_mode == "HTML" and sent["cache_time"] == I.CACHE_S
    assert sent["button"] is None and sent["is_personal"] is False

    q2 = SimpleNamespace(query="", from_user=SimpleNamespace(id=1), answer=reply)
    asyncio.run(I.on_inline(q2, SimpleNamespace(accounts=SimpleNamespace(con=con))))
    assert sent["results"] == [] and sent["button"].start_parameter == I.LINK_START


def test_inline_does_not_overwrite_owner_share(con):
    from sonar import shares
    uid = add_user(con, 1, "folzy")
    raw = {"v": 1, "t": "Трек <1>", "a": "Артист", "src": "yt", "ids": {"yt": "dQw4w9WgXcQ"}, "play": "yt",
           "sl": "https://song.link/x"}
    code = shares.create(con, uid, raw)
    before = con.execute("SELECT data_json FROM shares WHERE code = ?", (code,)).fetchone()[0]
    play(con, uid, ref="yt:dQw4w9WgXcQ")
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert dict(c.buttons)["Слушать"].endswith(code)
    assert con.execute("SELECT data_json FROM shares WHERE code = ?", (code,)).fetchone()[0] == before


def test_youtube_listen_link_embeds_player_and_bad_id_gives_no_link(con):
    from sonar import shares
    uid = add_user(con, 1, "folzy")
    play(con, uid, ref="yt:dQw4w9WgXcQ")
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    code = dict(c.buttons)["Слушать"].rsplit("/", 1)[1]
    assert shares.get(con, code)["play"] == "yt"
    play(con, uid, ref="ym:not-a-number")
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert "Слушать" not in dict(c.buttons)


def test_long_title_is_clipped(con):
    uid = add_user(con, 1, "folzy")
    state = {"ref": "ym:1", "is_playing": True, "position_ms": 0,
             "track": {"title": "x" * 2000, "artist": "y" * 2000, "duration_ms": 1000, "cover_url": COVER}}
    con.execute("INSERT INTO player_state (user_id, is_playing, heartbeat_at, state_json) VALUES (?,?,?,?)",
                (uid, 1, NOW, json.dumps(state)))
    (c,) = I.answer(con, "folzy", tg_id=999, now=NOW).cards
    assert len(c.html) < 1024


def test_photo_rejected_retries_as_article_and_old_query_is_quiet(con):
    from aiogram.exceptions import TelegramBadRequest
    uid = add_user(con, 1, "folzy")
    play(con, uid)
    calls = []

    async def reply(results, **kw):
        calls.append([r.type for r in results])
        if len(calls) == 1:
            raise TelegramBadRequest(method=None, message="WEBDOCUMENT_MIME_INVALID")

    q = SimpleNamespace(query="folzy", from_user=SimpleNamespace(id=999), answer=reply)
    asyncio.run(I.on_inline(q, SimpleNamespace(accounts=SimpleNamespace(con=con))))
    assert calls == [["photo"], ["article"]]

    async def old(results, **kw):
        calls.append("old")
        raise TelegramBadRequest(method=None, message="query is too old and response timeout expired")

    q2 = SimpleNamespace(query="folzy", from_user=SimpleNamespace(id=999), answer=old)
    asyncio.run(I.on_inline(q2, SimpleNamespace(accounts=SimpleNamespace(con=con))))   # без исключения
    assert calls.count("old") == 1
