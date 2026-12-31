"""Бот и Sonar Deep (bot/deep.py): чек после оплаты, напоминания об окончании."""
import asyncio
import itertools
from types import SimpleNamespace

from sonar import payments, subs
from sonar.bot import deep as bot_deep
from sonar.config import Settings
from sonar.db import now_ms

_numbers = itertools.count(1)
FORBIDDEN = ("оплат", "купи", "₽", "цен", "касс", "тариф")


def add_user(con, name, tg_id=77):
    uid = f"u_{name}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id)"
                " VALUES (?,?,?,?,?,?,?)", (uid, next(_numbers), name, name, name, 1, tg_id))
    return uid


class FakeShower:
    def __init__(self):
        self.sent = []

    async def send(self, chat_id, screen):
        self.sent.append((chat_id, screen))


class FakeBot:
    async def create_chat_invite_link(self, chat, **kw):
        return type("Link", (), {"invite_link": "https://t.me/+abc"})()


def make_ctx(acc, **settings):
    return SimpleNamespace(bot=FakeBot(), accounts=acc, shower=FakeShower(), settings=Settings(**settings))


def texts(screen):
    """Весь видимый текст экрана: сообщение и подписи кнопок."""
    return (screen.html + " " + " ".join(b.text for row in screen.kb for b in row)).lower()


def paid_order(con, uid, method=2, plan="echo", period="3m"):
    order = payments.create(con, uid, plan, period, method, (2, 11, 12, 13))
    subs.grant(con, uid, plan, order.months * subs.MONTH_DAYS, amount=order.amount, source="payment")
    return order


# ---- чек ----

def test_receipt_has_order_plan_amount_and_lounge_button(con, acc):
    uid = add_user(con, "ann")
    order = paid_order(con, uid)
    ctx = make_ctx(acc, deep_chat_id=-100)
    asyncio.run(bot_deep.payment_notice(ctx, order.id, "paid"))
    (chat, screen), = ctx.shower.sent
    assert chat == 77
    assert "Sonar Deep подключена" in screen.html
    assert order.id[-8:] in screen.html
    assert "Echo" in screen.html and "3 мес." in screen.html and f"{order.amount} ₽" in screen.html
    assert "СБП" in screen.html and "Действует до" in screen.html
    assert "Sonar Deep Lounge" in screen.html and "24 часа" in screen.html
    btn = screen.kb[0][0]
    assert btn.text == "Sonar Deep Lounge" and btn.url == "https://t.me/+abc"


def test_receipt_without_group_has_no_lounge(con, acc):
    uid = add_user(con, "ann")
    order = paid_order(con, uid, method=13)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.payment_notice(ctx, order.id, "paid"))
    (_, screen), = ctx.shower.sent
    assert "Lounge" not in screen.html and screen.kb == []
    assert "крипта" in screen.html


def test_receipt_unknown_method_is_platega(con, acc):
    uid = add_user(con, "ann")
    order = paid_order(con, uid)
    con.execute("UPDATE payments SET method = NULL WHERE id = ?", (order.id,))   # старый заказ «выбрать на форме»
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.payment_notice(ctx, order.id, "paid"))
    assert "Способ: Platega" in ctx.shower.sent[0][1].html


# ---- выдача не через Platega ----

def test_sub_notice_admin_has_plan_until_and_lounge(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "echo", 30)
    ctx = make_ctx(acc, deep_chat_id=-100)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "admin"))
    (chat, screen), = ctx.shower.sent
    assert chat == 77
    assert "Sonar Deep подключена" in screen.html and "Echo" in screen.html and "Действует до" in screen.html
    assert screen.kb[0][0].url == "https://t.me/+abc"


def test_sub_notice_balance_has_term(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "ping", 3 * subs.MONTH_DAYS, source="balance")
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "balance"))
    (_, screen), = ctx.shower.sent
    assert "оплачена с баланса" in screen.html and "Ping" in screen.html
    assert "Срок: 3 мес." in screen.html and "Действует до" in screen.html
    assert screen.kb == []


