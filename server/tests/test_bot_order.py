"""Команда бота `/order` (bot/order_cmd.py): заказ оплаты по номеру, последним 8 знакам или transactionId."""
import asyncio
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

from sonar import payments
from sonar.bot import order_cmd as O
from sonar.config import Settings

OWNER, HELPER, MOD, STRANGER = 1, 60, 61, 777
ORDER_ID = "p_AbCdEfGhIjKlMnOpQrStUv"
TX_ID = "7f3a1c2e-0000-4d11-9a9a-123456789abc"
MSK = timezone(timedelta(hours=3))
CREATED = int(datetime(2026, 12, 15, 10, 5, tzinfo=MSK).timestamp() * 1000)
PAID = int(datetime(2026, 12, 15, 10, 9, tzinfo=MSK).timestamp() * 1000)


class FakeShower:
    def __init__(self):
        self.sent = []

    async def send(self, chat_id, screen, reply_to=None):
        self.sent.append((chat_id, screen.html, screen.kb))

    def texts(self):
        return [html for _, html, _ in self.sent]


def add_user(con, login, tg_id=None, number=1):
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id)"
                " VALUES (?,?,?,?,?,?,?)", (f"u_{login}", number, login, login, login, 1, tg_id))
    return f"u_{login}"


def add_order(con, order_id=ORDER_ID, user_id="u_mira", status="paid", method=2, provider_id=TX_ID,
              paid_at=PAID, created_at=CREATED, amount=299):
    con.execute("INSERT INTO payments (id, user_id, plan, months, amount, method, provider_id, status, created_at,"
                " updated_at, paid_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (order_id, user_id, "deep", 1, amount, method, provider_id, status, created_at, created_at, paid_at))


@pytest.fixture
def ctx(con):
    add_user(con, "mira", number=7)
    helper = add_user(con, "helper", tg_id=HELPER, number=8)
    con.execute("INSERT INTO staff (user_id, perms, granted_at, granted_by) VALUES (?,?,?,?)", (helper, "panel", 1, "owner"))
    mod = add_user(con, "mod", tg_id=MOD, number=9)
    con.execute("INSERT INTO staff (user_id, perms, granted_at, granted_by) VALUES (?,?,?,?)", (mod, "moderation", 1, "owner"))
    add_order(con)
    return SimpleNamespace(settings=Settings(owner_tg_id=OWNER), shower=FakeShower(), accounts=SimpleNamespace(con=con),
                           is_owner=lambda uid: uid == OWNER)


def order(ctx, uid, args, chat="private"):
    msg = SimpleNamespace(chat=SimpleNamespace(id=uid, type=chat), from_user=SimpleNamespace(id=uid))
    asyncio.run(O.cmd_order(msg, SimpleNamespace(args=args), ctx))


def test_owner_finds_by_full_number(ctx):
    order(ctx, OWNER, ORDER_ID)
    html = ctx.shower.texts()[-1]
    assert ORDER_ID in html
    assert "Статус: Оплачен" in html and "Сумма: 299 ₽" in html and "Способ: СБП" in html
    assert "@mira · #7" in html
    assert "Создан: 15.12.2026 10:05 МСК" in html and "Оплачен: 15.12.2026 10:09 МСК" in html
    assert TX_ID in html


def test_owner_finds_by_transaction_id(ctx):
    order(ctx, OWNER, TX_ID)
    assert ORDER_ID in ctx.shower.texts()[-1]


def test_finds_by_last_eight_characters_like_in_receipt(ctx):
    order(ctx, OWNER, ORDER_ID[-8:])
    assert ORDER_ID in ctx.shower.texts()[-1]
    assert f"в чеке {ORDER_ID[-8:]}" in ctx.shower.texts()[-1]


def test_short_tail_is_not_enough(ctx):
    order(ctx, OWNER, ORDER_ID[-7:])
    assert ctx.shower.texts() == [O.NOT_FOUND]


def test_helper_with_panel_can(ctx):
    order(ctx, HELPER, ORDER_ID)
    assert ORDER_ID in ctx.shower.texts()[-1]
    order(ctx, HELPER, TX_ID)
    assert len(ctx.shower.sent) == 2


def test_without_panel_silence(ctx):
    order(ctx, MOD, ORDER_ID)                                       # помощник, но с другим правом
    order(ctx, STRANGER, ORDER_ID)
    order(ctx, STRANGER, "")
    assert ctx.shower.sent == []


def test_banned_helper_gets_nothing(ctx, con):
    from sonar import bans
    bans.ban(con, "folzy", "u_helper", "тест", None)
    order(ctx, HELPER, ORDER_ID)
    assert ctx.shower.sent == []


def test_not_found(ctx):
    order(ctx, OWNER, "p_нет-такого-заказа")
    order(ctx, HELPER, "00000000-0000-0000-0000-000000000000")
    assert ctx.shower.texts() == ["Заказ не найден.", "Заказ не найден."]


def test_no_argument_shows_format_hint(ctx):
    order(ctx, OWNER, None)
    order(ctx, OWNER, "   ")
    for html in ctx.shower.texts():
        assert "/order номер" in html and "transactionId" in html
    assert len(ctx.shower.sent) == 2


def test_no_buttons_in_answer(ctx):
    order(ctx, OWNER, ORDER_ID)
    order(ctx, OWNER, "нет")
    order(ctx, OWNER, None)
    assert all(not kb for _, _, kb in ctx.shower.sent)


def test_no_email_in_text(ctx, con):
    add_order(con, "p_zzzzzzzzzzzzzzzzzzzzzz", status="mismatch", method=None, provider_id=None, paid_at=None)
    order(ctx, OWNER, ORDER_ID)
    order(ctx, OWNER, "p_zzzzzzzzzzzzzzzzzzzzzz")
    for html in ctx.shower.texts():
        assert "@telegram.org" not in html and "@mail.ru" not in html and "metadata" not in html
        assert "@" not in html.replace("@mira", "")


def test_unpaid_order_and_deleted_account(ctx, con):
    add_order(con, "p_zzzzzzzzzzzzzzzzzzzzzz", user_id=None, status="created", method=None, provider_id=None, paid_at=None)
    order(ctx, OWNER, "p_zzzzzzzzzzzzzzzzzzzzzz")
    html = ctx.shower.texts()[-1]
    assert "Статус: Создан" in html and "Способ: не выбран" in html and "Оплачен: нет" in html
    assert "аккаунт удалён" in html and "в кассе ещё не создан" in html


def test_find_prefers_exact_and_takes_newest_tail(ctx, con):
    add_order(con, "p_otherPrefix" + ORDER_ID[-8:], provider_id="tx-2", created_at=CREATED + 1000)
    assert payments.find(con, ORDER_ID).id == ORDER_ID
    assert payments.find(con, ORDER_ID[-8:]).id == "p_otherPrefix" + ORDER_ID[-8:]
    assert payments.find(con, "tx-2").id == "p_otherPrefix" + ORDER_ID[-8:]
    assert payments.find(con, "") is None and payments.find(con, None) is None
