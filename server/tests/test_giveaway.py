"""Private in-memory flows only: no Telegram calls, real payouts, subscribers or channel posts."""
import asyncio
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock

import pytest
from aiogram.exceptions import TelegramBadRequest, TelegramNetworkError
from aiogram.methods import GetChatMember

from sonar import giveaways as g
from sonar.bot import handlers as H
from sonar.bot import giveaway as ui
from sonar.db import connect

OWNER, BOT, CHANNEL = 99990, 99991, -1000000123


def add(con, n):
    nick, tg = f"listener_{n}", 8800000 + n
    con.execute("INSERT INTO users(id,number,username,display_name,login,created_at,tg_id,tg_username) "
                "VALUES(?,?,?,?,?,0,?,?)", (str(n), n, nick, nick, nick, tg, f"secret_tg_{n}"))
    return tg


def run(fn):
    return asyncio.run(fn)


def q(act, uid=OWNER, private=True):
    return NS(data="gv:" + act, from_user=NS(id=uid),
              message=NS(chat=NS(type="private" if private else "supergroup", id=uid if private else -77)),
              answer=AsyncMock())


@pytest.fixture
def ctx(acc):
    roles = {BOT: NS(status="administrator")}
    async def get(chat_id, user_id):
        assert chat_id == CHANNEL
        role = roles.get(user_id, NS(status="left"))
        if isinstance(role, Exception):
            raise role
        return role
    return NS(roles=roles, accounts=acc, is_owner=lambda uid: uid == OWNER, settings=NS(channel="@TestNews"),
              bot_username="TestMusicBot", bot=NS(id=BOT, get_chat=AsyncMock(return_value=NS(id=CHANNEL,
              type="channel", username="TestNews")), get_chat_member=AsyncMock(side_effect=get)),
              shower=NS(send=AsyncMock(return_value=NS(message_id=7)), edit=AsyncMock()))


def btns(screen):
    return [b for row in screen.kb for b in row]


def call(ctx, act, uid=OWNER, private=True):
    return run(H.on_button(q(act, uid, private), None, ctx))


def opened(ctx):
    con = ctx.accounts.con
    msg = NS(chat=NS(id=OWNER, type="private"), from_user=NS(id=OWNER))
    run(ui.command(ctx, msg, "5 30 48 Sonar Deep"))
    gid = con.execute("SELECT id FROM giveaways").fetchone()[0]
    call(ctx, f"open:{gid}")
    assert g.one(con, gid)["state"] == "open"
    return gid


def joined(ctx, gid, n):
    tg = add(ctx.accounts.con, n)
    ctx.roles[tg] = NS(status="member")
    call(ctx, f"join:{gid}", tg)
    return tg


def publish(ctx, gid):
    call(ctx, f"result:{gid}")
    screen = ctx.shower.edit.await_args.args[1]
    return next(b.cb[3:] for b in btns(screen) if b.cb.startswith("gv:publish:"))


def expire(con, gid):
    con.execute("UPDATE giveaways SET ends_at=1 WHERE id=?", (gid,))


def tg_error(kind=TelegramNetworkError):
    return kind(method=GetChatMember(chat_id=CHANNEL, user_id=1), message="test")