def test_sub_notice_seat_names_owner(con, acc):
    owner, uid = add_user(con, "olga", tg_id=None), add_user(con, "ann")
    subs.grant(con, owner, "echo", 30)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, now_ms()))
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "olga"))
    (chat, screen), = ctx.shower.sent
    assert chat == 77
    assert "@olga поделился местом в Sonar Deep" in screen.html and "Действует до" in screen.html


def test_sub_notice_seat_after_replacement_checks_owner_even_with_own_plan(con, acc):
    old, new = add_user(con, "olga", None), add_user(con, "max", None)
    uid = add_user(con, "ann")
    for owner in (old, new):
        subs.grant(con, owner, "echo", 30)
    subs.grant(con, uid, "ping", 5)
    ctx = make_ctx(acc)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, old, now_ms()))
    assert subs.remove_seat(con, old, uid)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, new, now_ms()))
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "olga"))
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "max"))
    (chat, screen), = ctx.shower.sent
    assert chat == 77 and "@max" in screen.html
    assert bot_deep.date_ru(subs.active(con, new).ends_at) in screen.html


def test_sub_notice_seat_removed_while_creating_invite(con, acc):
    owner, uid = add_user(con, "olga", None), add_user(con, "ann")
    subs.grant(con, owner, "echo", 30)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, now_ms()))
    ctx = make_ctx(acc, deep_chat_id=-100)

    async def delayed(chat, **kw):
        assert subs.remove_seat(con, owner, uid)
        return SimpleNamespace(invite_link="https://example.org/old")

    ctx.bot.create_chat_invite_link = delayed
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "olga"))
    assert subs.effective(con, uid) is None
    assert ctx.shower.sent == []
    assert con.execute("SELECT 1 FROM deep_chat WHERE user_id = ?", (uid,)).fetchone() is None


def test_sub_notice_admin_revoke_keeps_seat_without_new_grant(con, acc):
    owner, uid = add_user(con, "olga", None), add_user(con, "ann")
    subs.grant(con, owner, "echo", 30)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, now_ms()))
    subs.grant(con, uid, "ping", 30)
    subs.revoke(con, uid)
    assert subs.effective(con, uid).via == "seat"
    ctx = make_ctx(acc, deep_chat_id=-100)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "admin"))
    assert ctx.shower.sent == []


def test_sub_notice_recipient_changed_while_creating_invite(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "ping", 30)
    ctx = make_ctx(acc, deep_chat_id=-100)

    async def delayed(chat, **kw):
        con.execute("UPDATE users SET tg_id = 88 WHERE id = ?", (uid,))
        return SimpleNamespace(invite_link="https://example.org/old")

    ctx.bot.create_chat_invite_link = delayed
    asyncio.run(bot_deep.sub_notice(ctx, uid, "admin"))
    assert acc.by_id(uid).tg_id == 88
    assert ctx.shower.sent == []
    assert not bot_deep.may_join(con, 77)
    assert not bot_deep.may_join(con, 88)


def test_previous_invite_does_not_follow_a_new_telegram_binding(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "ping", 30)
    ctx = make_ctx(acc, deep_chat_id=-100)
    assert asyncio.run(bot_deep.invite(ctx, acc.by_id(uid)))
    assert bot_deep.may_join(con, 77)
    con.execute("UPDATE users SET tg_id = 88 WHERE id = ?", (uid,))
    assert not bot_deep.may_join(con, 77)
    assert not bot_deep.may_join(con, 88)
    assert asyncio.run(bot_deep.invite(ctx, acc.by_id(uid)))
    assert bot_deep.may_join(con, 88)


