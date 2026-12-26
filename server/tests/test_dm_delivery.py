"""Личные сообщения при повторной отправке, совпадении ID и задержке доставки."""
import asyncio
from types import SimpleNamespace

import pytest

from sonar import dm
from sonar.api import dm as api_dm
from sonar.db import connect
from sonar.live import Hub


def friends(con):
    for number, name in enumerate(("alex", "boris"), 1):
        con.execute("INSERT INTO users (id, number, username, login, display_name, created_at, tg_id)"
                    " VALUES (?,?,?,?,?,1,?)", (name, number, name, name, name, 100 + number))
    con.execute("INSERT INTO friends (a, b, since) VALUES ('alex','boris',1)")


def test_client_message_id_is_scoped_to_sender(con):
    friends(con)
    tid = dm.thread_with(con, "alex", "boris")
    body = {"id": "m_shared_1", "text": "первое"}
    first, fresh = dm.send(con, "alex", tid, body)
    assert fresh
    with pytest.raises(dm.DMError) as conflict:
        dm.send(con, "boris", tid, {**body, "text": "второе"})
    assert (conflict.value.status, conflict.value.code) == (409, "id_taken")
    assert dm.send(con, "alex", tid, body) == (first, False)
    assert dm.messages(con, "boris", tid) == [first]


@pytest.mark.parametrize("action", ["open", "send"])
def test_two_connections_converge_when_other_writer_commits_first(tmp_path, action):
    path = tmp_path / "chat.sqlite"
    con, other = connect(path), connect(path)
    try:
        friends(con)
        body = {"id": "m_repeat01", "text": "одно"}
        tid = dm.thread_with(con, "alex", "boris") if action == "send" else None
        competing = []

        def before_lock(sql):
            if sql == "BEGIN IMMEDIATE" and not competing:
                # Второй запрос заканчивается ровно перед захватом блокировки первым.
                if action == "open":
                    competing.append(dm.thread_with(other, "boris", "alex"))
                else:
                    competing.append(dm.send(other, "alex", tid, body))

        con.set_trace_callback(before_lock)
        if action == "open":
            actual = dm.thread_with(con, "alex", "boris")
            assert competing == [actual]
            assert len(dm.threads(con, "boris")) == 1
        else:
            actual, fresh = dm.send(con, "alex", tid, body)
            assert competing == [(actual, True)]
            assert not fresh
            assert dm.messages(con, "boris", tid) == [actual]
    finally:
        con.close()
        other.close()


@pytest.mark.parametrize("change", ["deleted", "edited", "muted", "blocked", "read", "relinked", "unfriended"])
def test_delayed_notification_checks_the_current_message_and_recipient(con, monkeypatch, change):
    friends(con)
    tid = dm.thread_with(con, "alex", "boris")
    msg, _ = dm.send(con, "alex", tid, {"text": "до"})
    waiting, delivered = [], []

    async def hook(tg, name, display, message):
        delivered.append((tg, name, message["text"]))

    state = SimpleNamespace(con=con, hub=Hub(), on_dm=hook)
    request = SimpleNamespace(app=SimpleNamespace(state=state))
    monkeypatch.setattr(api_dm, "_keep", lambda request, task: waiting.append(task))
    monkeypatch.setattr(api_dm, "_pushed", {})
    api_dm._publish(request, tid, {"type": "dm.message", "message": msg}, sender="alex")
    if change == "deleted":
        dm.delete(con, "alex", msg["id"])
    elif change == "edited":
        dm.edit(con, "alex", msg["id"], "после")
    elif change == "muted":
        con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts)"
                    " VALUES ('boris','setting','notify.messages','false',1,0)")
    elif change == "blocked":
        con.execute("INSERT INTO user_blocks (user_id, blocked_id, created_at) VALUES ('boris','alex',1)")
    elif change == "read":
        dm.read(con, "boris", tid, msg["sent_at"])
    elif change == "relinked":
        con.execute("UPDATE users SET tg_id=303 WHERE id='boris'")
    elif change == "unfriended":
        con.execute("DELETE FROM friends")
    for task in waiting:
        asyncio.run(task)
    assert delivered == ([(102, "alex", "после")] if change == "edited" else [])
    if change != "edited":
        assert (tid, "boris") not in api_dm._pushed
