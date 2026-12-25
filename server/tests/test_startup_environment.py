from __future__ import annotations

import asyncio
import logging
import os
import shutil
import subprocess
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from aiogram.exceptions import TelegramUnauthorizedError
from aiogram.methods import GetMe
from cryptography.fernet import Fernet
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat

from sonar import __main__ as process, backup_jobs, config, startup_environment as startup, update_keys
from sonar.db import kv_get


@pytest.fixture(autouse=True)
def clean_env(monkeypatch):
    for name in tuple(os.environ):
        if name.startswith(("SONAR_", "PLATEGA_")) or name in {"SUPPORT_GROUP_ID", "PORT", "PAYMENTS_ENABLED"}:
            monkeypatch.delenv(name)
    update_keys.artifact_keys.cache_clear()
    update_keys.decision_key.cache_clear()
    yield
    update_keys.artifact_keys.cache_clear()
    update_keys.decision_key.cache_clear()


def findings():
    return {entry.name: entry for entry in startup.inspect()}


def test_missing_defaults_optional_features_and_critical_token():
    issues = findings()
    assert set(issues) == {"SONAR_BOT_TOKEN", "SONAR_OWNER_TG_ID", "SONAR_BACKUP_REMOTE", "SONAR_BACKUP_RECIPIENTS"}
    assert issues["SONAR_BOT_TOKEN"].critical
    assert not issues["SONAR_BACKUP_RECIPIENTS"].critical


def test_hosted_warnings_are_conditional_and_values_never_render(monkeypatch, caplog):
    examples = {
        "SONAR_HOME": "/secret-hosting-path",
        "SONAR_BOT_TOKEN": "invalid-secret-token",
        "SONAR_OWNER_TG_ID": "non-numeric-secret-owner",
        "SONAR_LOG_CHAT_ID": "unexpected-secret-chat",
        "SONAR_FERNET_KEY": "invalid-private-key",
        "SONAR_ADMIN_PATH": "private",
        "SONAR_BACKUP_REMOTE": "https://private-sink.example",
        "SONAR_BACKUP_RECIPIENTS": "private-recipient-test",
        "PAYMENTS_ENABLED": "1",
        "PLATEGA_SECRET": "not valid\nsecret",
        "PLATEGA_BASE_URL": "https://name:secret@private-pay.test",
        "SONAR_UPDATE_CI_PUBLIC_KEYS": "invalid-ci-public-input",
        "SONAR_LAUNCH_TELEMETRY_ENABLED": "1",
    }
    for key, value in examples.items():
        monkeypatch.setenv(key, value)
    issues = findings()
    assert set(issues) == set(examples) - {"SONAR_HOME", "PAYMENTS_ENABLED", "SONAR_LAUNCH_TELEMETRY_ENABLED"} | {
        "SONAR_PUBLIC_URL", "SONAR_ADMIN_HOST", "SONAR_ADMIN_ACCESS_TEAM", "SONAR_ADMIN_ACCESS_AUD",
        "PLATEGA_MERCHANT_ID", "SONAR_UPDATE_DECISION_KEY_FILE", "SONAR_LAUNCH_TELEMETRY_HMAC_KEY", "SONAR_CI_TOKEN",
    }
    with caplog.at_level(logging.WARNING):
        startup.console(tuple(issues.values()))
    [record] = caplog.records
    assert all(name in record.message for name in issues)
    assert all(value not in record.message for key, value in examples.items() if not value.isdigit())
    assert startup.configured_log_group() is None