def test_canceled_seat_invite_does_not_register_an_unrelated_own_plan(con, acc):
    owner, uid = add_user(con, "olga", None), add_user(con, "ann")
    subs.grant(con, owner, "echo", 30)
    subs.grant(con, uid, "ping", 5)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, now_ms()))
    ctx = make_ctx(acc, deep_chat_id=-100)

    async def delayed(chat, **kw):
        subs.remove_seat(con, owner, uid)
        return SimpleNamespace(invite_link="https://example.org/old")

    ctx.bot.create_chat_invite_link = delayed
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "olga"))
    assert subs.effective(con, uid).via == "own"
    assert ctx.shower.sent == []
    assert not bot_deep.may_join(con, 77)


def test_receipt_not_sent_after_recipient_changed_during_invite(con, acc):
    uid = add_user(con, "ann")
    order = paid_order(con, uid)
    ctx = make_ctx(acc, deep_chat_id=-100)

    async def delayed(chat, **kw):
        con.execute("UPDATE users SET tg_id = 88 WHERE id = ?", (uid,))
        return SimpleNamespace(invite_link="https://example.org/old")

    ctx.bot.create_chat_invite_link = delayed
    asyncio.run(bot_deep.payment_notice(ctx, order.id, "paid"))
    assert acc.by_id(uid).tg_id == 88
    assert ctx.shower.sent == []


def test_revoked_balance_notice_does_not_describe_an_admin_grant(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "ping", 30, source="balance")
    subs.revoke(con, uid)
    subs.grant(con, uid, "echo", 30)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "balance"))
    assert ctx.shower.sent == []


def test_balance_notice_uses_paid_period_even_after_a_later_renewal(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "ping", 30)
    first = subs.grant(con, uid, "ping", 3 * subs.MONTH_DAYS, source="balance")
    second = subs.grant(con, uid, "ping", subs.MONTH_DAYS, source="balance")
    ctx = make_ctx(acc)
    for sub_id in (first, second):
        asyncio.run(bot_deep.sub_notice(ctx, uid, "balance", subscription_id=sub_id))
    (_, a), (_, b) = ctx.shower.sent
    assert "Срок: 3 мес." in a.html and "Срок: 1 мес." in b.html
    subs.revoke(con, uid)
    subs.grant(con, uid, "ping", 30, source="balance")
    asyncio.run(bot_deep.sub_notice(ctx, uid, "balance", subscription_id=second))
    assert len(ctx.shower.sent) == 2


def test_sub_notice_without_tg_or_user_is_silent(con, acc):
    uid = add_user(con, "ann", tg_id=None)
    subs.grant(con, uid, "echo", 30)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "admin"))
    asyncio.run(bot_deep.sub_notice(ctx, "u_nobody", "admin"))
    assert ctx.shower.sent == []


def test_sub_notice_send_failure_is_swallowed(con, acc):
    uid = add_user(con, "ann")
    subs.grant(con, uid, "echo", 30)
    ctx = make_ctx(acc)

    async def boom(chat_id, screen):
        raise RuntimeError("telegram лёг")
    ctx.shower.send = boom
    asyncio.run(bot_deep.sub_notice(ctx, uid, "admin"))


# ---- напоминания ----

def test_week_reminder_sent_once(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 10 * subs.DAY_MS)) == 0        # рано
    soon = t0 + 23 * subs.DAY_MS + 3600_000
    assert asyncio.run(bot_deep.send_reminders(ctx, soon)) == 1
    assert asyncio.run(bot_deep.send_reminders(ctx, soon + 1800_000)) == 0              # повторно не шлём
    (chat, screen), = ctx.shower.sent
    assert chat == 77 and "Подписка скоро закончится" in screen.html
    assert "Sonar Deep · Ping — осталось 7 дней, до " in screen.html
    assert [b.text for row in screen.kb for b in row] == ["Продлить"]
    assert screen.kb[0][0].url == "https://try-sonar.ru/account#subscription"
    assert not any(w in texts(screen) for w in FORBIDDEN)


