import asyncio
import hashlib
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from sonar import backup_jobs, backup_telegram, db
from sonar.backup_archive import create_archive
from sonar.backup_store import LocalBackupStore, backup_name
from sonar.config import BACKUP_DATA_TOPIC_ID, LOG_CHAT_ID, Settings
from sonar.logs import LogGroup


def _local(tmp_path):
    settings = Settings(data_dir=tmp_path, backup_remote="local", backup_encryption=False)
    source = db.connect(settings.db_path)
    source.close()
    root = LocalBackupStore(settings.backup_directory).directory
    output = root / backup_name(encrypted=False)
    create_archive(settings.db_path, settings.data_dir, output, (), encrypted=False)
    return settings, output


@pytest.mark.asyncio
async def test_real_daily_archive_and_restart(con, tmp_path):
    settings, output = _local(tmp_path)
    slot = backup_jobs.last_backup_slot(time.time())
    send, notify = AsyncMock(), AsyncMock()
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == 1
    artifact, caption = send.await_args.args
    assert artifact == output and hashlib.sha256(output.read_bytes()).hexdigest() in caption
    assert "Проверка БД и вложений: успешно" in caption
    assert output.exists()
    assert float(db.kv_get(con, backup_telegram.LAST_SENT)) == slot
    # Restart creates no duplicate file or Telegram message.
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == 1 and notify.await_count == 0


@pytest.mark.asyncio
async def test_failed_delivery_does_not_change_storage_or_immediately_retry(con, tmp_path):
    settings, _ = _local(tmp_path)
    slot = backup_jobs.last_backup_slot(time.time())
    db.kv_set(con, backup_jobs.LAST, str(time.time()))
    before = db.kv_get(con, backup_jobs.LAST)
    send, notify = AsyncMock(side_effect=RuntimeError("SECRET raw failure")), AsyncMock()
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == notify.await_count == 1
    assert "SECRET" not in str(notify.await_args)
    assert db.kv_get(con, backup_jobs.LAST) == before
    assert db.kv_get(con, backup_telegram.LAST_SENT) is None
    db.kv_set(con, backup_telegram.RETRY_AT, "0")
    send.side_effect = None
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == 2 and notify.await_count == 1
    assert float(db.kv_get(con, backup_telegram.LAST_SENT)) == slot


@pytest.mark.asyncio
async def test_oversize_and_symlink_are_not_sent(con, tmp_path, monkeypatch):
    settings, output = _local(tmp_path)
    slot = backup_jobs.last_backup_slot(time.time())
    send, notify = AsyncMock(), AsyncMock()
    monkeypatch.setattr(backup_telegram, "MAX_BYTES", 1)
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == 0 and output.exists() and "49 МБ" in str(notify.await_args)
    output.unlink()
    other = tmp_path / "private.txt"; other.write_text("secret")
    output.symlink_to(other)
    db.kv_set(con, backup_telegram.RETRY_AT, "0")
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    assert send.await_count == 0 and other.exists()


def _bot(owner=123):
    bot = SimpleNamespace()
    bot.get_chat = AsyncMock(return_value=SimpleNamespace(id=LOG_CHAT_ID, type="supergroup", is_forum=True))
    bot.get_chat_member = AsyncMock(return_value=SimpleNamespace(user=SimpleNamespace(id=owner, is_bot=False), status="creator"))
    bot.send_document = AsyncMock(return_value=SimpleNamespace(chat=SimpleNamespace(id=LOG_CHAT_ID),
        message_thread_id=BACKUP_DATA_TOPIC_ID, message_id=1, document=SimpleNamespace(file_size=1)))
    return bot


@pytest.mark.asyncio
async def test_existing_topic_only(con, tmp_path):
    path = tmp_path / "synthetic.zip"; path.write_bytes(b"x")
    bot = _bot()
    await LogGroup(bot, con, LOG_CHAT_ID, 123).backup_document(path, "fixture")
    assert bot.send_document.await_args.kwargs["chat_id"] == LOG_CHAT_ID
    assert bot.send_document.await_args.kwargs["message_thread_id"] == BACKUP_DATA_TOPIC_ID
    bot.send_document.return_value.message_thread_id = None
    with pytest.raises(backup_telegram.DeliveryError):
        await LogGroup(bot, con, LOG_CHAT_ID, 123).backup_document(path, "fixture")
    assert bot.send_document.await_count == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("reason", ["different_group", "public", "linked", "not_forum", "non_owner"])
async def test_refuse_wrong_destination(con, tmp_path, reason):
    path = tmp_path / "synthetic.zip"; path.write_bytes(b"x")
    bot = _bot(); chat = LOG_CHAT_ID
    if reason == "different_group": chat = -10001
    if reason == "public": bot.get_chat.return_value.username = "public"
    if reason == "linked": bot.get_chat.return_value.linked_chat_id = -10002
    if reason == "not_forum": bot.get_chat.return_value.is_forum = False
    if reason == "non_owner": bot.get_chat_member.return_value.status = "member"
    with pytest.raises(backup_telegram.DeliveryError):
        await LogGroup(bot, con, chat, 123).backup_document(path, "fixture")
    bot.send_document.assert_not_awaited()


@pytest.mark.asyncio
async def test_scheduler_uses_existing_archive_without_recreating(con, tmp_path, monkeypatch):
    settings, output = _local(tmp_path)
    db.kv_set(con, backup_jobs.LAST, str(time.time()))
    db.kv_set(con, backup_jobs.STORAGE_MODE, "local")
    monkeypatch.setattr(backup_jobs, "run_backup", lambda _: pytest.fail("already saved"))
    send, notify = AsyncMock(), AsyncMock()
    task = asyncio.create_task(backup_jobs.backup_loop(con, settings, notify, check_every_s=0.02, send_archive=send))
    try:
        for _ in range(100):
            if send.await_count:
                break
            await asyncio.sleep(0.02)
        assert send.await_count == 1 and send.await_args.args[0] == output
    finally:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task


@pytest.mark.asyncio
async def test_corrupt_backup_does_not_send(con, tmp_path):
    settings, output = _local(tmp_path)
    output.write_bytes(b"not a zip")
    send, notify = AsyncMock(), AsyncMock()
    slot = backup_jobs.last_backup_slot(time.time())
    await backup_telegram.deliver_local_backup(con, settings, slot, time.time(), send, notify)
    send.assert_not_awaited()
    assert output.exists() and db.kv_get(con, backup_telegram.LAST_SENT) is None