def test_valid_hosted_configuration_does_not_warn_and_does_not_require_youtube(monkeypatch, tmp_path):
    import base64

    ci_key = Ed25519PrivateKey.generate().public_key().public_bytes_raw()
    key_file = tmp_path / "decisions.pem"
    key_file.write_bytes(Ed25519PrivateKey.generate().private_bytes(Encoding.PEM, PrivateFormat.PKCS8, NoEncryption()))
    keys = {
        "SONAR_HOME": str(tmp_path),
        "SONAR_BOT_TOKEN": "123456:example",
        "SONAR_OWNER_TG_ID": "123456",
        "SONAR_LOG_CHAT_ID": "-10012345",
        "SONAR_PUBLIC_URL": "https://music.example",
        "SONAR_FERNET_KEY": Fernet.generate_key().decode(),
        "SONAR_ADMIN_HOST": "private.example",
        "SONAR_ADMIN_PATH": "opaque-private-route",
        "SONAR_ADMIN_ACCESS_TEAM": "team",
        "SONAR_ADMIN_ACCESS_AUD": "aud",
        "SONAR_CI_TOKEN": "a" * 32,
        "SONAR_BACKUP_REMOTE": "db:sonar",
        "SONAR_BACKUP_RECIPIENTS": "age1" + "q" * 58,
        "SONAR_UPDATE_CI_PUBLIC_KEYS": base64.urlsafe_b64encode(ci_key).decode().rstrip("="),
        "SONAR_UPDATE_DECISION_KEY_FILE": str(key_file),
        "PAYMENTS_ENABLED": "1",
        "PLATEGA_MERCHANT_ID": "merchant",
        "PLATEGA_SECRET": "private-secret",
        "PLATEGA_METHODS": "2,13",
    }
    for key, value in keys.items():
        monkeypatch.setenv(key, value)
    monkeypatch.setattr(shutil, "which", lambda name: "/tools/" + name)
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: SimpleNamespace(returncode=0, stdout=b"db:\n"))
    assert startup.inspect() == ()
    assert startup.configured_log_group() == -10012345
    with monkeypatch.context() as local:
        local.setenv("SONAR_BACKUP_REMOTE", "local")
        local.setenv("SONAR_BACKUP_ENCRYPTION", "0")
        local.delenv("SONAR_BACKUP_RECIPIENTS")
        local.setattr(shutil, "which", lambda name: pytest.fail("local ZIP requires no external programs"))
        issues = startup.inspect()
        assert issues == ()
        bot = SimpleNamespace(send_message=AsyncMock())
        assert asyncio.run(startup.group(bot, startup.configured_log_group(), issues,
                                         layout=startup.env_sort.Result("sorted", 28, 7)))
        message = bot.send_message.await_args.kwargs["text"]
        assert message.startswith("✅ Настройки запуска Sonar")
        assert "Проверка окружения: проблем не найдено." in message
        assert "⚠️" not in message and "Резервные копии" not in message
    monkeypatch.delenv("SONAR_LOG_CHAT_ID")
    assert startup.inspect() == ()
    assert startup.configured_log_group() == config.LOG_CHAT_ID
    monkeypatch.setenv("PLATEGA_METHODS", "13")
    monkeypatch.setenv("SONAR_TEST_TOPUP_ENABLED", "1")
    assert set(findings()) == {"PLATEGA_METHODS"}
    monkeypatch.setenv("SONAR_UPDATE_DECISION_KEY_FILE", str(tmp_path / "missing"))
    update_keys.decision_key.cache_clear()
    assert set(findings()) == {"PLATEGA_METHODS", "SONAR_UPDATE_DECISION_KEY_FILE"}


def test_report_respects_effective_group_and_never_renders_delivery_exception(monkeypatch, caplog):
    bot = SimpleNamespace(send_message=AsyncMock())
    problems = tuple(findings().values())
    assert startup.configured_log_group() == config.LOG_CHAT_ID
    assert asyncio.run(startup.group(bot, startup.configured_log_group(), problems))
    assert bot.send_message.await_args.kwargs["chat_id"] == config.LOG_CHAT_ID
    bot.send_message.reset_mock()
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "invalid")
    assert not asyncio.run(startup.group(bot, startup.configured_log_group(), problems))
    bot.send_message.assert_not_called()
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-10012345")
    assert asyncio.run(startup.group(bot, startup.configured_log_group(), problems))
    bot.send_message.assert_awaited_once()
    assert bot.send_message.await_args.kwargs["chat_id"] == -10012345
    assert "-10012345" not in bot.send_message.await_args.kwargs["text"]
    assert asyncio.run(startup.group(bot, startup.configured_log_group(), ())) is False
    bot.send_message.side_effect = RuntimeError("PAYLOAD-DO-NOT-LOG")
    assert not asyncio.run(startup.group(bot, startup.configured_log_group(), problems))
    assert "PAYLOAD-DO-NOT-LOG" not in caplog.text


