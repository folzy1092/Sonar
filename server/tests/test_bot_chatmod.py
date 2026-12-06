"""Модерация в группах (bot/chatmod.py): /ban /unban /mute /unmute /kick, срок с месяцами и годами, ник → ID."""
import asyncio
import itertools
from datetime import datetime, timezone
from types import SimpleNamespace

import pytest
from tests._botme import bot_me
from aiogram.dispatcher.event.bases import UNHANDLED
from aiogram.exceptions import TelegramBadRequest, TelegramForbiddenError
from aiogram.filters import CommandObject
from aiogram.methods import BanChatMember, SendMessage
from aiogram.types import Chat, ChatPermissions, Message, Update, User

from sonar import bans
from sonar.bot import chatmod as C
from sonar.bot import moderation as M
from sonar.config import Settings

OWNER, ADMIN, ADMIN2, HELPER, VICTIM, BOT_ID = 1, 50, 51, 60, 700, 99
DAY = bans.DAY
NOW = int(datetime(2026, 12, 6, 12, 0, tzinfo=timezone.utc).timestamp() * 1000)   # 15:00 МСК
_numbers = itertools.count(1)


@pytest.fixture(autouse=True)
def fresh(monkeypatch):
    C._status_cache.clear()
    C._seen_cache.clear()
    monkeypatch.setattr(C, "now_ms", lambda: NOW)


# ---- заглушки ----

def err(cls, text, method=None):
    return cls(method=method or BanChatMember(chat_id=1, user_id=2), message=text)


class FakeBot:
    id = BOT_ID

    def __init__(self, statuses=None, fail=None, permissions=None, usernames=None):
        self.calls = []
        self.statuses = {ADMIN: "administrator", ADMIN2: "administrator", **(statuses or {})}
        self.no_restrict: set[int] = set()   # админы без права банить
        self.fail = fail or {}
        self.permissions = permissions
        self.usernames = usernames or {}

    async def _do(self, name, **kw):
        self.calls.append((name, kw))
        if name in self.fail:
            raise self.fail[name]
        return True

    async def get_chat_member(self, chat_id, user_id):
        self.calls.append(("get_chat_member", {"user_id": user_id}))
        status = self.statuses.get(user_id, "member")
        return SimpleNamespace(status=status, can_restrict_members=user_id not in self.no_restrict,
                               user=SimpleNamespace(id=user_id, username=self.usernames.get(user_id)))

    async def get_chat(self, chat_id):
        self.calls.append(("get_chat", {}))
        return SimpleNamespace(permissions=self.permissions)

    async def ban_chat_member(self, **kw):
        return await self._do("ban", **kw)

    async def unban_chat_member(self, **kw):
        return await self._do("unban", **kw)

    async def restrict_chat_member(self, **kw):
        return await self._do("restrict", **kw)

    def acts(self):
        return [(n, kw) for n, kw in self.calls if n not in ("get_chat_member", "get_chat")]

    def count(self, name):
        return sum(1 for n, _ in self.calls if n == name)


class FakeShower:
    def __init__(self, dm_fail=None):
        self.sent = []
        self.dm_fail = dm_fail

    async def send(self, chat_id, screen, reply_to=None):
        if self.dm_fail and chat_id == VICTIM:
            raise self.dm_fail
        self.sent.append((chat_id, screen.html, reply_to))

    def chat(self):
        return [html for cid, html, _ in self.sent if cid < 0]

    def dms(self):
        return [html for cid, html, _ in self.sent if cid > 0]


def add_user(con, login, tg_id=None, tg_username=None):
    uid = f"u_{login}"
    con.execute("INSERT INTO users (id, number, login, username, display_name, created_at, tg_id, tg_username)"
                " VALUES (?,?,?,?,?,?,?,?)", (uid, next(_numbers), login, login, login, 1, tg_id, tg_username))
    return uid


def make_ctx(con, bot=None, shower=None):
    return SimpleNamespace(bot=bot or FakeBot(), shower=shower or FakeShower(), accounts=SimpleNamespace(con=con),
                           settings=Settings(owner_tg_id=OWNER), is_owner=lambda tg: tg == OWNER)


