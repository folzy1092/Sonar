from __future__ import annotations

import asyncio
import logging
import os
import stat
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from sonar import env_sort, startup_environment


def test_sort_preserves_duplicate_order_raw_values_and_comments(tmp_path):
    path = tmp_path / ".env"
    text = ('# payment note\nPLATEGA_SECRET="synthetic=secret # 1"\n'
            'UNKNOWN_Z=last\n# core note\nexport SONAR_BOT_TOKEN="test:abc"\n'
            'SONAR_BOT_TOKEN=second\nSONAR_BACKUP_REMOTE=drive:backup\n'
            'PLATEGA_SECRET=second # another\n# end note\n')
    path.write_text(text)
    orig = path.read_bytes()
    result = env_sort.sort_file(path)
    assert result.status == "changed" and result.count == 6
    changed = path.read_text()
    assert changed.index("Бот и группы") < changed.index("Резервные копии") < changed.index("Оплата")
    assert changed.index("Оплата") < changed.index("Прочее")
    assert env_sort._parsed(text) == env_sort._parsed(changed)
    for line in text.splitlines():
        assert line in changed
    assert changed.index('export SONAR_BOT_TOKEN="test:abc"') < changed.index("SONAR_BOT_TOKEN=second")
    backup = path.with_name(".env.sonar-sort.bak")
    assert backup.read_bytes() == orig
    assert stat.S_IMODE(backup.stat().st_mode) == 0o600
    assert stat.S_IMODE(path.stat().st_mode) == 0o600
    assert env_sort.sort_file(path).status == "sorted"
    assert backup.read_bytes() == orig
    assert "synthetic=secret" not in result.message()
    assert "UNKNOWN_Z" not in result.message()
    assert set(tmp_path.iterdir()) == {path, backup}


@pytest.mark.parametrize("text", [
    'PLATEGA_SECRET="line1\nline2"\nSONAR_BOT_TOKEN=test:abc\n',
    'SONAR_BOT_TOKEN=${PLATEGA_SECRET}\nPLATEGA_SECRET=secret\n',
    'PLATEGA_SECRET\nSONAR_BOT_TOKEN=test:abc\n',
    'SONAR_BOT_TOKEN="unterminated\n',
    'PLATEGA_SECRET=test\r\nSONAR_BOT_TOKEN=abc\n',
])
def test_complex_or_invalid_content_never_rewritten(tmp_path, text):
    path = tmp_path / ".env"
    path.write_bytes(text.encode("utf-8"))
    assert env_sort.sort_file(path).status == "unsupported"
    assert path.read_bytes() == text.encode("utf-8")
    assert set(tmp_path.iterdir()) == {path}


def test_bom_crlf_and_comments(tmp_path):
    path = tmp_path / ".env"
    initial = b"\xef\xbb\xbfPLATEGA_SECRET=x\r\nSONAR_OWNER_TG_ID=42\r\n"
    path.write_bytes(initial)
    assert env_sort.sort_file(path).status == "changed"
    new = path.read_bytes()
    assert new.startswith(b"\xef\xbb\xbf")
    assert b"\n" not in new.replace(b"\r\n", b"")
    assert env_sort.sort_file(path).status == "sorted"


def test_panel_only_does_not_create_env_or_export_secrets(monkeypatch, tmp_path):
    monkeypatch.setenv("SONAR_HOME", str(tmp_path))
    monkeypatch.setenv("SONAR_BOT_TOKEN", "panel-test-secret")
    assert env_sort.sort_host_file().status == "missing"
    assert not list(tmp_path.iterdir())
    monkeypatch.delenv("SONAR_HOME")
    assert env_sort.sort_host_file().status == "local"


def test_no_symlink_and_no_overwrite_external_backup(tmp_path):
    outside = tmp_path / "other"
    outside.write_text("SONAR_BOT_TOKEN=example\n")
    path = tmp_path / ".env"
    path.symlink_to(outside)
    assert env_sort.sort_file(path).status == "conflict"
    path.unlink()
    path.write_text("PLATEGA_SECRET=x\nSONAR_BOT_TOKEN=y\n")
    backup = path.with_name(".env.sonar-sort.bak")
    backup.symlink_to(outside)
    assert env_sort.sort_file(path).status == "conflict"
    assert outside.read_text() == "SONAR_BOT_TOKEN=example\n"