def test_current_panel_overrides_file_and_next_process_sees_new_effective_value(monkeypatch, tmp_path):
    env_file = tmp_path / ".env"
    env_file.write_text("PLATEGA_SECRET=file-secret\nPLATEGA_MERCHANT_ID=merchant\n")
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("PAYMENTS_ENABLED", "1")
    monkeypatch.setenv("PLATEGA_SECRET", "")
    config.load(env_file, startup_report=True)
    assert findings()["PLATEGA_SECRET"].state == "не задано"
    with monkeypatch.context() as reexec:
        reexec.delenv("PLATEGA_SECRET")
        config.load(env_file, startup_report=True)
        assert "PLATEGA_SECRET" not in findings()


def test_startup_cannot_send_without_a_valid_token(monkeypatch, caplog, tmp_path):
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("SONAR_BOT_TOKEN", "dummy-private-invalid")
    monkeypatch.setattr(process, "Bot", lambda *args: pytest.fail("invalid token must not start bot"))
    with pytest.raises(SystemExit):
        asyncio.run(process.main())
    [record] = caplog.records
    assert "SONAR_BOT_TOKEN" in record.message and "dummy-private-invalid" not in record.message


def test_startup_sanitizes_telegram_rejection(monkeypatch, caplog, tmp_path):
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("SONAR_BOT_TOKEN", "123456:dummy-secret")
    bot = SimpleNamespace(get_me=AsyncMock(side_effect=TelegramUnauthorizedError(GetMe(), "dummy-secret")),
                          session=SimpleNamespace(close=AsyncMock()))
    monkeypatch.setattr(process, "Bot", lambda *args: bot)
    with pytest.raises(SystemExit, match="Telegram отклонил авторизацию"):
        asyncio.run(process.main())
    [record] = caplog.records
    assert "SONAR_BOT_TOKEN" in record.message and "dummy-secret" not in record.message
    bot.session.close.assert_awaited_once()


def test_successful_startup_notice_does_not_repeat_backup_notice(con, tmp_path):
    alert = AsyncMock()
    asyncio.run(backup_jobs.backup_loop(con, config.Settings(data_dir=tmp_path), alert,
                                       startup_missing_logged=True, startup_missing_sent=True))
    alert.assert_not_awaited()
    assert kv_get(con, backup_jobs.CURRENT_STATE) == "unconfigured"
    assert kv_get(con, backup_jobs.STATE) == "unconfigured"


def test_fatal_non_token_setting_still_reports_to_explicit_operator_group(monkeypatch, tmp_path, caplog):
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("SONAR_BOT_TOKEN", "123456:dummy-secret")
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-10012345")
    monkeypatch.setenv("PORT", "private-raw-port")

    class Bot:
        send_message = AsyncMock()

        async def __aenter__(self):
            return self

        async def __aexit__(self, *exc):
            return None

    monkeypatch.setattr(process, "Bot", lambda *args: Bot())
    with pytest.raises(SystemExit, match="не удалось загрузить настройки"):
        asyncio.run(process.main())
    [record] = caplog.records
    Bot.send_message.assert_awaited_once()
    assert "PORT" in record.message and "private-raw-port" not in record.message
    text = Bot.send_message.await_args.kwargs["text"]
    assert "PORT" in text and "private-raw-port" not in text and "dummy-secret" not in text