def person(uid, username=None, is_bot=False, name="Вася"):
    return SimpleNamespace(id=uid, username=username, is_bot=is_bot, full_name=name)


def msg(who=ADMIN, reply=None, title="Sonar Chat", sender_chat=None):
    return SimpleNamespace(chat=SimpleNamespace(id=-100, type="supergroup", title=title), from_user=person(who),
                           sender_chat=sender_chat, reply_to_message=reply, message_id=10)


def reply_to(uid, username=None, **kw):
    return SimpleNamespace(from_user=person(uid, username, **kw), sender_chat=None, forum_topic_created=None)


def run(ctx, cmd, args=None, **kw):
    m = msg(**kw)
    asyncio.run(C.cmd_moderate(m, CommandObject(command=cmd, args=args), ctx))
    return m


# ---- срок ----

@pytest.mark.parametrize("text,expect", [
    ("15min", 15 * 60_000), ("15h", 15 * 3600_000), ("15d", 15 * DAY), ("6mo", 6 * 30 * DAY), ("1y", 365 * DAY),
    ("2мес", 60 * DAY), ("1год", 365 * DAY), ("3года", 3 * 365 * DAY), ("5лет", 5 * 365 * DAY), ("1month", 30 * DAY),
    ("2 months", 60 * DAY), ("1месяц", 30 * DAY), ("4месяца", 120 * DAY), ("9месяцев", 270 * DAY), ("1г", 365 * DAY),
    ("2yr", 730 * DAY), ("3years", 3 * 365 * DAY), ("1mon", 30 * DAY),
    # старые формы работают как раньше; «mo» / «мес» не стали минутами, «м» — по-прежнему минуты
    ("30м", 30 * 60_000), ("2ч", 2 * 3600_000), ("3д", 3 * DAY), ("1н", 7 * DAY), ("1m", 60_000), ("5мин", 5 * 60_000),
    ("1w", 7 * DAY), ("2нед", 14 * DAY), ("1mo", 30 * DAY)])
def test_parse_duration_units(text, expect):
    assert bans.parse_duration(text) == (True, expect)


def test_parse_duration_still_rejects_words_and_zero():
    for text in ("0mo", "спам", "год", "mo", "12", "1yy", "1мс", ""):
        assert bans.parse_duration(text) == (False, None), text
    assert bans.parse_duration("навсегда") == (True, None)


def test_split_args_takes_two_word_month_and_year():
    assert bans.split_args("mira 6 mo спам") == ("mira", 180 * DAY, "спам")
    assert bans.split_args("mira 1 год флуд") == ("mira", 365 * DAY, "флуд")