def test_day_reminder_after_week_one(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.send_reminders(ctx, t0 + 23 * subs.DAY_MS + 3600_000))
    asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS + 3600_000))
    assert len(ctx.shower.sent) == 2
    assert "Подписка скоро закончится" in ctx.shower.sent[1][1].html
    assert "Sonar Deep · Ping — меньше суток, до " in ctx.shower.sent[1][1].html
    assert not any(w in texts(s) for _, s in ctx.shower.sent for w in FORBIDDEN)


def test_no_reminder_when_extension_is_paid(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    subs.grant(con, uid, "ping", 30, now=t0 + 5 * subs.DAY_MS)       # продление встало в очередь после первой
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 25 * subs.DAY_MS)) == 0
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS + 3600_000)) == 0
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 55 * subs.DAY_MS)) == 1     # у нового конца своё напоминание
    assert ctx.shower.sent[0][1].html.count("Подписка скоро закончится") == 1


def test_ended_message_once_after_end_only(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc, deep_chat_id=-100)
    end = t0 + 30 * subs.DAY_MS
    asyncio.run(bot_deep.send_reminders(ctx, end - 3 * subs.DAY_MS))                  # неделя
    asyncio.run(bot_deep.send_reminders(ctx, end - 3600_000))                         # сутки
    ctx.shower.sent.clear()
    assert asyncio.run(bot_deep.send_reminders(ctx, end - 1000)) == 0                 # ещё идёт, всё уже слали
    assert asyncio.run(bot_deep.send_reminders(ctx, end + 3600_000)) == 1
    assert asyncio.run(bot_deep.send_reminders(ctx, end + 7200_000)) == 0
    (_, screen), = ctx.shower.sent
    assert "Подписка истекла" in screen.html and "Что перестало работать" in screen.html
    assert "сведение" in screen.html and "эффекты звука" in screen.html and "Lounge" in screen.html
    assert [b.text for row in screen.kb for b in row] == ["Продлить"]
    assert not any(w in texts(screen) for w in FORBIDDEN)


def test_refund_does_not_send_ended_message(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms() - 10 * subs.DAY_MS
    sub_id = subs.grant(con, uid, "ping", 30, now=t0)
    now = t0 + 10 * subs.DAY_MS
    payments._cut(con, sub_id, now)                                   # возврат оборвал подписку сейчас
    assert subs.active(con, uid, now + 1) is None
    ctx = make_ctx(acc)
    for later in (1000, 3600_000, 2 * subs.DAY_MS):
        assert asyncio.run(bot_deep.send_reminders(ctx, now + later)) == 0
    assert ctx.shower.sent == []


def test_ended_message_without_group_has_no_lounge(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 30 * subs.DAY_MS + 3600_000)) == 1
    assert "lounge" not in texts(ctx.shower.sent[0][1])


def test_ended_long_ago_is_not_sent(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 40 * subs.DAY_MS)) == 0


def test_seat_holder_gets_no_reminders(con, acc):
    owner, member = add_user(con, "own", 1), add_user(con, "mem", 2)
    t0 = now_ms()
    subs.grant(con, owner, "echo", 30, now=t0)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (member, owner, t0))
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS))
    asyncio.run(bot_deep.send_reminders(ctx, t0 + 31 * subs.DAY_MS))
    assert {chat for chat, _ in ctx.shower.sent} == {1}


def test_no_tg_or_banned_gets_nothing(con, acc):
    a, b = add_user(con, "ann", None), add_user(con, "bob", 5)
    con.execute("UPDATE users SET banned = 1 WHERE id = ?", (b,))
    t0 = now_ms()
    for uid in (a, b):
        subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS)) == 0


# ---- сбой отправки, места, свежая выдача, способ оплаты ----

class FlakyShower(FakeShower):
    def __init__(self, error):
        super().__init__()
        self.error, self.calls = error, 0

    async def send(self, chat_id, screen):
        self.calls += 1
        if self.calls == 1:
            raise self.error
        await super().send(chat_id, screen)