def test_lifecycle_dedup_eligibility_notifications_and_explicit_publication(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    tgids = [joined(ctx, gid, i) for i in range(1, 10)]
    call(ctx, f"join:{gid}", tgids[0])
    assert len(g.entrants(con, gid)) == 9
    call(ctx, f"entries:{gid}:0")
    assert all(f"listener_{i}" in ctx.shower.edit.await_args.args[1].html for i in range(1, 10))
    ctx.roles[tgids[-1]] = NS(status="left")              # unsubscribed
    con.execute("UPDATE users SET tg_id=NULL WHERE id='8'")   # unlinked
    con.execute("UPDATE users SET banned=1 WHERE id='7'")
    call(ctx, f"draw:{gid}")                                # cannot close ahead of advertised deadline
    assert g.one(con, gid)["state"] == "open"
    expire(con, gid)
    call(ctx, f"draw:{gid}")
    result = list(g.winners(con, gid))
    assert len(result) == len({r["username"] for r in result}) == 5
    assert all(r["username"] in {f"listener_{i}" for i in range(1, 7)} for r in result)
    assert g.one(con, gid)["eligible"] == 6
    private = ctx.shower.send.await_args.args[1].html
    assert private.count("<code>") == 5 and "https" not in private and "secret_tg_" not in private
    call(ctx, f"draw:{gid}")
    assert list(g.winners(con, gid)) == result
    assert ctx.shower.send.await_args_list[-1].args[1].html == private
    call(ctx, f"result:{gid}")
    preview = ctx.shower.edit.await_args.args[1]
    assert len([b for b in btns(preview) if b.cb.startswith(f"gv:publish:{gid}:")]) == 1
    assert preview.html.count("https://try-sonar.ru/@listener_") == 5 and "secret_tg_" not in preview.html
    assert all(c.args[0] != CHANNEL for c in ctx.shower.send.await_args_list)
    confirmed = publish(ctx, gid)
    call(ctx, confirmed)
    call(ctx, confirmed)
    posts = [c.args[1] for c in ctx.shower.send.await_args_list if c.args[0] == CHANNEL]
    assert len(posts) == 1 and not posts[0].kb and "Предпросмотр" not in posts[0].html
    assert all(str(t) not in posts[0].html for t in tgids)
    assert g.one(con, gid)["post_id"] == 7
    audit = con.execute("SELECT detail FROM admin_audit WHERE action='giveaway_draw'").fetchall()
    assert len(audit) == 1 and "SystemRandom.sample" in audit[0][0]


@pytest.mark.parametrize("who,private", [(123, True), (OWNER, False)])
def test_commands_and_every_privileged_callback_are_guarded(ctx, who, private):
    con = ctx.accounts.con
    msg = NS(from_user=NS(id=who), chat=NS(type="private" if private else "group", id=who))
    run(ui.command(ctx, msg, "5 30 48"))
    for op in ("list", "view", "open", "entries", "askdraw", "draw", "private", "result", "publish"):
        query = q(op + ":1", who, private)
        run(H.on_button(query, None, ctx))
        assert query.answer.await_args.kwargs["show_alert"]
    assert con.execute("SELECT count(*) FROM giveaways").fetchone()[0] == 0
    ctx.shower.send.assert_not_awaited()
    ctx.shower.edit.assert_not_awaited()


def test_link_preview_explicit_join_and_relink(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    uid = add(con, 1)
    msg = NS(from_user=NS(id=uid), chat=NS(type="private", id=uid))
    run(H.cmd_start(msg, NS(args=f"give_{gid}"), AsyncMock(), ctx))
    assert g.entrants(con, gid) == []
    screen = ctx.shower.send.await_args.args[1]
    assert any(b.cb == f"gv:join:{gid}" for b in btns(screen)) and "опубликуем" in screen.html
    call(ctx, f"join:{gid}", uid)
    call(ctx, f"join:{gid}", 32)   # unlinked
    assert g.entrants(con, gid) == []
    ctx.roles[uid] = NS(status="restricted", is_member=False)
    call(ctx, f"join:{gid}", uid)
    assert g.entrants(con, gid) == []
    ctx.roles[uid].is_member = True
    call(ctx, f"join:{gid}", uid)
    con.execute("UPDATE users SET tg_id=NULL WHERE id='1'")
    add(con, 2)
    con.execute("UPDATE users SET tg_id=? WHERE id='2'", (uid,))
    call(ctx, f"join:{gid}", uid)
    assert con.execute("SELECT COUNT(*) FROM giveaway_entries").fetchone()[0] == 1
    assert not g.entrants(con, gid)


def test_failed_membership_check_never_performs_partial_draw(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    first, second = joined(ctx, gid, 1), joined(ctx, gid, 2)
    expire(con, gid)
    ctx.roles[second] = tg_error()
    call(ctx, f"draw:{gid}")
    assert g.one(con, gid)["state"] == "closed" and not g.winners(con, gid)
    assert g.one(con, gid)["eligible"] is None
    ctx.roles[second] = NS(status="member")
    ctx.roles[BOT] = NS(status="member")
    call(ctx, f"draw:{gid}")
    assert not g.winners(con, gid)
    ctx.roles[BOT] = NS(status="administrator")
    call(ctx, f"draw:{gid}")
    assert {r[1] for r in g.winners(con, gid)} == {"listener_1", "listener_2"}
    assert ctx.roles[first].status == "member"


def test_recheck_link_and_deadline_after_network(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    tg = add(con, 1)
    async def during_check(chat_id, user_id):
        if user_id == BOT: return NS(status="administrator")
        con.execute("UPDATE users SET tg_id=NULL WHERE tg_id=?", (tg,))
        return NS(status="member")
    ctx.bot.get_chat_member.side_effect = during_check
    call(ctx, f"join:{gid}", tg)
    assert not con.execute("SELECT 1 FROM giveaway_entries").fetchall()
    con.execute("UPDATE users SET tg_id=? WHERE id='1'", (tg,))
    async def late(chat_id, user_id):
        if user_id == BOT: return NS(status="administrator")
        expire(con, gid)
        return NS(status="member")
    ctx.bot.get_chat_member.side_effect = late
    call(ctx, f"join:{gid}", tg)
    assert not con.execute("SELECT 1 FROM giveaway_entries").fetchall()


def test_ambiguous_channel_send_no_duplicate_and_known_rejection_retry(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    expire(con, gid)
    call(ctx, f"draw:{gid}")
    assert g.one(con,gid)["state"] == "drawn" and not g.winners(con, gid)
    async def send(chat, screen):
        if chat == CHANNEL:
            raise tg_error(TelegramBadRequest)
        return NS(message_id=1)
    ctx.shower.send.side_effect = send
    call(ctx, publish(ctx, gid))
    assert g.one(con,gid)["publication"] == "none"
    async def ambiguous(chat, screen):
        if chat == CHANNEL:
            raise tg_error()
        return NS(message_id=1)
    ctx.shower.send.side_effect = ambiguous
    confirmed = publish(ctx, gid)
    call(ctx, confirmed)
    call(ctx, confirmed)
    assert g.one(con,gid)["publication"] == "sending"
    assert len([c for c in ctx.shower.send.await_args_list if c.args[0] == CHANNEL]) == 2


def test_reopen_db_keeps_entry_and_outcome_does_not_point_to_new_nick_owner(tmp_path):
    p = tmp_path / "synthetic.sqlite"
    con = connect(p)
    uid = add(con, 1)
    gid = g.create(con, "Deep", 5, 30, 48)
    g.open_draw(con, gid, CHANNEL, "TestNews")
    g.enter(con, gid, "1", uid)
    con.close()
    con = connect(p)
    assert not g.enter(con, gid, "1", uid)
    expire(con,gid)
    g.close(con,gid)
    assert g.finalize(con, gid, {("1", uid)}, {("1", uid)})
    con.close()
    con = connect(p)
    assert not g.finalize(con, gid, set(), set())
    con.execute("DELETE FROM users WHERE id='1'")
    add(con,2)
    con.execute("UPDATE users SET username='listener_1' WHERE id='2'")
    assert ui.result(con, g.one(con,gid), True).count("https://") == 0
    assert g.winners(con,gid)[0]["username"] is None
    con.close()


@pytest.mark.parametrize("places,days,hours,title", [(0, 30, 48, "Deep"), (26, 30, 48, "Deep"),
    (5, 0, 48, "Deep"), (5, 30, 0, "Deep"), (5, 30, 3000, "Deep"), (5, 30, 48, "a\ntitle")])
def test_bad_creation(con, places, days, hours, title):
    with pytest.raises(g.DrawError):
        g.create(con, title, places, days, hours)


def test_stale_preview_never_posts_and_does_not_consume_publish_claim(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    joined(ctx, gid, 1)
    expire(con, gid)
    call(ctx, f"draw:{gid}")
    old = publish(ctx, gid)
    con.execute("UPDATE users SET username='changed_nick' WHERE id='1'")
    call(ctx, old)
    assert g.one(con, gid)["publication"] == "none"
    assert all(c.args[0] != CHANNEL for c in ctx.shower.send.await_args_list)
    call(ctx, publish(ctx, gid))
    post = next(c.args[1] for c in ctx.shower.send.await_args_list if c.args[0] == CHANNEL)
    assert "changed_nick" in post.html and "listener_1" not in post.html

def test_user_relinked_during_other_membership_checks_must_not_be_silently_excluded(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    first, second = joined(ctx, gid, 1), joined(ctx, gid, 2)
    con.execute("UPDATE users SET tg_id=NULL WHERE id='2'")
    expire(con, gid)
    async def restore(chat_id, user_id):
        if user_id == BOT: return NS(status="administrator")
        if user_id == first:
            con.execute("UPDATE users SET tg_id=? WHERE id='2'", (second,))
        return NS(status="member")
    ctx.bot.get_chat_member.side_effect = restore
    call(ctx, f"draw:{gid}")
    assert g.one(con, gid)["state"] == "closed" and not g.winners(con, gid)
    call(ctx, f"draw:{gid}")
    assert g.one(con, gid)["eligible"] == 2


def test_rate_limited_publication_is_retryable_without_changing_winners(ctx):
    """Bot API explicitly rejected the send; don't leave an unresolvable 'possibly sent' claim."""
    from aiogram.exceptions import TelegramRetryAfter
    from aiogram.methods import SendMessage

    con, gid = ctx.accounts.con, opened(ctx)
    joined(ctx, gid, 1)
    expire(con, gid)
    call(ctx, f"draw:{gid}")
    initial = [tuple(w) for w in g.winners(con, gid)]
    successful_posts = []

    async def limited(chat, screen):
        if chat == CHANNEL:
            raise TelegramRetryAfter(method=SendMessage(chat_id=CHANNEL, text="synthetic result"),
                                     message="Too Many Requests", retry_after=17)
        return NS(message_id=7)

    ctx.shower.send.side_effect = limited
    call(ctx, publish(ctx, gid))
    assert g.one(con, gid)["publication"] == "none"
    assert "17" in ctx.shower.send.await_args.args[1].html

    async def available(chat, screen):
        if chat == CHANNEL:
            successful_posts.append(screen.html)
        return NS(message_id=10)

    ctx.shower.send.side_effect = available
    confirmed = publish(ctx, gid)
    call(ctx, confirmed)
    call(ctx, confirmed)
    assert len(successful_posts) == 1
    assert [tuple(w) for w in g.winners(con, gid)] == initial and g.one(con, gid)["post_id"] == 10


def test_overlapping_confirmations_publish_at_most_once(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    joined(ctx, gid, 1)
    expire(con, gid)
    call(ctx, f"draw:{gid}")
    confirmed = publish(ctx, gid)

    async def overlap():
        started, release = asyncio.Event(), asyncio.Event()
        posts = []

        async def hold(chat, screen):
            if chat == CHANNEL:
                posts.append(screen.html)
                started.set()
                await release.wait()
            return NS(message_id=9)
        ctx.shower.send.side_effect = hold
        first = asyncio.create_task(H.on_button(q(confirmed), None, ctx))
        await asyncio.wait_for(started.wait(), 2)
        assert g.one(con, gid)["publication"] == "sending"
        try:
            await asyncio.wait_for(H.on_button(q(confirmed), None, ctx), 2)
        finally:
            release.set()
            await asyncio.wait_for(first, 2)
        return posts

    assert len(run(overlap())) == 1
    assert g.one(con, gid)["publication"] == "sent"


def test_parallel_draws_commit_one_outcome_one_notification_no_grants(ctx):
    con, gid = ctx.accounts.con, opened(ctx)
    tg = joined(ctx, gid, 1)
    expire(con, gid)

    async def overlap():
        gate = asyncio.Barrier(2)
        async def member(chat_id, user_id):
            if user_id == BOT:
                await asyncio.wait_for(gate.wait(), 2)
                return NS(status="administrator")
            assert chat_id == CHANNEL and user_id == tg
            return NS(status="member")
        ctx.shower.send.reset_mock()
        ctx.bot.get_chat_member.side_effect = member
        await asyncio.gather(*(H.on_button(q(f"draw:{gid}"), None, ctx) for _ in range(2)))

    run(overlap())
    assert [r["username"] for r in g.winners(con, gid)] == ["listener_1"]
    assert con.execute("SELECT COUNT(*) FROM admin_audit WHERE action='giveaway_draw'").fetchone()[0] == 1
    assert [c.args[0] for c in ctx.shower.send.await_args_list] == [OWNER]
    assert not con.execute("SELECT 1 FROM subscriptions").fetchall()
    assert not con.execute("SELECT 1 FROM payments").fetchall()


def test_upgrading_existing_database_preserves_accounts_and_allows_draw(tmp_path):
    p = tmp_path / "synthetic_prior_schema.sqlite"
    con = connect(p)
    tg = add(con, 1)
    # The version immediately before giveaways has the same schema except for these three independent tables.
    con.executescript("DROP TABLE giveaway_winners; DROP TABLE giveaway_entries; DROP TABLE giveaways;")
    con.close()
    con = connect(p)
    gid = g.create(con, "Deep", 5, 30, 48)
    g.open_draw(con, gid, CHANNEL, "TestNews")
    assert g.enter(con, gid, "1", tg)
    con.close()
    con = connect(p)
    try:
        assert g.entrants(con, gid) == [("1", tg)]
        assert not con.execute("PRAGMA foreign_key_check").fetchall()
    finally:
        con.close()


def test_channel_button_resolves_current_handle_from_original_id(ctx):
    gid = opened(ctx)
    ctx.bot.get_chat.return_value = NS(id=CHANNEL, type="channel", username="UpdatedChannel")
    screen = run(ui.participant_screen(ctx, gid, 77001))
    assert "https://t.me/UpdatedChannel" in [b.url for b in btns(screen)]
    assert "https://t.me/TestNews" not in [b.url for b in btns(screen)]
    ctx.bot.get_chat.assert_awaited_with(CHANNEL)
    ctx.bot.get_chat.side_effect = tg_error()
    screen = run(ui.participant_screen(ctx, gid, 77001))
    assert not any(b.url for b in btns(screen))
    assert any(b.cb == f"gv:join:{gid}" for b in btns(screen))
    ctx.bot.get_chat.side_effect = None
    ctx.bot.get_chat.return_value = NS(id=CHANNEL, type="channel", username=None)
    screen = run(ui.participant_screen(ctx, gid, 77001))
    assert not any(b.url for b in btns(screen)) and "ссылка на канал сейчас недоступна" in screen.html