def test_decision_file_metadata_only_rejects_fifo_symlink_and_oversized(monkeypatch, tmp_path):
    import base64

    ci_key = Ed25519PrivateKey.generate().public_key().public_bytes_raw()
    monkeypatch.setenv("SONAR_UPDATE_CI_PUBLIC_KEYS", base64.urlsafe_b64encode(ci_key).decode().rstrip("="))
    key = tmp_path / "key"
    key.write_bytes(b"synthetic data not parsed by diagnostics")
    sym = tmp_path / "symlink"
    sym.symlink_to(key)
    pipe = tmp_path / "fifo"
    if hasattr(os, "mkfifo"):
        os.mkfifo(pipe)
    huge = tmp_path / "huge"
    with huge.open("wb") as file:
        file.truncate(startup.DECISION_KEY_FILE_MAX + 1)
    monkeypatch.setattr(type(key), "read_bytes", lambda *args: pytest.fail("diagnostics must not read key contents"))
    names = (sym, huge, tmp_path / "missing", pipe)
    for path in names:
        monkeypatch.setenv("SONAR_UPDATE_DECISION_KEY_FILE", str(path))
        assert "SONAR_UPDATE_DECISION_KEY_FILE" in findings()
    monkeypatch.setenv("SONAR_UPDATE_DECISION_KEY_FILE", str(key))
    assert "SONAR_UPDATE_DECISION_KEY_FILE" not in findings()
    assert update_keys.decision_key.cache_info().currsize == 0
    assert update_keys.artifact_keys.cache_info().currsize == 0


def test_unexpected_report_input_fails_without_exposing_exception(monkeypatch, caplog):
    def fail(_):
        raise RuntimeError("PRIVATE RAW VALUE")
    monkeypatch.setattr(startup, "_remote", fail)
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "demo:backups")
    problems = startup.inspect()
    startup.console(problems)
    assert "не завершилась" in caplog.text
    assert "PRIVATE RAW VALUE" not in caplog.text


def test_slow_group_send_does_not_block_normal_backup_start(monkeypatch):
    async def run():
        monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-123")
        pending = asyncio.Event()
        entered = asyncio.Event()

        async def send(**kwargs):
            entered.set()
            await pending.wait()

        bot = SimpleNamespace(send_message=send)
        issues = startup.inspect()
        note = startup.schedule_group(bot, issues)
        assert note is not None
        await entered.wait()
        assert not note.done()
        loop = AsyncMock()
        monkeypatch.setattr(backup_jobs, "backup_loop", loop)
        settings = config.Settings(backup_remote="db:sonar", backup_recipients=("test",))
        await asyncio.wait_for(process._start_backups(None, settings, SimpleNamespace(backup_notice=AsyncMock()),
                                                      issues, note), timeout=0.1)
        loop.assert_awaited_once()
        assert not note.done()
        note.cancel()
        results = await asyncio.gather(note, return_exceptions=True)
        assert isinstance(results[0], asyncio.CancelledError)

    asyncio.run(run())


def test_invalid_group_never_uses_backup_fallback_for_missing_env(con, tmp_path, caplog):
    alert = AsyncMock()
    asyncio.run(backup_jobs.backup_loop(con, config.Settings(data_dir=tmp_path), alert,
                                       startup_missing_group_explicit=False))
    alert.assert_not_awaited()
    assert "SONAR_BACKUP_REMOTE" in caplog.text
    assert kv_get(con, backup_jobs.CURRENT_STATE) == "unconfigured"
    assert kv_get(con, backup_jobs.STATE) is None  # not marked delivered


def test_invalid_data_path_and_optional_toggles(monkeypatch, tmp_path):
    file = tmp_path / "not-a-directory"
    file.touch()
    monkeypatch.setenv("SONAR_DATA_DIR", str(file / "nested"))
    monkeypatch.setenv("SONAR_TEST_TOPUP_ENABLED", "maybe")
    monkeypatch.setenv("SONAR_LAUNCH_TELEMETRY_ENABLED", "false")
    monkeypatch.setenv("SONAR_MONITOR_ENABLED", "1")
    issues = findings()
    assert issues["SONAR_DATA_DIR"].critical
    assert "SONAR_TEST_TOPUP_ENABLED" in issues
    assert "SONAR_LAUNCH_TELEMETRY_ENABLED" in issues
    assert "SONAR_MONITOR_ENABLED" not in issues

