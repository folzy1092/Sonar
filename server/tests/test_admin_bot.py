"""/admin в боте: только владелец, сброс забытого пароля админки (новый случайный, смена при входе, сессии закрыты)."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar.admin.auth import FACTORY_LOGIN, AdminAuth, AuthError
from sonar.bot import handlers as H
from sonar.config import Settings

OWNER, STRANGER = 100, 200
ADMIN_URL = "https://adm.example.test/" + "s" * 16 + "/"   # хост и секретный путь админки из настроек


class FakeShower:
    def __init__(self):
        self.shown = []

    async def send(self, chat_id, screen, reply_to=None):
        self.shown.append(screen)
        return SimpleNamespace(chat=SimpleNamespace(id=chat_id), message_id=1)

    async def edit(self, msg, screen):
        self.shown.append(screen)
        return msg


@pytest.fixture
def ctx(con, monkeypatch):
    scheduled = []
    monkeypatch.setattr(H.asyncio, "create_task", lambda coro: (scheduled.append(coro), coro.close())[0])
    deleted = []

    async def delete_message(chat_id, message_id):
        deleted.append((chat_id, message_id))
    return SimpleNamespace(settings=Settings(owner_tg_id=OWNER, public_url="https://try-sonar.ru", admin_host="adm.example.test",
                                             admin_path="s" * 16), shower=FakeShower(),
                           accounts=SimpleNamespace(con=con), is_owner=lambda uid: uid == OWNER,
                           bot=SimpleNamespace(delete_message=delete_message), scheduled=scheduled, deleted=deleted)


def message(uid):
    return SimpleNamespace(chat=SimpleNamespace(id=uid, type="private"), from_user=SimpleNamespace(id=uid))


def query(data, uid):
    answers = []

    async def answer(text=None, **kw):
        answers.append(text)
    return SimpleNamespace(data=data, from_user=SimpleNamespace(id=uid), answers=answers, answer=answer,
                           message=SimpleNamespace(chat=SimpleNamespace(id=uid, type="private"), message_id=42))


def buttons(screen):
    return [b.cb or b.url for row in screen.kb for b in row]


def test_reset_password_gives_new_random_one_and_forces_change(con):
    auth = AdminAuth(con)
    old = auth.ensure_factory()
    new = auth.reset_password()
    assert new != old and len(new) >= 20
    with pytest.raises(AuthError):
        asyncio.run(auth.login(FACTORY_LOGIN, old, "1.1.1.1"))
    _, session = asyncio.run(auth.login(FACTORY_LOGIN, new, "1.1.1.1"))
    assert session.admin.must_change is True            # сайт сразу просит придумать свой


def test_reset_closes_sessions_and_hides_the_hash(con):
    auth = AdminAuth(con)
    first = auth.ensure_factory()
    asyncio.run(auth.login(FACTORY_LOGIN, first, "1.1.1.1"))
    assert con.execute("SELECT COUNT(*) FROM admin_sessions").fetchone()[0] == 1
    new = auth.reset_password()
    assert con.execute("SELECT COUNT(*) FROM admin_sessions").fetchone()[0] == 0
    assert new not in con.execute("SELECT password_hash FROM admins").fetchone()[0]


def test_reset_without_any_admin_creates_the_factory_one(con):
    new = AdminAuth(con).reset_password()
    assert con.execute("SELECT login FROM admins").fetchone()[0] == FACTORY_LOGIN
    asyncio.run(AdminAuth(con).login(FACTORY_LOGIN, new, "1.1.1.1"))


def test_unknown_admin_login_is_an_error(con):
    with pytest.raises(AuthError):
        AdminAuth(con).reset_password("нет такого")


def test_admin_command_is_owner_only_and_silent_for_others(ctx):
    asyncio.run(H.cmd_admin(message(STRANGER), ctx))
    assert ctx.shower.shown == []
    asyncio.run(H.cmd_admin(message(OWNER), ctx))
    assert buttons(ctx.shower.shown[-1]) == [ADMIN_URL, "https://try-sonar.ru/diag", "mod:list", "adm:help", "bld:list", "post:new", "gv:list:0", "adm:pw", "upd:chk", "status"]


def test_no_https_address_no_link_button(ctx):
    ctx.settings = Settings(owner_tg_id=OWNER, public_url="", site_url="")
    asyncio.run(H.cmd_admin(message(OWNER), ctx))
    assert buttons(ctx.shower.shown[-1])[0] == "mod:list"


def test_admin_off_no_link_button(ctx):
    ctx.settings = Settings(owner_tg_id=OWNER, public_url="https://try-sonar.ru", admin_path="")
    asyncio.run(H.cmd_admin(message(OWNER), ctx))
    assert buttons(ctx.shower.shown[-1])[:2] == ["https://try-sonar.ru/diag", "mod:list"]


def test_reset_needs_confirmation(ctx, con):
    old = AdminAuth(con).ensure_factory()
    asyncio.run(H.admin_button(query("adm:pw", OWNER), ctx))
    assert "adm:pw_yes" in buttons(ctx.shower.shown[-1])
    asyncio.run(H.admin_button(query("adm:menu", OWNER), ctx))
    asyncio.run(AdminAuth(con).login(FACTORY_LOGIN, old, "1.1.1.1"))     # пароль не менялся


def test_confirmed_reset_shows_password_audits_and_schedules_deletion(ctx, con):
    old = AdminAuth(con).ensure_factory()
    asyncio.run(H.admin_button(query("adm:pw_yes", OWNER), ctx))
    html = ctx.shower.shown[-1].html
    password = html.split("Пароль: <code>")[1].split("</code>")[0]
    assert "Логин: <code>folzy</code>" in html and ADMIN_URL in html and "2 мин" in html
    asyncio.run(AdminAuth(con).login(FACTORY_LOGIN, password, "1.1.1.1"))
    with pytest.raises(AuthError):
        asyncio.run(AdminAuth(con).login(FACTORY_LOGIN, old, "1.1.1.1"))
    row = con.execute("SELECT admin, action, target FROM admin_audit WHERE action = 'reset_admin_password'").fetchone()
    assert tuple(row) == (f"telegram:{OWNER}", "reset_admin_password", FACTORY_LOGIN)
    assert len(ctx.scheduled) == 1                                        # удаление сообщения с паролем


def test_stranger_cannot_reset(ctx, con):
    old = AdminAuth(con).ensure_factory()
    q = query("adm:pw_yes", STRANGER)
    asyncio.run(H.admin_button(q, ctx))
    assert q.answers == ["Только для владельца"] and ctx.shower.shown == []
    asyncio.run(AdminAuth(con).login(FACTORY_LOGIN, old, "1.1.1.1"))


def test_message_with_password_is_deleted_later(ctx):
    asyncio.run(H._delete_later(ctx, 100, 7, 0))
    assert ctx.deleted == [(100, 7)]

@pytest.mark.parametrize("data", ["adm:pw", "adm:pw_yes"])
@pytest.mark.parametrize("place", ["group", "supergroup", "other_private", "no_chat"])
def test_owner_password_reset_requires_own_private_chat(ctx, data, place, monkeypatch):
    # Synthetic bot fixture. A reset is never performed outside the owner's DM.
    q = query(data, OWNER)
    if place == "no_chat":
        q.message = None
    elif place == "other_private":
        q.message.chat.id = STRANGER
    else:
        q.message.chat = SimpleNamespace(type=place, id=-10)
    calls = []
    monkeypatch.setattr(AdminAuth, "reset_password", lambda *args: calls.append("reset") or "placeholder")
    asyncio.run(H.admin_button(q, ctx))
    assert not calls and not ctx.shower.shown and not ctx.scheduled
    assert len(q.answers) == 1 and "личном чате" in q.answers[0]

@pytest.mark.parametrize("source", ["command", "back"])
def test_group_admin_menu_preserves_controls_but_not_private_login(ctx, source):
    group = SimpleNamespace(type="supergroup", id=-100)
    if source == "command":
        msg = message(OWNER)
        msg.chat = group
        asyncio.run(H.cmd_admin(msg, ctx))
    else:
        q = query("adm:menu", OWNER)
        q.message.chat = group
        asyncio.run(H.admin_button(q, ctx))
    screen = ctx.shower.shown[-1]
    assert ADMIN_URL not in str(screen) and "adm:pw" not in buttons(screen)
    assert "bld:list" in buttons(screen) and "upd:chk" in buttons(screen) and "status" in buttons(screen)