def test_concurrent_edit_aborts_before_atomic_replacement(monkeypatch, tmp_path):
    path = tmp_path / ".env"
    path.write_text("PLATEGA_SECRET=before\nSONAR_BOT_TOKEN=example\n")
    original_temp = env_sort._private_temp

    def temp(directory, data):
        result = original_temp(directory, data)
        path.write_text("SONAR_BOT_TOKEN=edited\n")
        return result

    monkeypatch.setattr(env_sort, "_private_temp", temp)
    assert env_sort.sort_file(path).status == "conflict"
    assert path.read_text() == "SONAR_BOT_TOKEN=edited\n"
    assert list(tmp_path.iterdir()) == [path]


def test_startup_sorts_and_sends_even_when_no_configuration_findings(monkeypatch, tmp_path, caplog):
    monkeypatch.setenv("SONAR_HOME", str(tmp_path))
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-12345")
    path = tmp_path / ".env"
    path.write_text("PLATEGA_SECRET=synthetic-secret\nSONAR_BOT_TOKEN=synthetic-token\n")
    bot = SimpleNamespace(send_message=AsyncMock())

    async def run():
        return await startup_environment.schedule_group(bot, ())

    with caplog.at_level(logging.INFO):
        assert asyncio.run(run()) is True
    bot.send_message.assert_awaited_once()
    kwargs = bot.send_message.await_args.kwargs
    assert kwargs["chat_id"] == -12345
    assert "проблем не найдено" in kwargs["text"]
    assert ".env упорядочен" in kwargs["text"]
    assert "synthetic-secret" not in kwargs["text"] + caplog.text
    assert "synthetic-token" not in kwargs["text"] + caplog.text
    assert env_sort.sort_file(path).status == "sorted"


def test_sort_and_report_without_explicit_group(monkeypatch, tmp_path, caplog):
    monkeypatch.setenv("SONAR_HOME", str(tmp_path))
    monkeypatch.delenv("SONAR_LOG_CHAT_ID", raising=False)
    bot = SimpleNamespace(send_message=AsyncMock())

    async def run():
        return await startup_environment.schedule_group(bot, ())

    with caplog.at_level(logging.INFO):
        assert asyncio.run(run()) is True
    assert ".env отсутствует" in caplog.text
    assert bot.send_message.await_args.kwargs["chat_id"] == startup_environment.config.LOG_CHAT_ID


def test_actual_deploy_loader_keeps_panel_precedence_and_duplicates(monkeypatch, tmp_path):
    import runpy
    from pathlib import Path

    load_env = runpy.run_path(str(Path(__file__).resolve().parents[1] / "deploy" / "sync.py"))["load_env"]
    p = tmp_path / ".env"
    p.write_text('PLATEGA_SECRET="a # b"\nSONAR_BOT_TOKEN=first\n'
                 'export SONAR_BOT_TOKEN=second\nSONAR_OWNER_TG_ID=42\n')
    keys = ("PLATEGA_SECRET", "SONAR_BOT_TOKEN", "SONAR_OWNER_TG_ID")

    def read():
        with monkeypatch.context() as context:
            for key in keys:
                context.delenv(key, raising=False)
            context.setenv("SONAR_OWNER_TG_ID", "99")
            load_env(p)
            return tuple(os.environ[key] for key in keys)

    before = read()
    assert before == ("a # b", "first", "99")
    assert env_sort.sort_file(p).status == "changed"
    assert read() == before


def test_sort_failure_still_sends_sanitized_startup_report(monkeypatch, caplog):
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-12345")

    def failed():
        raise RuntimeError("private failure value")

    monkeypatch.setattr(env_sort, "sort_host_file", failed)
    bot = SimpleNamespace(send_message=AsyncMock())

    async def run():
        return await startup_environment.schedule_group(bot, ())

    assert asyncio.run(run()) is True
    msg = bot.send_message.await_args.kwargs["text"]
    assert "Не удалось упорядочить" in msg
    assert "private failure value" not in msg + caplog.text