def test_configured_backup_missing_commands_are_reported(monkeypatch, caplog):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "private-remote:hidden-folder")
    monkeypatch.setenv("SONAR_BACKUP_RECIPIENTS", "age1" + "q" * 58)
    monkeypatch.setattr(shutil, "which", lambda name: None)
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: pytest.fail("missing executable"))
    issues = findings()
    assert {"age", "rclone"} <= set(issues)
    startup.console(tuple(issues.values()))
    assert "private-remote" not in caplog.text and "hidden-folder" not in caplog.text
    monkeypatch.setenv("SONAR_LOG_CHAT_ID", "-10012345")
    bot = SimpleNamespace(send_message=AsyncMock())
    assert asyncio.run(startup.group(bot, startup.configured_log_group(), tuple(issues.values())))
    message = bot.send_message.await_args.kwargs["text"]
    assert "age:" in message and "rclone:" in message
    assert "private-remote" not in message and "hidden-folder" not in message


def test_backup_remote_not_registered_is_reported_without_names(monkeypatch):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "private-remote:hidden-folder")
    monkeypatch.setenv("SONAR_BACKUP_RECIPIENTS", "age1" + "q" * 58)
    monkeypatch.setattr(shutil, "which", lambda name: "/tools/" + name)
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: SimpleNamespace(returncode=0, stdout=b"some-other-remote:\n"))
    issues = findings()
    warning = issues["SONAR_BACKUP_REMOTE"].line()
    assert "rclone" in warning and "private-remote" not in warning and "hidden-folder" not in warning
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: SimpleNamespace(returncode=0, stdout=b"private-remote:\n"))
    assert "SONAR_BACKUP_REMOTE" not in findings()


def test_backup_config_probe_is_bounded_and_only_reads_remote_names(monkeypatch, tmp_path):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "private-remote:hidden-folder")
    monkeypatch.setenv("SONAR_BACKUP_RECIPIENTS", "age1" + "q" * 58)
    config_path = tmp_path / "rclone.conf"
    config_path.touch()
    monkeypatch.setenv("SONAR_BACKUP_RCLONE_CONFIG", str(config_path))
    monkeypatch.setattr(shutil, "which", lambda name: "/tools/" + name)
    def timeout(argv, **kwargs):
        assert argv == ["/tools/rclone", "--config", str(config_path), "--ask-password=false", "listremotes"]
        assert kwargs["timeout"] <= 3
        assert kwargs["stdin"] == subprocess.DEVNULL and kwargs["stderr"] == subprocess.DEVNULL
        raise subprocess.TimeoutExpired(argv, kwargs["timeout"])
    monkeypatch.setattr(subprocess, "run", timeout)
    warning = findings()["SONAR_BACKUP_REMOTE"].line()
    assert "rclone" in warning and str(config_path) not in warning
    config_path.unlink()
    monkeypatch.setattr(subprocess, "run", lambda *args, **kwargs: pytest.fail("invalid config must not be opened"))
    assert "SONAR_BACKUP_RCLONE_CONFIG" in findings()


@pytest.mark.parametrize("flag", ["", "0"])
def test_promotions_off_is_quiet_even_with_leftover_minimums(monkeypatch, flag):
    monkeypatch.setenv("SONAR_PROMOTIONS_ENABLED", flag)
    monkeypatch.setenv("SONAR_PROMO_METHOD_MINIMUMS", "private-wrong-floor")
    assert not ({"SONAR_PROMOTIONS_ENABLED", "SONAR_PROMO_METHOD_MINIMUMS", "PAYMENTS_ENABLED"} & findings().keys())