def week_setup(con, acc, shower):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    ctx.shower = shower
    return uid, ctx, t0 + 23 * subs.DAY_MS + 3600_000


def test_network_failure_does_not_eat_reminder(con, acc):
    _, ctx, soon = week_setup(con, acc, FlakyShower(ConnectionError("net")))
    assert asyncio.run(bot_deep.send_reminders(ctx, soon)) == 0
    assert con.execute("SELECT COUNT(*) FROM deep_reminders").fetchone()[0] == 0
    assert asyncio.run(bot_deep.send_reminders(ctx, soon + 1800_000)) == 1          # следующий проход повторил
    assert asyncio.run(bot_deep.send_reminders(ctx, soon + 3600_000)) == 0
    assert len(ctx.shower.sent) == 1


def test_blocked_bot_is_not_retried(con, acc):
    from aiogram.exceptions import TelegramForbiddenError
    from aiogram.methods import SendMessage
    err = TelegramForbiddenError(SendMessage(chat_id=77, text="x"), "Forbidden: bot was blocked by the user")
    _, ctx, soon = week_setup(con, acc, FlakyShower(err))
    assert asyncio.run(bot_deep.send_reminders(ctx, soon)) == 0
    assert asyncio.run(bot_deep.send_reminders(ctx, soon + 1800_000)) == 0
    assert ctx.shower.calls == 1 and ctx.shower.sent == []


def test_no_week_or_day_when_also_has_seat_elsewhere(con, acc):
    owner, uid = add_user(con, "own", 1), add_user(con, "ann", 2)
    t0 = now_ms()
    subs.grant(con, owner, "echo", 90, now=t0)
    subs.grant(con, uid, "ping", 30, now=t0)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, t0))
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 23 * subs.DAY_MS + 3600_000)) == 0
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS + 3600_000)) == 0
    assert ctx.shower.sent == []


def test_no_week_or_day_right_after_short_manual_grant(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 2, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 3600_000)) == 0            # выдали час назад
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + subs.DAY_MS + 3600_000)) == 1   # сутки прошли — осталось меньше суток
    assert "меньше суток" in ctx.shower.sent[0][1].html


def test_renewal_right_now_is_not_a_fresh_grant(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    subs.grant(con, uid, "ping", 3, now=t0 + 29 * subs.DAY_MS)         # продлили; новый период начнётся на стыке
    assert not bot_deep._just_started(con, uid, t0 + 30 * subs.DAY_MS + 3600_000)


def test_renewal_after_week_reminder_silences_day_and_ended(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 23 * subs.DAY_MS + 3600_000)) == 1   # неделя ушла
    subs.grant(con, uid, "ping", 30, now=t0 + 24 * subs.DAY_MS)                                # потом продлили
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 29 * subs.DAY_MS + 3600_000)) == 0   # сутки старого конца не шлём
    assert asyncio.run(bot_deep.send_reminders(ctx, t0 + 30 * subs.DAY_MS + 3600_000)) == 0   # и «закончилась» тоже
    assert len(ctx.shower.sent) == 1


def test_each_stage_goes_once(con, acc):
    uid = add_user(con, "ann")
    t0 = now_ms()
    subs.grant(con, uid, "ping", 30, now=t0)
    ctx = make_ctx(acc)
    for when in (23 * subs.DAY_MS + 3600_000, 29 * subs.DAY_MS + 3600_000, 30 * subs.DAY_MS + 3600_000):
        assert asyncio.run(bot_deep.send_reminders(ctx, t0 + when)) == 1
        assert asyncio.run(bot_deep.send_reminders(ctx, t0 + when + 1800_000)) == 0
    assert len(ctx.shower.sent) == 3


# ---- экран напоминания ----

def card(kind, now_offset, group=None):
    settings = Settings(deep_chat_id=group) if group else Settings()
    ends = 1_800_000_000_000
    return bot_deep.reminder_screen(kind, None, settings, "echo", ends, ends - now_offset)


