import asyncio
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


def test_backup_slot_is_0400_msk():
    from datetime import datetime
    from sonar.backup_jobs import MSK, last_backup_slot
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

def test_backup_notice_no_chat_does_not_ack_or_fall_back_to_owner(con):
    bot = FakeBot()
    with pytest.raises(RuntimeError):
        run(LogGroup(bot, con, None, owner_id=7).backup_notice("archive_failed", "сбой"))
    assert not bot.sent and not bot.docs and not bot.topics


@pytest.mark.parametrize("override", [None, "-10012345"])
def test_startup_environment_uses_same_topic_as_launch(con, monkeypatch, override):
    from sonar import config, startup_environment as startup, env_sort
    if override is None:
        monkeypatch.delenv("SONAR_LOG_CHAT_ID", raising=False)
    else:
        monkeypatch.setenv("SONAR_LOG_CHAT_ID", override)
    monkeypatch.setattr(env_sort, "sort_host_file", lambda: env_sort.Result("missing"))
    calls = []
    class TrackingBot(FakeBot):
        async def send_message(self, chat_id, message_thread_id, text, **kw):
            calls.append((chat_id, message_thread_id, text))
            await super().send_message(chat_id, message_thread_id, text, **kw)
    bot = TrackingBot()
    expected = int(override) if override else config.LOG_CHAT_ID
    lg = LogGroup(bot, con, expected)
    async def trial():
        await lg.event("▶️", "Бот запущен")
        assert await startup.schedule_group(bot, (), logs=lg)
    run(trial())
    assert len(calls) == 2 and calls[0][:2] == calls[1][:2]
    assert calls[1][0] == expected and bot.topics[calls[1][1]] == TOPIC
    assert "Настройки запуска Sonar" in calls[1][2]


def test_startup_environment_no_wrong_destination(con, monkeypatch):
    from sonar import startup_environment as startup
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-10012345")
    bot = FakeBot()
    lg = LogGroup(bot, con, -10099999)
    issues = (startup.Finding("SONAR_BACKUP_REMOTE", "не задано", "нет бэкапа"),)
    assert not run(startup.group(bot, startup.configured_log_group(), issues, logs=lg))
    assert not bot.sent


def test_startup_environment_topic_fallback_is_same_chat(con, monkeypatch):
    from sonar import startup_environment as startup
    monkeypatch.delenv("SONAR_LOG_CHAT_ID", raising=False)
    calls = []
    class NoTopics(FakeBot):
        async def create_forum_topic(self, chat_id, name):
            raise RuntimeError("no permission")
        async def send_message(self, chat_id, message_thread_id, text, **kw):
            calls.append((chat_id, message_thread_id))
    bot = NoTopics()
    lg = LogGroup(bot, con, startup.configured_log_group())
    issues = (startup.Finding("SONAR_BACKUP_REMOTE", "не задано", "нет бэкапа"),)
    assert run(startup.group(bot, startup.configured_log_group(), issues, logs=lg))
    assert calls == [(lg.chat_id, None)]


class OwnerGroupBot(FakeBot):
    """Закрытая лог-группа, где только владелец и бот."""
    id = 100

    async def get_chat(self, chat_id):
        return SimpleNamespace(type="supergroup", username=None, linked_chat_id=None)

    async def get_chat_member(self, chat_id, user_id):
        return SimpleNamespace(user=SimpleNamespace(id=user_id, is_bot=user_id == self.id), status="administrator")

    async def get_chat_member_count(self, chat_id):
        return 2


async def startup_report(startup, bot, logs):
    return await startup.schedule_group(bot, (), logs=logs)


def test_ci_startup_reports_file_mismatch_without_values(con, monkeypatch, tmp_path, caplog):
    from sonar import config, env_sort, startup_environment as startup
    invalid, valid = "fake10char", "a" * 64
    monkeypatch.setenv("SONAR_HOME", str(tmp_path))
    monkeypatch.delenv("SONAR_LOG_CHAT_ID", raising=False)
    monkeypatch.setenv("SONAR_CI_TOKEN", invalid)
    (tmp_path / ".env").write_text(f"SONAR_CI_TOKEN='{valid}'\nSONAR_CI_TOKEN=other\n")
    monkeypatch.setattr(env_sort, "sort_host_file", lambda: env_sort.Result("missing"))
    bot = OwnerGroupBot()
    lg = LogGroup(bot, con, config.LOG_CHAT_ID, owner_id=7)

    assert run(startup_report(startup, bot, lg))

    report = bot.sent[0][1]
    assert "процесс — 10 символов; .env — 64" in report and "2 назначений" in report
    seen = "\n".join(text for _, text in bot.sent) + caplog.text
    assert invalid not in seen and valid not in seen
    assert len(bot.sent) == 1


def test_bot_error_keeps_type_without_exception_payload(con, caplog):
    class Broken(FakeBot):
        async def send_message(self, **params):
            raise RuntimeError("DM_SENTINEL from remote transport")

    bot = FakeBot()
    group = LogGroup(bot, con, -100)
    try:
        raise FileNotFoundError("/Users/PATH_SENTINEL/source")
    except OSError as cause:
        outer = ValueError('{"message":"DM_SENTINEL", "authorization":"Bearer TOKEN_SENTINEL"}')
        outer.__cause__ = cause
    run(group.error("Ошибка в боте", outer))
    run(group.error("Ошибка в боте", "Bearer TOKEN_SENTINEL"))
    run(LogGroup(Broken(), con, -100).error("Ошибка", outer))
    assert "ValueError" in bot.sent[0][1]
    assert "SENTINEL" not in repr(bot.sent) + caplog.text


def test_callback_error_location_does_not_expose_transport_payload(con):
    from aiogram.exceptions import TelegramBadRequest
    from aiogram.methods import SendMessage
    from sonar.bot import handlers as H
    from sonar.logs import bot_error_detail

    class Query:
        data = "noop"
        from_user = SimpleNamespace(id=1)
        message = object()

        async def answer(self):
            raise TelegramBadRequest(
                method=SendMessage(chat_id=1, text="DM_SENTINEL"),
                message="https://example.test/TOKEN_SENTINEL /home/PATH_SENTINEL",
            )

    ctx = SimpleNamespace(accounts=SimpleNamespace(by_tg=lambda _: None))
    with pytest.raises(TelegramBadRequest) as raised:
        run(H.on_button(Query(), None, ctx))
    error = raised.value
    detail = bot_error_detail(error)
    assert detail.startswith("TelegramBadRequest | h_buttons.on_button:")
    assert "SENTINEL" not in detail and "/" not in detail and "Query" not in detail

    bot = FakeBot()
    run(LogGroup(bot, con, -100).bot_error(error))
    assert detail in bot.sent[0][1] and "SENTINEL" not in repr(bot.sent)

    unknown = type("TOKEN_SENTINEL", (Exception,), {})("DM_SENTINEL")
    assert bot_error_detail(unknown) == "Exception"