@pytest.mark.parametrize("raw,allowed,ok", [
    ("", "2,13", False), ("private-wrong-floor", "2", False), ("2:1,2:2", "2", False),
    ("2:0", "2", False), ("2:10001", "2", False), ("9:5", "2", False), ("11:1", "", False),
    ("2:1", "", True), ("11:5,2:10000", "11", True),
])
def test_promo_config_warning_agrees_with_runtime(monkeypatch, caplog, raw, allowed, ok):
    for name,value in (("SONAR_PROMOTIONS_ENABLED","1"),("SONAR_PROMO_METHOD_MINIMUMS",raw),
                       ("PAYMENTS_ENABLED","1"),("PLATEGA_MERCHANT_ID","unit-merchant"),
                       ("PLATEGA_SECRET","unit-secret"),("PLATEGA_METHODS",allowed)):
        monkeypatch.setenv(name,value)
    opts=config.Settings(); config._payments(opts)
    eligible=opts.promotions_enabled and bool(set(opts.platega_methods) & opts.promo_method_minimums.keys())
    issues=findings()
    assert eligible is ok
    assert ("SONAR_PROMO_METHOD_MINIMUMS" not in issues) is ok
    startup.console(tuple(issues.values()))
    assert not any(v in caplog.text for v in ("unit-secret", "unit-merchant", "private-wrong-floor"))
    if not ok and raw:
        assert raw not in issues["SONAR_PROMO_METHOD_MINIMUMS"].line()


@pytest.mark.parametrize("enable,merchant,secret,problem", [
    ("0","unit-merchant","unit-secret","PAYMENTS_ENABLED"),
    ("1","","unit-secret","PLATEGA_MERCHANT_ID"),
    ("1","unit-merchant","","PLATEGA_SECRET"),
])
def test_promo_startup_reports_disabled_or_incomplete_checkout(monkeypatch, enable, merchant, secret, problem):
    for key,value in (("SONAR_PROMOTIONS_ENABLED","1"),("SONAR_PROMO_METHOD_MINIMUMS","2:1"),
                      ("PAYMENTS_ENABLED",enable),("PLATEGA_MERCHANT_ID",merchant),("PLATEGA_SECRET",secret)):
        monkeypatch.setenv(key,value)
    issues=findings()
    assert problem in issues
    assert any("промокодом недоступна" in item.impact for item in issues.values())


def test_startup_promotions_live_admin_switch_and_methods(con):
    from sonar.admin import prefs
    from sonar.db import kv_set
    opts = config.Settings(payments_enabled=True, promotions_enabled=True, promo_method_minimums={2:1})
    assert not startup.inspect_promo_payment_policy(con, opts, ())
    kv_set(con, "setting:" + prefs.PAY_SWITCH, "0")
    issues = startup.inspect_promo_payment_policy(con, opts, ())
    assert len(issues) == 1 and "выключен в админке" in issues[0].state
    kv_set(con, "setting:" + prefs.PAY_SWITCH, "1")
    kv_set(con, "setting:" + prefs._pay_method_key(2), "0")
    assert "способ" in startup.inspect_promo_payment_policy(con, opts, ())[0].state
    opts.promotions_enabled = False
    assert not startup.inspect_promo_payment_policy(con, opts, ())


def test_startup_promos_do_not_duplicate_environment_failures(con):
    opts = config.Settings(payments_enabled=True, promotions_enabled=True, promo_method_minimums={2:2})
    assert not startup.inspect_promo_payment_policy(con, opts, (
        startup.Finding("SONAR_PROMO_METHOD_MINIMUMS", "не задано", "недоступно"),))


@pytest.mark.parametrize("delivered", [True, False])
def test_backup_missing_alert_uses_effective_default_group(monkeypatch, con, tmp_path, delivered):
    settings = config.Settings(data_dir=tmp_path, log_chat_id=config.LOG_CHAT_ID)
    logs = SimpleNamespace(backup_notice=AsyncMock())
    issues = startup.inspect()
    async def entry():
        async def report():
            return delivered
        await process._start_backups(con, settings, logs, issues, asyncio.create_task(report()))
    asyncio.run(entry())
    assert logs.backup_notice.await_count == (0 if delivered else 1)
    assert kv_get(con, backup_jobs.STATE) == "unconfigured"


