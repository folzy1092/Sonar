"""Бот: вход нового устройства и привязка Telegram по ссылкам из приложения (BOT.md §3, handlers `start_link`)."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar import sessions
from sonar.bot import handlers as H
from sonar.bot import h_link as HL
from sonar.bot.h_link import APPROVE_DELAY_MS

PHONE = {"id": "uuid-phone", "name": "iPhone 15 Pro", "platform": "ios", "os": "iOS 18.1", "app_version": "1.0", "build": 1}


class FakeShower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append(screen)
        return SimpleNamespace(chat=SimpleNamespace(id=chat_id))

    async def edit(self, msg, screen):
        self.shown.append(screen)
        return msg

    async def edit_markup(self, msg, screen):
        self.shown.append(screen)


def tg(uid, username="mira_tg"):
    return SimpleNamespace(id=uid, username=username)


def message(user):
    return SimpleNamespace(chat=SimpleNamespace(id=user.id), from_user=user)


def query(data, user):
    answers = []

    async def answer(*a, **k):
        answers.append((a, k))

    return SimpleNamespace(data=data, from_user=user, message=message(user), answer=answer, answers=answers)


def age(con, code, ms=APPROVE_DELAY_MS + 100):
    """Сдвинуть создание ссылки в прошлое: порог «Разрешить» уже прошёл."""
    con.execute("UPDATE auth_links SET created_at = created_at - ? WHERE code_hash = ?", (ms, sessions._h(code)))


def labels(screen):
    return [b.text for row in screen.kb for b in row]


@pytest.fixture
def ctx(acc):
    return SimpleNamespace(accounts=acc, shower=FakeShower())


@pytest.fixture
def run(monkeypatch):
    loop = asyncio.new_event_loop()
    # отсчёт «Разрешить» — фоновая задача; в тесте ждать её незачем (сама она проверяется напрямую).
    class Skipped:
        def add_done_callback(self, _cb):
            pass

    def skip(coro):
        coro.close()
        return Skipped()
    monkeypatch.setattr(H.asyncio, "create_task", skip)
    yield loop.run_until_complete
    loop.close()


def test_device_login_approved_by_linked_telegram(ctx, acc, con, run):
    user = run(acc.register("mira", "secret-pass"))
    acc.link_tg(user, 777, "mira_tg")
    code, _ = sessions.new_link(con, "device", PHONE)
    run(H.start_link(ctx, message(tg(777)), f"link_{code}"))
    assert "Авторизация в аккаунт" in ctx.shower.shown[-1].html
    age(con, code)
    run(H.link_button(query(f"lk:a:{code}", tg(777)), ctx))
    link = sessions.get_link(con, code)
    assert link.status == "approved" and link.user_id == user.id
    assert sessions.claim(con, link)  # новое устройство забирает сессию
    # второй раз — уже нечего разрешать
    run(H.link_button(query(f"lk:a:{code}", tg(777)), ctx))
    assert "истекла" in ctx.shower.shown[-1].html


def test_device_login_needs_linked_telegram(ctx, con, run):
    code, _ = sessions.new_link(con, "device", PHONE)
    run(H.start_link(ctx, message(tg(999)), f"link_{code}"))
    assert "не привязан" in ctx.shower.shown[-1].html
    age(con, code)
    run(H.link_button(query(f"lk:a:{code}", tg(999)), ctx))
    assert sessions.get_link(con, code).status == "pending"  # чужой Telegram ничего не разрешил


def test_codes_are_not_interchangeable(ctx, acc, con, run):
    user = run(acc.register("mira", "secret-pass"))
    acc.link_tg(user, 777, "mira_tg")
    tg_code, _ = sessions.new_link(con, "tg_link", {}, user.id)
    dev_code, _ = sessions.new_link(con, "device", PHONE)
    # код привязки не пускает как вход устройства и наоборот
    run(H.start_link(ctx, message(tg(777)), f"link_{tg_code}"))
    assert "истекла" in ctx.shower.shown[-1].html
    run(H.link_button(query(f"lk:a:{tg_code}", tg(777)), ctx))
    assert sessions.get_link(con, tg_code).status == "pending"
    run(H.link_button(query(f"lk:t:{dev_code}", tg(777)), ctx))
    assert sessions.get_link(con, dev_code).status == "pending"


def test_telegram_link_from_app(ctx, acc, con, run):
    user = run(acc.register("mira", "secret-pass"))
    code, _ = sessions.new_link(con, "tg_link", {}, user.id)
    run(H.start_link(ctx, message(tg(555, "new_tg")), f"tg_{code}"))
    assert "Привязать Telegram" in ctx.shower.shown[-1].html
    run(H.link_button(query(f"lk:t:{code}", tg(555, "new_tg")), ctx))
    assert acc.by_id(user.id).tg_id == 555
    assert sessions.get_link(con, code).status == "approved"


def test_reject(ctx, acc, con, run):
    code, _ = sessions.new_link(con, "device", PHONE)
    run(H.link_button(query(f"lk:r:{code}", tg(1)), ctx))
    assert sessions.get_link(con, code).status == "rejected"


def test_device_name_is_escaped_in_bot_texts(ctx, acc, con, run):
    user = run(acc.register("mira", "secret-pass"))
    acc.link_tg(user, 777, "mira_tg")
    evil = {**PHONE, "name": "<b>Вставь</b> <a href='x'>тут</a>"}
    code, _ = sessions.new_link(con, "device", evil)
    run(H.start_link(ctx, message(tg(777)), f"link_{code}"))
    asked = ctx.shower.shown[-1].html
    assert "<b>Вставь</b>" not in asked and "&lt;b&gt;Вставь&lt;/b&gt;" in asked
    age(con, code)
    run(H.link_button(query(f"lk:a:{code}", tg(777)), ctx))
    done = ctx.shower.shown[-1].html
    assert "<a href" not in done and "&lt;a href" in done


def _linked_user(acc, run):
    user = run(acc.register("mira", "secret-pass"))
    acc.link_tg(user, 777, "mira_tg")
    return user


def test_fresh_link_shows_countdown_button(ctx, acc, con, run):
    _linked_user(acc, run)
    code, _ = sessions.new_link(con, "device", PHONE)
    run(H.start_link(ctx, message(tg(777)), f"link_{code}"))
    assert labels(ctx.shower.shown[-1]) == ["Разрешить (3)", "Отклонить"]


def test_old_link_shows_plain_approve_button(ctx, acc, con, run):
    _linked_user(acc, run)
    code, _ = sessions.new_link(con, "device", PHONE)
    age(con, code)
    run(H.start_link(ctx, message(tg(777)), f"link_{code}"))
    assert labels(ctx.shower.shown[-1]) == ["Разрешить", "Отклонить"]
    assert ctx.shower.shown[-1].kb[0][0].cb == f"lk:a:{code}"


def test_early_approve_is_rejected_with_toast(ctx, acc, con, run):
    _linked_user(acc, run)
    code, _ = sessions.new_link(con, "device", PHONE)
    run(H.start_link(ctx, message(tg(777)), f"link_{code}"))
    shown = len(ctx.shower.shown)
    q = query(f"lk:a:{code}", tg(777))
    run(H.link_button(q, ctx))
    assert len(q.answers) == 1
    (text,), kw = q.answers[0]
    assert "Подожди ещё" in text and kw.get("show_alert") is False
    link = sessions.get_link(con, code)
    assert link.status == "pending" and link.user_id is None
    assert con.execute("SELECT COUNT(*) FROM sessions").fetchone()[0] == 0
    assert len(ctx.shower.shown) == shown  # экран не менялся
    # после порога — обычное подтверждение, и ровно один answer
    age(con, code)
    q2 = query(f"lk:a:{code}", tg(777))
    run(H.link_button(q2, ctx))
    assert len(q2.answers) == 1 and q2.answers[0] == ((), {})
    assert sessions.get_link(con, code).status == "approved"


def test_early_toast_counts_seconds_up_to_ceil(ctx, acc, con, run):
    _linked_user(acc, run)
    code, _ = sessions.new_link(con, "device", PHONE)
    age(con, code, 2500)  # осталось ~0,5 с — всё равно «1 сек.»
    q = query(f"lk:a:{code}", tg(777))
    run(H.link_button(q, ctx))
    assert "ещё 1 сек." in q.answers[0][0][0]


def test_reject_works_immediately_with_single_answer(ctx, acc, con, run):
    code, _ = sessions.new_link(con, "device", PHONE)
    q = query(f"lk:r:{code}", tg(1))
    run(H.link_button(q, ctx))
    assert len(q.answers) == 1 and sessions.get_link(con, code).status == "rejected"


def test_countdown_edits_screen_each_second_until_ready(ctx, acc, con, run, monkeypatch):
    _linked_user(acc, run)
    code, _ = sessions.new_link(con, "device", PHONE)
    link = sessions.get_link(con, code)
    clock = {"t": link.created_at}
    monkeypatch.setattr(HL, "now_ms", lambda: clock["t"])
    monkeypatch.setattr(sessions, "now_ms", lambda: clock["t"])

    async def sleep(_s):
        clock["t"] += 1000
    monkeypatch.setattr(HL.asyncio, "sleep", sleep)
    run(HL.count_down_approve(ctx, SimpleNamespace(), "mira", "iPhone", code, 3))
    assert [labels(x)[0] for x in ctx.shower.shown] == ["Разрешить (2)", "Разрешить (1)", "Разрешить"]


def test_countdown_stops_when_link_not_pending(ctx, acc, con, run, monkeypatch):
    code, _ = sessions.new_link(con, "device", PHONE)
    sessions.decide(con, sessions.get_link(con, code), "rejected")
    run(HL.count_down_approve(ctx, SimpleNamespace(), "mira", "iPhone", code, 3))
    assert ctx.shower.shown == []


def test_countdown_survives_telegram_failure(ctx, acc, con, run, monkeypatch):
    from aiogram.exceptions import TelegramNetworkError
    code, _ = sessions.new_link(con, "device", PHONE)
    link = sessions.get_link(con, code)
    clock = {"t": link.created_at}
    monkeypatch.setattr(HL, "now_ms", lambda: clock["t"])
    monkeypatch.setattr(sessions, "now_ms", lambda: clock["t"])

    async def sleep(_s):
        clock["t"] += 1000
    monkeypatch.setattr(HL.asyncio, "sleep", sleep)

    async def broken(msg, screen):
        raise TelegramNetworkError(method=None, message="down")
    monkeypatch.setattr(ctx.shower, "edit_markup", broken)
    run(HL.count_down_approve(ctx, SimpleNamespace(), "mira", "iPhone", code, 3))  # не падает


def test_countdown_has_iteration_cap_when_clock_jumps(ctx, acc, con, run, monkeypatch):
    code, _ = sessions.new_link(con, "device", PHONE)
    link = sessions.get_link(con, code)
    monkeypatch.setattr(HL, "now_ms", lambda: link.created_at - 60_000)  # часы ушли назад: остаток не тает
    slept = []

    async def sleep(s):
        slept.append(s)
    monkeypatch.setattr(HL.asyncio, "sleep", sleep)
    run(HL.count_down_approve(ctx, SimpleNamespace(), "mira", "iPhone", code, 3))
    assert len(slept) <= APPROVE_DELAY_MS // 1000 + 2


def test_telegram_held_by_another_account_is_not_moved(ctx, acc, con, run):
    mine = run(acc.register("mira", "secret-pass"))
    other = run(acc.register("liza", "secret-pass"))
    acc.link_tg(other, 555, "liza_tg")
    code, _ = sessions.new_link(con, "tg_link", {}, mine.id)
    run(H.link_button(query(f"lk:t:{code}", tg(555, "liza_tg")), ctx))
    assert acc.by_tg(555).id == other.id
    assert acc.by_id(mine.id).tg_id is None
    assert "уже привязан к другому" in ctx.shower.shown[-1].html
    assert sessions.get_link(con, code).status == "rejected"