def test_until_for_limits_match_telegram():
    assert C.until_for(None, NOW) == (0, None)
    assert C.until_for(10_000, NOW) == (0, None)                      # короче 30 с
    assert C.until_for(7 * DAY, NOW) == ((NOW + 7 * DAY) // 1000, NOW + 7 * DAY)
    assert C.until_for(365 * DAY, NOW)[1] == NOW + 365 * DAY          # 1y — ещё срок
    assert C.until_for(366 * DAY, NOW)[1] == NOW + 366 * DAY
    assert C.until_for(366 * DAY + 1, NOW) == (0, None)               # дольше — навсегда
    assert C.until_for(99999 * 365 * DAY, NOW) == (0, None)


# ---- цель ----

def find(con, args, reply=None):
    return C.find_target(make_ctx(con), msg(reply=reply), args)


def test_target_from_reply_ignores_text_target(con):
    t, rest, error = find(con, "7д спам", reply=reply_to(VICTIM, "vasya"))
    assert (t.id, t.label, rest, error) == (VICTIM, "@vasya", "7д спам", None)


def test_target_reply_without_username_uses_name(con):
    t, _, _ = find(con, "", reply=reply_to(VICTIM, None))
    assert t.label == "Вася"


def test_target_from_seen_username_case_insensitive(con):
    con.execute("INSERT INTO tg_seen (username, tg_id, seen_at) VALUES ('Vasya', ?, 1)", (VICTIM,))
    t, rest, error = find(con, "@vasya 7д спам")
    assert (t.id, rest, error) == (VICTIM, "7д спам", None)


def test_target_from_sonar_account(con):
    add_user(con, "petya", tg_id=VICTIM, tg_username="Petya_X")
    t, rest, _ = find(con, "@petya_x навсегда")
    assert (t.id, rest) == (VICTIM, "навсегда")


def test_target_from_numeric_id(con):
    t, rest, _ = find(con, "12345 спам")
    assert (t.id, t.label, rest) == (12345, "ID 12345", "спам")


def test_target_unknown_username_and_empty(con):
    t, _, error = find(con, "@nobody_here")
    assert t is None and "Не знаю @nobody_here: пусть напишет в чат или укажи ID" in error
    t, _, error = find(con, None)
    assert t is None and "Ответь на сообщение" in error
    assert find(con, "абракадабра")[0] is None


def test_reply_to_forum_topic_service_message_is_not_a_target(con):
    topic = SimpleNamespace(from_user=person(ADMIN2, "creator"), sender_chat=None, forum_topic_created=object())
    t, _, _ = find(con, "@nobody", reply=topic)
    assert t is None                                                  # ушли в разбор текста, а не в автора темы
    con.execute("INSERT INTO tg_seen (username, tg_id, seen_at) VALUES ('vasya', ?, 1)", (VICTIM,))
    assert find(con, "@vasya", reply=topic)[0].id == VICTIM


def test_reply_to_channel_post_has_no_person(con):
    post = SimpleNamespace(from_user=person(777000), sender_chat=SimpleNamespace(id=-5), forum_topic_created=None)
    t, _, error = find(con, "", reply=post)
    assert t is None and "не от человека" in error


# ---- кто может ----

def test_stranger_is_ignored_completely(con):
    ctx = make_ctx(con)
    run(ctx, "ban", "@vasya", who=VICTIM + 1)
    run(ctx, "mute", "12 1h", who=VICTIM + 1)
    assert ctx.shower.sent == [] and ctx.bot.acts() == []             # ни ответа, ни бана; сообщение не удаляем


def test_message_from_chat_or_anonymous_admin_is_ignored(con):
    ctx = make_ctx(con)
    run(ctx, "ban", str(VICTIM), sender_chat=SimpleNamespace(id=-100))
    assert ctx.shower.sent == [] and ctx.bot.acts() == [] and ctx.bot.count("get_chat_member") == 0
    m = msg()
    m.from_user = None
    asyncio.run(C.cmd_moderate(m, CommandObject(command="ban", args=str(VICTIM)), ctx))
    assert ctx.bot.acts() == []


def test_owner_chat_admin_and_staff_helper_can(con):
    uid = add_user(con, "helper", tg_id=HELPER)
    con.execute("INSERT INTO staff (user_id, perms, granted_at, granted_by) VALUES (?,?,?,?)", (uid, "moderation", 1, "owner"))
    for who in (OWNER, ADMIN, HELPER):
        ctx = make_ctx(con)
        run(ctx, "ban", str(VICTIM), who=who)
        assert [n for n, _ in ctx.bot.acts()] == ["ban"], who


def test_helper_without_moderation_right_is_ignored(con):
    uid = add_user(con, "helper", tg_id=HELPER)
    con.execute("INSERT INTO staff (user_id, perms, granted_at, granted_by) VALUES (?,?,?,?)", (uid, "panel", 1, "owner"))
    ctx = make_ctx(con)
    run(ctx, "ban", str(VICTIM), who=HELPER)
    assert ctx.bot.acts() == [] and ctx.shower.sent == []


def test_admin_status_is_cached_for_a_minute(con, monkeypatch):
    ctx = make_ctx(con)
    clock = [1000.0]
    monkeypatch.setattr(C.time, "monotonic", lambda: clock[0])
    run(ctx, "unban", str(VICTIM))
    run(ctx, "unban", str(VICTIM))
    assert ctx.bot.count("get_chat_member") == 3                      # админ один раз + цель дважды (цель всегда свежая)
    clock[0] += C.ADMIN_TTL_S + 1
    run(ctx, "unban", str(VICTIM))
    assert ctx.bot.count("get_chat_member") == 5                      # админ спросили заново
    assert C.ADMIN_TTL_S == 60


def test_not_admin_is_never_cached_so_new_admin_can_at_once(con):
    bot = FakeBot()
    ctx = make_ctx(con, bot)
    run(ctx, "ban", str(VICTIM), who=ADMIN + 100)                     # ещё не админ — тишина
    assert bot.acts() == [] and ctx.shower.sent == []
    bot.statuses[ADMIN + 100] = "administrator"                        # назначили админом
    run(ctx, "ban", str(VICTIM), who=ADMIN + 100)
    assert [n for n, _ in bot.acts()] == ["ban"]


def test_admin_without_ban_right_cannot_moderate(con):
    bot = FakeBot()
    bot.no_restrict.add(ADMIN)                                         # админ, но банить Telegram ему не даёт
    ctx = make_ctx(con, bot)
    run(ctx, "ban", str(VICTIM))
    assert bot.acts() == [] and ctx.shower.sent == []


def test_removed_admin_loses_the_right_within_a_minute(con, monkeypatch):
    bot = FakeBot()
    ctx = make_ctx(con, bot)
    clock = [1000.0]
    monkeypatch.setattr(C.time, "monotonic", lambda: clock[0])
    run(ctx, "ban", str(VICTIM))
    bot.statuses[ADMIN] = "member"                                     # сняли
    clock[0] += C.ADMIN_TTL_S + 1
    run(ctx, "ban", str(VICTIM))
    assert [n for n, _ in bot.acts()] == ["ban"]                       # второй раз бан не прошёл


def test_actor_status_lookup_failure_means_ignore(con):
    bot = FakeBot(fail={})
    async def broken(chat_id, user_id):
        raise err(TelegramBadRequest, "Bad Request: chat not found")
    bot.get_chat_member = broken
    ctx = make_ctx(con, bot)
    run(ctx, "ban", str(VICTIM))
    assert ctx.shower.sent == [] and bot.acts() == []


# ---- команды ----

def test_ban_with_duration_and_reason(con):
    ctx = make_ctx(con)
    m = run(ctx, "ban", f"{VICTIM} 7д спам в чате")
    (name, kw), = ctx.bot.acts()
    assert name == "ban" and kw == {"chat_id": -100, "user_id": VICTIM, "until_date": (NOW + 7 * DAY) // 1000}
    (line,), (dm,) = ctx.shower.chat(), ctx.shower.dms()
    assert f"ID {VICTIM} — бан до 13.12 15:00 МСК. Причина: спам в чате." in line
    assert dm == "Доступ к чату «Sonar Chat» ограничен: бан до 13.12 15:00 МСК. Причина: спам в чате."
    assert ctx.shower.sent[0][2] == m.message_id                       # ответ — реплаем на команду


def test_ban_without_duration_is_forever_and_without_reason_has_no_reason_line(con):
    ctx = make_ctx(con)
    run(ctx, "ban", str(VICTIM))
    (_, kw), = ctx.bot.acts()
    assert kw["until_date"] == 0
    assert ctx.shower.chat()[0].endswith("бан навсегда.")
    assert ctx.shower.dms() == ["Доступ к чату «Sonar Chat» ограничен: бан навсегда."]


def test_ban_over_366_days_is_written_as_forever(con):
    ctx = make_ctx(con)
    run(ctx, "ban", f"{VICTIM} 400д")
    run(ctx, "ban", f"{VICTIM} 2y")
    assert [kw["until_date"] for _, kw in ctx.bot.acts()] == [0, 0]
    assert all("навсегда" in html and " до " not in html for html in ctx.shower.chat() + ctx.shower.dms())


def test_ban_one_year_shows_date_with_year(con):
    ctx = make_ctx(con)
    run(ctx, "ban", f"{VICTIM} 1y")
    (_, kw), = ctx.bot.acts()
    assert kw["until_date"] == (NOW + 365 * DAY) // 1000
    assert "до 06.12.2027 15:00 МСК" in ctx.shower.chat()[0]


def test_mute_restricts_everything_until_date(con):
    ctx = make_ctx(con)
    run(ctx, "mute", f"{VICTIM} 6mo флуд")
    (name, kw), = ctx.bot.acts()
    assert name == "restrict" and kw["until_date"] == (NOW + 180 * DAY) // 1000
    perms = kw["permissions"]
    assert isinstance(perms, ChatPermissions) and not any(getattr(perms, f) for f in ChatPermissions.model_fields)
    assert "мут до 04.06.2027 15:00 МСК. Причина: флуд." in ctx.shower.chat()[0]
    assert ctx.shower.dms()[0].startswith("Доступ к чату «Sonar Chat» ограничен: мут до ")


def test_mute_forever_by_default(con):
    ctx = make_ctx(con)
    run(ctx, "mute", str(VICTIM))
    assert ctx.bot.acts()[0][1]["until_date"] == 0 and ctx.shower.chat()[0].endswith("мут навсегда.")


def test_unban_only_if_banned_and_ignores_extra_args(con):
    ctx = make_ctx(con, FakeBot(statuses={VICTIM: "kicked"}))
    run(ctx, "unban", f"{VICTIM} 7д пожалели")
    (name, kw), = ctx.bot.acts()
    assert name == "unban" and kw == {"chat_id": -100, "user_id": VICTIM, "only_if_banned": True}
    assert ctx.shower.chat()[0].endswith("разбанен.") and "Причина" not in ctx.shower.chat()[0]
    assert ctx.shower.dms() == ["Ограничение в чате «Sonar Chat» снято."]


def test_unmute_restores_chat_default_permissions(con):
    chat_perms = ChatPermissions(can_send_messages=True, can_send_polls=False)
    ctx = make_ctx(con, FakeBot(permissions=chat_perms, statuses={VICTIM: "restricted"}))
    run(ctx, "unmute", str(VICTIM))
    (name, kw), = ctx.bot.acts()
    assert name == "restrict" and kw["permissions"] is chat_perms and "until_date" not in kw
    assert ctx.shower.chat()[0].endswith("мут снят.")
    assert ctx.shower.dms() == ["Ограничение в чате «Sonar Chat» снято."]


def test_unmute_without_chat_permissions_allows_usual_things(con):
    ctx = make_ctx(con, FakeBot(permissions=None))
    run(ctx, "unmute", str(VICTIM))
    perms = ctx.bot.acts()[0][1]["permissions"]
    for field in ("can_send_messages", "can_send_photos", "can_send_polls", "can_send_other_messages", "can_add_web_page_previews"):
        assert getattr(perms, field) is True, field


def test_kick_is_ban_then_unban_and_takes_no_duration(con):
    ctx = make_ctx(con)
    run(ctx, "kick", f"{VICTIM} 7д спам")
    assert [(n, kw) for n, kw in ctx.bot.acts()] == [
        ("ban", {"chat_id": -100, "user_id": VICTIM}),
        ("unban", {"chat_id": -100, "user_id": VICTIM, "only_if_banned": True})]
    assert "кикнут. Причина: 7д спам." in ctx.shower.chat()[0]        # у kick «7д» — уже часть причины, срока нет
    assert ctx.shower.dms() == ["Тебя удалили из чата «Sonar Chat». Причина: 7д спам."]


def test_kick_where_unban_fails_says_so(con):
    ctx = make_ctx(con, FakeBot(fail={"unban": err(TelegramBadRequest, "Bad Request: oops")}))
    run(ctx, "kick", str(VICTIM))
    assert "забанен, а не кикнут" in ctx.shower.chat()[0] and ctx.shower.dms() == []


def test_command_on_reply_with_duration(con):
    ctx = make_ctx(con)
    run(ctx, "mute", "30м", reply=reply_to(VICTIM, "vasya"))
    (_, kw), = ctx.bot.acts()
    assert kw["user_id"] == VICTIM and kw["until_date"] == (NOW + 30 * 60_000) // 1000
    assert "@vasya — мут до 06.12 15:30 МСК." in ctx.shower.chat()[0]


def test_html_in_reason_and_chat_title_is_escaped(con):
    ctx = make_ctx(con)
    run(ctx, "ban", f"{VICTIM} <b>x</b>", title="A <i>B</i>")
    assert "<b>x</b>" not in ctx.shower.chat()[0] and "&lt;b&gt;x&lt;/b&gt;" in ctx.shower.chat()[0]
    assert "«A &lt;i&gt;B&lt;/i&gt;»" in ctx.shower.dms()[0]


# ---- личка только тому, кто был в чате ----

@pytest.mark.parametrize("cmd,args", [("ban", "7д спам"), ("mute", "1h"), ("kick", "спам"), ("unban", ""), ("unmute", "")])
def test_no_dm_to_person_who_was_not_in_the_chat(con, cmd, args):
    ctx = make_ctx(con, FakeBot(statuses={VICTIM: "left"}))
    run(ctx, cmd, f"{VICTIM} {args}")
    assert len(ctx.bot.acts()) >= 1 and len(ctx.shower.chat()) == 1    # действие и ответ в чате есть
    assert ctx.shower.dms() == []                                      # а лички нет


def test_unban_of_not_banned_and_unmute_of_not_restricted_send_no_dm(con):
    ctx = make_ctx(con)                                                # VICTIM — обычный участник
    run(ctx, "unban", str(VICTIM))
    run(ctx, "unmute", str(VICTIM))
    assert ctx.shower.dms() == []


@pytest.mark.parametrize("cmd,was", [("ban", "member"), ("ban", "restricted"), ("mute", "member"), ("kick", "restricted"),
                                     ("unban", "kicked"), ("unmute", "restricted")])
def test_dm_goes_when_person_was_in_the_chat(con, cmd, was):
    ctx = make_ctx(con, FakeBot(statuses={VICTIM: was}))
    run(ctx, cmd, str(VICTIM))
    assert len(ctx.shower.dms()) == 1


# ---- ник сменился ----

def test_stale_username_is_refused_and_shows_id_when_fresh(con):
    con.execute("INSERT INTO tg_seen (username, tg_id, seen_at) VALUES ('old_nick', ?, 1)", (VICTIM,))
    ctx = make_ctx(con, FakeBot(usernames={VICTIM: "new_nick"}))
    run(ctx, "ban", "@old_nick спам")
    assert ctx.bot.acts() == [] and ctx.shower.dms() == []
    assert ctx.shower.chat()[0].endswith("Ник сменился, укажи ID.")
    ctx = make_ctx(con, FakeBot(usernames={VICTIM: None}))             # ник убрали совсем
    run(ctx, "ban", "@old_nick")
    assert ctx.bot.acts() == [] and "Ник сменился" in ctx.shower.chat()[0]


def test_matching_username_case_insensitive_passes_and_line_has_id(con):
    con.execute("INSERT INTO tg_seen (username, tg_id, seen_at) VALUES ('Vasya', ?, 1)", (VICTIM,))
    ctx = make_ctx(con, FakeBot(usernames={VICTIM: "vasya"}))
    run(ctx, "mute", "@VASYA 1h")
    assert [n for n, _ in ctx.bot.acts()] == ["restrict"]
    assert f"@VASYA (ID {VICTIM}) — мут до 06.12 16:00 МСК." in ctx.shower.chat()[0]


def test_target_by_id_or_reply_skips_username_check(con):
    ctx = make_ctx(con, FakeBot(usernames={VICTIM: "whatever"}))
    run(ctx, "ban", str(VICTIM))
    run(ctx, "ban", "", reply=reply_to(VICTIM, "stale"))
    assert [n for n, _ in ctx.bot.acts()] == ["ban", "ban"]


# ---- нельзя ----

@pytest.mark.parametrize("cmd", ["ban", "mute", "kick", "unban", "unmute"])
def test_cannot_touch_chat_admin_owner_self_or_bot(con, cmd):
    ctx = make_ctx(con)
    run(ctx, cmd, str(ADMIN2))                                         # админ чата
    run(ctx, cmd, str(OWNER))                                          # владелец
    run(ctx, cmd, str(ADMIN))                                          # сам себя
    run(ctx, cmd, str(BOT_ID))                                         # бот
    run(ctx, cmd, "", reply=reply_to(5, "somebot", is_bot=True))       # бот по реплаю
    assert ctx.bot.acts() == [] and ctx.shower.dms() == []
    assert [("админов" in x.lower(), "владельца" in x.lower(), "себя" in x.lower(), "ботов" in x.lower()) for x in ctx.shower.chat()[:4]] == [
        (True, False, False, False), (False, True, False, False), (False, False, True, False), (False, False, False, True)]
    assert len(ctx.shower.chat()) == 5


def test_creator_status_is_protected_too(con):
    ctx = make_ctx(con, FakeBot(statuses={VICTIM: "creator"}))
    run(ctx, "ban", str(VICTIM))
    assert ctx.bot.acts() == []


# ---- сбои ----

def test_dm_failure_does_not_break_the_command(con):
    for fail in (err(TelegramForbiddenError, "Forbidden: bot can't initiate conversation with a user", SendMessage(chat_id=1, text="x")),
                 err(TelegramBadRequest, "Bad Request: chat not found", SendMessage(chat_id=1, text="x"))):
        ctx = make_ctx(con, shower=FakeShower(dm_fail=fail))
        run(ctx, "ban", f"{VICTIM} 1д")
        assert [n for n, _ in ctx.bot.acts()] == ["ban"] and len(ctx.shower.chat()) == 1 and ctx.shower.dms() == []


def test_bot_without_rights_gets_short_answer_and_no_dm(con):
    ctx = make_ctx(con, FakeBot(fail={"ban": err(TelegramBadRequest, "Bad Request: not enough rights to restrict/unrestrict chat member")}))
    run(ctx, "ban", str(VICTIM))
    assert ctx.shower.chat()[0].endswith("Не вышло: у бота нет прав банить.") and ctx.shower.dms() == []
    ctx = make_ctx(con, FakeBot(fail={"restrict": err(TelegramBadRequest, "Bad Request: CHAT_ADMIN_REQUIRED")}))
    run(ctx, "mute", str(VICTIM))
    assert ctx.shower.chat()[0].endswith("Не вышло: у бота нет прав ограничивать.")


def test_other_telegram_errors_do_not_leak_details(con):
    ctx = make_ctx(con, FakeBot(fail={"ban": err(TelegramBadRequest, "Bad Request: something secret 12345")}))
    run(ctx, "ban", str(VICTIM))
    assert ctx.shower.chat()[0].endswith("Не вышло: Telegram отказал.") and "12345" not in ctx.shower.chat()[0]


# ---- tg_seen ----

def seen(con):
    return {r["username"]: r["tg_id"] for r in con.execute("SELECT username, tg_id FROM tg_seen")}


def test_seen_gate_records_author_and_replied_user_and_passes_event_on(con):
    ctx = make_ctx(con)
    m = SimpleNamespace(chat=SimpleNamespace(type="supergroup"), from_user=person(5, "Anna"),
                        reply_to_message=SimpleNamespace(from_user=person(6, "bob")))
    passed = []

    async def handler(event, data):
        passed.append(event)
        return "next"

    assert asyncio.run(C.seen_gate(handler, m, {"ctx": ctx})) == "next" and passed == [m]
    assert seen(con) == {"Anna": 5, "bob": 6}


def test_seen_gate_skips_bots_private_chats_and_people_without_username(con):
    ctx = make_ctx(con)

    async def handler(event, data):
        return None

    for chat_type, user in (("private", person(5, "anna")), ("supergroup", person(6, "somebot", is_bot=True)),
                            ("supergroup", person(7, None)), ("supergroup", None)):
        m = SimpleNamespace(chat=SimpleNamespace(type=chat_type), from_user=user, reply_to_message=None)
        asyncio.run(C.seen_gate(handler, m, {"ctx": ctx}))
    assert seen(con) == {}


def test_seen_username_change_replaces_old_row_and_taken_username_moves(con):
    C.remember(con, person(5, "old_name"))
    C.remember(con, person(5, "new_name"))
    assert seen(con) == {"new_name": 5}
    C.remember(con, person(8, "NEW_NAME"))                            # ник достался другому человеку
    assert {k.lower(): v for k, v in seen(con).items()} == {"new_name": 8}
    assert C.resolve_username(con, "new_name") == 8


def test_seen_gate_failure_does_not_stop_the_event(con):
    passed = []

    async def handler(event, data):
        passed.append(1)

    m = SimpleNamespace(chat=SimpleNamespace(type="supergroup"), from_user=person(5, "x"), reply_to_message=None)
    asyncio.run(C.seen_gate(handler, m, {}))                          # в data нет ctx
    assert passed == [1]


def test_seen_is_not_rewritten_on_every_message(con, monkeypatch):
    C.remember(con, person(5, "anna"))
    con.execute("UPDATE tg_seen SET seen_at = 1")
    C.remember(con, person(5, "anna"))
    assert con.execute("SELECT seen_at FROM tg_seen").fetchone()[0] == 1


# ---- маршрутизация: группа и личка не путаются ----

HIT: list[str] = []


def probe(router, monkeypatch, names=None):
    for ob in router.message.handlers:
        name = getattr(ob.callback, "__name__", "")
        if names is None or name in names:
            async def fake(*a, _n=name, **kw):
                HIT.append(_n)
            fake.__name__ = name
            monkeypatch.setattr(ob, "callback", fake)


def feed(router, text, chat_type, con):
    HIT.clear()
    n = len(text.split()[0])
    chat = Chat(id=-100 if chat_type != "private" else 5, type=chat_type)
    message = Message(message_id=1, date=0, chat=chat, from_user=User(id=5, is_bot=False, first_name="x", username="Anna"),
                      text=text, entities=[{"type": "bot_command", "offset": 0, "length": n}])
    ctx = make_ctx(con)

    async def go():
        from aiogram import Bot
        bot = Bot("1:AAA")
        bot._me = bot_me()
        try:
            return await router.propagate_event("message", message, bot=bot, ctx=ctx, event_update=Update(update_id=1, message=message))
        finally:
            await bot.session.close()

    return asyncio.run(go())


def test_group_commands_go_to_chatmod_and_not_to_account_bans(con, monkeypatch):
    probe(C.router, monkeypatch)
    probe(M.router, monkeypatch)
    for text in ("/ban @x", "/unban 5", "/mute 5 1h", "/unmute 5", "/kick 5", "/ban@SonarMusicApp @x"):
        assert feed(C.router, text, "supergroup", con) is not UNHANDLED and HIT == ["cmd_moderate"], text
    assert feed(C.router, "/ban@OtherBot @x", "supergroup", con) is UNHANDLED       # чужому боту — не наша
    # а в личке /ban — не chatmod, а блокировка аккаунта
    assert feed(C.router, "/ban mira", "private", con) is UNHANDLED
    assert feed(M.router, "/ban mira", "private", con) is not UNHANDLED and HIT == ["cmd_ban"]


def test_account_ban_commands_do_nothing_in_groups(con, monkeypatch):
    probe(M.router, monkeypatch)
    for text in ("/ban mira", "/unban mira", "/rban 5", "/runban 5", "/who mira", "/banned", "/zerobal mira"):
        assert feed(M.router, text, "supergroup", con) is UNHANDLED and HIT == [], text
        assert feed(M.router, text, "private", con) is not UNHANDLED and len(HIT) == 1, text


def test_chatmod_does_not_swallow_other_group_events(con, monkeypatch):
    probe(C.router, monkeypatch)
    assert feed(C.router, "/status", "supergroup", con) is UNHANDLED and HIT == []
    assert feed(C.router, "/start", "group", con) is UNHANDLED and HIT == []
    assert seen(con) == {"Anna": 5}                                    # зато ник подсмотрен
    assert feed(C.router, "/status", "private", con) is UNHANDLED and seen(con) == {"Anna": 5}
