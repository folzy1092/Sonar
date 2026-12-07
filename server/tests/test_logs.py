import asyncio
import sqlite3
import zipfile
from types import SimpleNamespace

import pytest

from sonar.logs import ERROR_TOPIC, TOPIC, LogGroup


class FakeBot:
    def __init__(self):
        self.topics, self.sent, self.docs, self.next_id, self.gone = {}, [], [], 10, set()

    async def create_forum_topic(self, chat_id, name):
        self.next_id += 1
        self.topics[self.next_id] = name
        return SimpleNamespace(message_thread_id=self.next_id)

    async def get_forum_topic_icon_stickers(self):
        return [SimpleNamespace(emoji="🎵", custom_emoji_id="1"), SimpleNamespace(emoji="❗", custom_emoji_id="2")]

    async def edit_forum_topic(self, **kw):
        pass

    async def send_message(self, chat_id, message_thread_id, text, **kw):
        if message_thread_id in self.gone:
            raise RuntimeError("Bad Request: message thread not found")
        self.sent.append((message_thread_id, text))

    async def send_document(self, chat_id, message_thread_id, document, caption, **kw):
        self.docs.append((message_thread_id, document.path, caption))


def run(c):
    return asyncio.run(c)


def test_topics_created_once_and_recreated_when_gone(con):
    bot = FakeBot()
    lg = LogGroup(bot, con, -100, owner_id=1)
    run(lg.event("▶️", "Старт"))
    run(lg.event("▶️", "Ещё"))
    run(lg.error("Упало", ValueError("x")))
    assert sorted(bot.topics.values()) == [TOPIC, ERROR_TOPIC]
    first = next(k for k, v in bot.topics.items() if v == TOPIC)
    bot.gone.add(first)
    run(lg.event("▶️", "После удаления темы"))
    assert list(bot.topics.values()).count(TOPIC) == 2
    assert bot.sent[-1][0] != first


def test_owner_not_pinged(con):
    bot = FakeBot()
    lg = LogGroup(bot, con, -100, owner_id=7)
    run(lg.event("🔑", "Вход", SimpleNamespace(id=7, username="cocainemodel", full_name="F")))
    assert "Dev" in bot.sent[0][1] and "cocainemodel" not in bot.sent[0][1] and "<blockquote><b>Sonar</b></blockquote>" in bot.sent[0][1] and "tg-emoji" in bot.sent[0][1]


def test_no_chat_no_logs(con):
    bot = FakeBot()
    run(LogGroup(bot, con, None).event("▶️", "x"))
    assert not bot.sent and not bot.topics


def test_backup_goes_to_data_topic(tmp_path):
    db = tmp_path / "sonar.db"
    from sonar.db import connect
    con = connect(db)
    con.execute("INSERT INTO kv (key, value) VALUES ('a', 'b')")
    bot = FakeBot()
    captured = {}

    async def keep(chat_id, message_thread_id, document, caption, **kw):
        with zipfile.ZipFile(document.path) as zf:
            zf.extract("sonar.db", tmp_path / "out")
        captured["thread"] = message_thread_id

    bot.send_document = keep
    assert run(LogGroup(bot, con, -100, data_thread_id=555).backup(str(db)))
    assert captured["thread"] == 555
    restored = sqlite3.connect(tmp_path / "out" / "sonar.db")
    assert restored.execute("SELECT value FROM kv WHERE key = 'a'").fetchone()[0] == "b"


def test_backup_only_to_data(con):
    bot = FakeBot()
    assert not run(LogGroup(bot, con, -100, data_thread_id=None).backup(":memory:"))
    assert not bot.docs and not bot.topics


def test_backup_slot_is_0400_msk():
    from datetime import datetime
    from sonar.logs import MSK, last_backup_slot
    at = lambda *a: datetime(*a, tzinfo=MSK).timestamp()
    assert last_backup_slot(at(2026, 11, 28, 3, 59, 59)) == at(2026, 11, 27, 4)
    assert last_backup_slot(at(2026, 11, 28, 4)) == at(2026, 11, 28, 4)
    assert last_backup_slot(at(2026, 11, 28, 23)) == at(2026, 11, 28, 4)


def test_report_goes_to_reports_topic_or_owner(con):
    """«Отправить лог» из приложения: файл в тему отчётов; без лог-группы — владельцу; некуда — ошибка клиенту."""
    class ReportBot(FakeBot):
        async def send_document(self, chat_id, document, caption, message_thread_id=None, **kw):
            self.docs.append((chat_id, message_thread_id, document.filename, caption))

    bot = ReportBot()
    asyncio.run(LogGroup(bot, con, -100, owner_id=7).report("сбой", "sonar.log", b"PANIC"))
    chat, thread, name, caption = bot.docs[-1]
    assert chat == -100 and bot.topics[thread] == "Sonar · Отчёты" and (name, caption) == ("sonar.log", "сбой")
    asyncio.run(LogGroup(bot, con, None, owner_id=7).report("сбой", "sonar.log", b"PANIC"))
    assert bot.docs[-1][:2] == (7, None)
    with pytest.raises(RuntimeError):
        asyncio.run(LogGroup(bot, con, None).report("сбой", "sonar.log", b"PANIC"))


def test_report_returns_sent_message_ids(con):
    """Для кода журнала: report отдаёт (chat_id, message_id) отправленного файла; нет данных — None."""
    class ReportBot(FakeBot):
        async def send_document(self, chat_id, document, caption, message_thread_id=None, **kw):
            return SimpleNamespace(chat=SimpleNamespace(id=chat_id), message_id=42)

    assert asyncio.run(LogGroup(ReportBot(), con, -1002276939424).report("сбой", "sonar.log", b"x")) == (-1002276939424, 42)
    assert asyncio.run(LogGroup(ReportBot(), con, None, owner_id=7).report("сбой", "sonar.log", b"x")) == (7, 42)

    class SilentBot(FakeBot):
        async def send_document(self, chat_id, document, caption, message_thread_id=None, **kw):
            return None

    assert asyncio.run(LogGroup(SilentBot(), con, None, owner_id=7).report("сбой", "sonar.log", b"x")) is None
