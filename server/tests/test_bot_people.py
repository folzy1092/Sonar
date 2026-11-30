"""Бот: /users страницами, рассылка (получатели, экранирование, ретрай), «В релиз» под бетой от CI."""
import asyncio
from types import SimpleNamespace

import pytest
from aiogram.exceptions import TelegramForbiddenError, TelegramRetryAfter

from sonar.bot import people as P
from sonar.config import Settings
from sonar.db import now_ms

OWNER, STRANGER = 100, 200


class FakeShower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append((chat_id, screen))

    async def edit(self, msg, screen):
        self.shown.append((None, screen))


def add_users(con, n, tg=True):
    for i in range(1, n + 1):
        con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id, banned)"
                    " VALUES (?,?,?,?,?,?,?,?)", (f"u{i}", i, f"user{i}", f"nick{i}", f"User {i}", now_ms() + i,
                                                   1000 + i if tg else None, 1 if i == 3 else 0))


@pytest.fixture
def ctx(con):
    return SimpleNamespace(settings=Settings(owner_tg_id=OWNER), shower=FakeShower(), accounts=SimpleNamespace(con=con),
                           is_owner=lambda uid: uid == OWNER, bot=None)


def cmd(uid, args=None):
    return SimpleNamespace(chat=SimpleNamespace(id=uid), from_user=SimpleNamespace(id=uid)), SimpleNamespace(args=args)


def cbs(screen):
    return [b.cb for row in screen.kb for b in row]


def test_users_is_owner_only_and_paged(ctx, con):
    add_users(con, 40)
    asyncio.run(P.cmd_users(*cmd(STRANGER), ctx))
    assert ctx.shower.shown == []
    asyncio.run(P.cmd_users(*cmd(OWNER), ctx))
    screen = ctx.shower.shown[-1][1]
    assert "Пользователи</b>: 40" in screen.html and "Стр. 1 из 3" in screen.html
    assert "user40" in screen.html and "user1<" not in screen.html     # свежие сверху
    assert cbs(screen) == ["ppl:2:"]
    last = P.users_screen(con, "", 3)
    assert "user1</b>" in last.html and "⛔" in last.html and cbs(last) == ["ppl:2:"]


def test_users_page_crosses_admin_page_boundary(con):
    add_users(con, 60)
    rows, total = P._page(con, "", 4)        # строки 46…60 — на стыке страниц админки по 50
    assert total == 60 and len(rows) == 15 and rows[0]["number"] == 15 and rows[-1]["number"] == 1


def test_users_search_keeps_query_in_buttons(ctx, con):
    add_users(con, 40)
    screen = P.users_screen(con, "user1", 1)
    assert "поиск «user1»" in screen.html and all(cb.endswith(":user1") for cb in cbs(screen))


def test_recipients_skip_banned_and_without_telegram(con):
    add_users(con, 4)
    con.execute("UPDATE users SET tg_id = NULL WHERE id = 'u4'")
    assert P.recipients(con, None) == [1001, 1002]
    assert P.recipients(con, ["u2", "u3"]) == [1002]
    assert P.recipients(con, []) == []


def test_send_all_retries_once_and_skips_blocked(ctx, monkeypatch):
    calls = []

    async def send_message(tg_id, html, **kw):
        calls.append(tg_id)
        if tg_id == 1 and calls.count(1) == 1:
            raise TelegramRetryAfter(method=None, message="slow", retry_after=0)
        if tg_id == 2:
            raise TelegramForbiddenError(method=None, message="blocked")
    ctx.bot = SimpleNamespace(send_message=send_message)
    monkeypatch.setattr(P, "RATE", 10_000)
    sent, failed = asyncio.run(P._send_all(ctx, [1, 2, 3], "hi"))
    assert (sent, failed) == (2, 1) and calls == [1, 1, 2, 3]


def test_broadcast_html_escapes_markup():
    assert "&lt;a href" in P.broadcast_html('<a href="x">клик</a>')


def test_build_notice_gives_owner_promote_button(ctx):
    b = SimpleNamespace(id=7, platform="windows", version="0.3.1", build=None, tag="windows-v0.3.1")
    asyncio.run(P.build_notice(ctx, b))
    chat, screen = ctx.shower.shown[-1]
    assert chat == OWNER and cbs(screen) == ["bld:prom:7"]