@pytest.mark.parametrize("mode,encrypted", [("0", False), ("1", True), ("typo", True), ("", True)])
def test_backup_encryption_explicit_opt_out(monkeypatch, tmp_path, mode, encrypted):
    monkeypatch.setenv("SONAR_BACKUP_ENCRYPTION", mode)
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "fixture:backups")
    monkeypatch.setenv("SONAR_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("SONAR_FERNET_KEY", Fernet.generate_key().decode())
    monkeypatch.setattr(shutil, "which", lambda name: None)
    settings = config.load(tmp_path / "does-not-exist.env")
    assert settings.backup_encryption is encrypted
    issues = findings()
    assert ("SONAR_BACKUP_RECIPIENTS" in issues) is encrypted
    assert settings.backup_missing == (["SONAR_BACKUP_RECIPIENTS"] if encrypted else [])
    if not encrypted:
        assert "age" not in issues
        assert "rclone" in issues
        assert "отключено" in issues["SONAR_BACKUP_ENCRYPTION"].state
    if mode == "typo":
        assert "SONAR_BACKUP_ENCRYPTION" in issues


def test_local_backup_does_not_require_rclone_or_age(monkeypatch):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "local")
    monkeypatch.setenv("SONAR_BACKUP_ENCRYPTION", "0")
    monkeypatch.setenv("SONAR_BACKUP_RCLONE_CONFIG", "/not-present")
    def missing(name):
        pytest.fail("local unencrypted mode must not check external tools")
    monkeypatch.setattr(shutil, "which", missing)
    monkeypatch.setattr(subprocess, "run", lambda *a, **k: pytest.fail("no external command"))
    issues = findings()
    assert "rclone" not in issues and "age" not in issues
    assert "SONAR_BACKUP_RCLONE_CONFIG" not in issues
    assert "SONAR_BACKUP_REMOTE" not in issues
    assert "SONAR_BACKUP_ENCRYPTION" not in issues
    assert "SONAR_BACKUP_RECIPIENTS" not in issues


def test_local_encrypted_backup_still_warns_when_age_missing(monkeypatch):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "local")
    monkeypatch.setenv("SONAR_BACKUP_ENCRYPTION", "1")
    monkeypatch.setenv("SONAR_BACKUP_RECIPIENTS", "age1" + "q" * 58)
    monkeypatch.setattr(shutil, "which", lambda name: None if name == "age" else
                        pytest.fail("local storage does not require rclone"))
    issues = findings()
    assert "age" in issues
    assert "rclone" not in issues
    assert "SONAR_BACKUP_REMOTE" not in issues
    assert "SONAR_BACKUP_ENCRYPTION" not in issues


def test_bad_local_configuration_not_hidden(monkeypatch):
    monkeypatch.setenv("SONAR_BACKUP_REMOTE", "local")
    monkeypatch.setenv("SONAR_BACKUP_ENCRYPTION", "typo")
    issues = findings()
    assert "SONAR_BACKUP_ENCRYPTION" in issues
    assert "SONAR_BACKUP_RECIPIENTS" in issues


@pytest.mark.parametrize("enabled,methods,expect_warning", [
    ("0", "2", False), ("1", "13", False), ("1", "2,13", True), ("1", "", True),
])
def test_sbp_fee_warning_only_for_enabled_sbp(monkeypatch, enabled, methods, expect_warning):
    monkeypatch.setenv("PAYMENTS_ENABLED", enabled)
    monkeypatch.setenv("PLATEGA_METHODS", methods)
    monkeypatch.setenv("PLATEGA_SBP_BUYER_FEE_PERCENT", "invalid-fee")
    assert ("PLATEGA_SBP_BUYER_FEE_PERCENT" in findings()) == expect_warning
