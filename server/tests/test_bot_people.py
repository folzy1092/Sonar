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


def press(uid, data, answers=None):
    async def answer(text=None, **_k):
        if answers is not None:
            answers.append(text)
    return SimpleNamespace(from_user=SimpleNamespace(id=uid), data=data, message=None, answer=answer)


@pytest.fixture
def sent(monkeypatch):
    calls = []
    monkeypatch.setattr(P, "broadcast", lambda ctx, html, ids: calls.append((html, ids)) or 7)
    P._pending.clear()
    P._sent.clear()
    return calls


def draft():
    return P._pending[OWNER][0]


def test_broadcast_command_owner_only_with_preview(ctx, con, sent):
    add_users(con, 4)
    asyncio.run(P.cmd_broadcast(*cmd(STRANGER, "привет"), ctx))
    assert ctx.shower.shown == [] and P._pending == {}
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "  новая <b>сборка</b>  "), ctx))
    screen = ctx.shower.shown[-1][1]
    n = draft()
    assert "Получателей: 3" in screen.html                   # #3 забанен
    assert "&lt;b&gt;сборка" in screen.html and cbs(screen) == [f"bc:go:{n}", f"bc:no:{n}"]
    assert all(len(cb.encode()) <= 64 for cb in cbs(screen))
    assert sent == []                                        # до кнопки ничего не ушло


def test_broadcast_button_sends_once_and_audits(ctx, con, sent):
    add_users(con, 2)
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "текст"), ctx))
    n = draft()
    asyncio.run(P.bc_button(press(STRANGER, f"bc:go:{n}"), ctx))
    assert sent == []
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{n}"), ctx))
    assert sent == [(P.broadcast_html("текст"), None)]
    assert "Получателей: 7" in ctx.shower.shown[-1][1].html
    row = con.execute("SELECT admin, action, detail FROM admin_audit").fetchone()
    assert row["admin"] == f"telegram:{OWNER}" and row["action"] == "broadcast"
    assert '"via": "bot"' in row["detail"] and "текст" in row["detail"]
    shown, answers = len(ctx.shower.shown), []
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{n}", answers), ctx))   # повторное нажатие
    assert len(sent) == 1 and answers == ["Уже разослано"]
    assert len(ctx.shower.shown) == shown                                # «Рассылка пошла» не затёрто


def test_broadcast_double_click_sends_once(ctx, con, sent):
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "двойной"), ctx))
    n = draft()

    async def both():
        await asyncio.gather(P.bc_button(press(OWNER, f"bc:go:{n}"), ctx), P.bc_button(press(OWNER, f"bc:go:{n}"), ctx))
    asyncio.run(both())
    assert len(sent) == 1
    assert "Рассылка пошла" in ctx.shower.shown[-1][1].html


def test_broadcast_old_preview_does_not_send_new_text(ctx, con, sent):
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "ТЕКСТ А"), ctx))
    old = draft()
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "ТЕКСТ Б"), ctx))
    new = draft()
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{old}"), ctx))
    assert sent == [] and "устарело" in ctx.shower.shown[-1][1].html
    asyncio.run(P.bc_button(press(OWNER, f"bc:no:{old}"), ctx))      # «Отмена» старого не трогает новый
    assert P._pending[OWNER][0] == new
    asyncio.run(P.bc_button(press(OWNER, "bc:go"), ctx))             # кнопка старого формата
    assert sent == []
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{new}"), ctx))
    assert sent == [(P.broadcast_html("ТЕКСТ Б"), None)]


def test_broadcast_cancel_empty_long_and_stale(ctx, con, sent, monkeypatch):
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, ""), ctx))
    assert "/broadcast текст" in ctx.shower.shown[-1][1].html
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "x" * (P.TEXT_MAX + 1)), ctx))
    assert "Длинно" in ctx.shower.shown[-1][1].html and P._pending == {}
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "отмени"), ctx))
    asyncio.run(P.bc_button(press(OWNER, f"bc:no:{draft()}"), ctx))
    assert sent == [] and P._pending == {} and "отменена" in ctx.shower.shown[-1][1].html
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "старое"), ctx))
    n, text, at = P._pending[OWNER]
    P._pending[OWNER] = (n, text, at - P.PENDING_S - 1)
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{n}"), ctx))
    assert sent == [] and "устарел" in ctx.shower.shown[-1][1].html


def test_broadcast_duplicate_is_reported(ctx, con, monkeypatch):
    monkeypatch.setattr(P, "broadcast", lambda *a: None)
    P._pending.clear()
    asyncio.run(P.cmd_broadcast(*cmd(OWNER, "дубль"), ctx))
    asyncio.run(P.bc_button(press(OWNER, f"bc:go:{draft()}"), ctx))
    assert "только что ушла" in ctx.shower.shown[-1][1].html
    assert con.execute("SELECT COUNT(*) FROM admin_audit").fetchone()[0] == 0


def test_send_all_runs_one_broadcast_at_a_time(ctx, monkeypatch):
    monkeypatch.setattr(P, "RATE", 1000)
    monkeypatch.setattr(P, "_send_lock", None)
    active, peak = [0], [0]

    async def send_message(tg_id, html, **kw):
        active[0] += 1
        peak[0] = max(peak[0], active[0])
        await asyncio.sleep(0)
        active[0] -= 1
    ctx.bot = SimpleNamespace(send_message=send_message)

    async def two():
        await asyncio.gather(P._send_all(ctx, [1, 2, 3], "a"), P._send_all(ctx, [4, 5, 6], "b"))
    asyncio.run(two())
    assert peak[0] == 1