def test_card_week_has_title_plan_days_and_renew_button():
    screen = card("week", 5 * subs.DAY_MS - 1000)
    assert "<b>Подписка скоро закончится</b>" in screen.html
    assert "Sonar Deep · Echo — осталось 5 дней, до " in screen.html
    assert "<blockquote>" in screen.html
    btn, = screen.kb[0]
    assert btn.text == "Продлить" and btn.url == "https://try-sonar.ru/account#subscription"
    assert not any(w in texts(screen) for w in FORBIDDEN)


def test_card_day_says_less_than_a_day():
    screen = card("day", 3600_000)
    assert "<b>Подписка скоро закончится</b>" in screen.html
    assert "Sonar Deep · Echo — меньше суток, до " in screen.html
    assert screen.kb[0][0].url.endswith("/account#subscription")
    assert not any(w in texts(screen) for w in FORBIDDEN)


def test_card_ended_lists_lost_features_and_lounge_only_with_group():
    plain = card("ended", -3600_000)
    assert "<b>Подписка истекла</b>" in plain.html
    assert "Sonar Deep · Echo — закончилась " in plain.html
    assert "Продлить можно в кабинете на сайте." in plain.html
    assert "эффекты звука" in plain.html and "lounge" not in texts(plain)
    grouped = card("ended", -3600_000, group=-100)
    assert "Lounge" in grouped.html
    for screen in (plain, grouped):
        assert screen.kb[0][0].text == "Продлить" and screen.kb[0][0].url.endswith("/account#subscription")
        assert not any(w in texts(screen) for w in FORBIDDEN)


def test_method_names_cover_payments_methods():
    names = {2: "СБП", 3: "ЕРИП", 11: "карта", 12: "карта", 13: "крипта", 14: "SberPay"}
    assert set(payments.METHODS) <= set(bot_deep.METHOD_NAMES)
    assert bot_deep.METHOD_NAMES == names


def test_dates_are_moscow_time():
    ms = 1_767_218_400_000      # 2025-12-31 22:00 UTC = 1 января 2026, 01:00 МСК
    assert bot_deep.date_ru(ms) == "1 января 2026"



def test_receipt_separates_upgrade_expiry_and_paid_tail(con, acc, monkeypatch):
    uid = add_user(con, "ann")
    now = now_ms()
    day = subs.DAY_MS
    subs.grant(con, uid, "ping", 30, now=now - 18*day)
    order = paid_order(con, uid, plan="echo", period="1m")
    # paid_order uses real now; freeze the notice at the actual new row start.
    started = con.execute("SELECT started_at FROM subscriptions WHERE user_id=? AND plan='echo'",
                          (uid,)).fetchone()[0]
    monkeypatch.setattr(bot_deep, "now_ms", lambda: started)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.payment_notice(ctx, order.id, "paid"))
    (_, screen), = ctx.shower.sent
    assert f"Текущий тариф Echo до: {bot_deep.date_ru(started + 30*day)}" in screen.html
    assert f"Затем Ping с: {bot_deep.date_ru(started + 30*day)}" in screen.html
    assert f"Действует до: {bot_deep.date_ru(now + 42*day)} (Sonar Deep в целом)" in screen.html


def test_seat_notice_does_not_expose_owners_next_paid_plan(con, acc, monkeypatch):
    owner, uid = add_user(con, "owner", None), add_user(con, "ann")
    now = now_ms()
    day = subs.DAY_MS
    subs.grant(con, owner, "echo", 30, now=now - day)
    subs.grant(con, owner, "pod", 5, now=now)
    con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, now))
    monkeypatch.setattr(bot_deep, "now_ms", lambda: now)
    ctx = make_ctx(acc)
    asyncio.run(bot_deep.sub_notice(ctx, uid, "seat", "owner"))
    (_, screen), = ctx.shower.sent
    assert "Затем Echo" not in screen.html
    assert f"Действует до: {bot_deep.date_ru(now + 5*day)}" in screen.html
