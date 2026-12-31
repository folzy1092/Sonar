"""python -m sonar — бот (polling) и в том же процессе HTTP: скрытая админка и API (`sonar/web.py`)."""
from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import sys
import time
from functools import partial

from aiogram import Bot, Dispatcher
from aiogram.exceptions import TelegramUnauthorizedError
from aiogram.fsm.storage.memory import MemoryStorage
from aiogram.types import BotCommand

from . import config
from .accounts import Accounts
from . import backup_jobs, bans, builds, launch_stats, live, log_codes, monitoring, startup_environment, support_store, telemetry
from .admin.alarm import DIGEST_EVERY_S, AlarmBox
from .bot.chatmod import router as chatmod_router
from .bot.handlers import Ctx, announce_part, announce_update, router
from .bot.inline import router as inline_router
from .bot.moderation import router as moderation_router
from .bot.deep import deep_chat_loop, payment_notice, sub_notice
from .bot.people import broadcast
from .bot.order_cmd import router as order_router
from .bot.people import router as people_router
from .bot.publishing import router as publishing_router
from .bot.restore import router as restore_router
from .bot.support import Support
from .bot.ui import Shower
from .bot.timing import trace_request, trace_update
from .db import connect, now_ms
from .logs import LogGroup, bot_error_detail
from .gift_campaign_worker import campaign_loop
from .report_fields import error_kind
from .pay_notify import PayLog
from .releases import Releases
from .status import Status
from .status_alert import MARKS, AlertGate, alert_lines, alert_title
from .updater import API_BIND_TRIES, API_WAIT_S, Updater

log = logging.getLogger("sonar")


async def serve_web(con, settings, status, ctx) -> None:
    """Админка и API на PORT. Локально — 127.0.0.1; на хостинге deploy/sync.py ставит SONAR_HTTP_HOST=0.0.0.0.
    Рядом — фоновая сверка неоплаченных заказов с Platega."""
    from .api import pay
    from .bot.handlers import dm_notice, friend_notice, group_notice, reaction_notice, telegram_linked
    from .web import create_app
    host = os.getenv("SONAR_HTTP_HOST", "127.0.0.1")
    app = create_app(con, settings, status, accounts=ctx.accounts, bot_username=ctx.bot_username,
                     updater=ctx.updater)
    app.state.on_telegram_linked = lambda tg_id, user: telegram_linked(ctx, tg_id, user)
    app.state.on_friend = lambda kind, tg_id, username, display, rid: friend_notice(ctx, kind, tg_id, username, display, rid)
    ctx.hub = app.state.hub
    app.state.on_dm = lambda tg_id, username, display, msg: dm_notice(ctx, tg_id, username, display, msg)
    app.state.on_group = lambda tg_id, chat, msg, mention: group_notice(ctx, tg_id, chat, msg, mention)
    app.state.on_reaction = lambda tg_id, item: reaction_notice(ctx, tg_id, item)
    app.state.on_broadcast = lambda html, user_ids: broadcast(ctx, html, user_ids)
    app.state.on_payment = lambda order_id, outcome: payment_notice(ctx, order_id, outcome)
    # оплата → лог в группу поддержки (pay_notify.py); без темы: в группе темы только у обращений
    app.state.pay_log = PayLog(ctx.bot, settings.support_group_id) if settings.support_group_id else None
    app.state.on_sub_granted = partial(sub_notice, ctx)
    logs = getattr(ctx, "logs", None)
    app.state.on_report = logs.report if logs is not None else None

    async def monitor_alert(alert: dict) -> None:
        names = {"disk": "Место на диске", "cpu": "Загрузка CPU", "api_p95": "Задержка API"}
        title = names.get(alert["kind"], "Состояние сервера")
        if alert["active"]:
            await logs.event("⚠️", title, lines=[f"Текущее значение {monitoring.format_alert_value(alert['kind'], alert['value'])}"], error=True)
        else:
            await logs.event("✅", f"{title} в норме")

    async def rollout_alert(alert: dict) -> None:
        titles = {"pause": "Выпуск поставлен на паузу",
                  "would_pause": "Рост сбоев выпуска: в автоматическом режиме была бы пауза",
                  "low_data": "Рост сбоев выпуска, данных пока мало"}
        paused = alert["kind"] == "pause"
        sample, base = alert["sample"], alert["baseline"]
        lines = [f"{alert['platform']}, канал {alert['channel']}, версия {alert['version']}",
                 f"Сбоев {sample['crashes']} из {sample['observations']} наблюдений, установок со сбоем {sample['crashed_installations']}",
                 f"База — версия {base['version']}: {base['crashes']} из {base['observations']}" if base else "Базы для сравнения нет"]
        if paused:
            lines.append("Возобновить — в админке, раздел сборок")
        await logs.event("⚠️", titles.get(alert["kind"], titles["low_data"]), lines=lines, error=True)

    if logs is not None:
        async def platega_reload(code, message):
            await logs.event("✅" if code == "active" else "⚠️", "Настройки Platega", lines=[message], error=code != "active")
        app.state.on_platega_reload = platega_reload
        app.state.on_monitor_alert = monitor_alert
        app.state.on_rollout_alert = rollout_alert
    box = AlarmBox() if logs is not None else None     # тревога о входах в админку: сразу или сводкой (admin/alarm.py)
    app.state.on_admin_alarm = admin_alarm_hook(box, logs) if box is not None else None
    app.state.support = getattr(ctx, "support", None)       # обращения с сайта → тема в группе поддержки (bot/support.py `create_web`)
    updater = ctx.updater
    log.info("HTTP: порт %s%s", settings.port, "" if settings.admin_path else ", админка выключена")
    reconcile = asyncio.create_task(pay.reconcile_loop(app.state))
    memory = asyncio.create_task(rss_loop())
    digest = asyncio.create_task(alarm_digest_loop(box, logs)) if box is not None else None
    try:
        from .companion import companion
        async with companion(app) as http_app:
            await _serve(http_app, host, settings, updater)
    finally:
        reconcile.cancel()
        memory.cancel()
        if digest is not None:
            digest.cancel()


def admin_alarm_hook(box: AlarmBox, logs: LogGroup):
    """Обработчик для `app.state.on_admin_alarm`: первая попытка с IP уходит сразу, остальные ждут сводки."""
    async def hook(attempt) -> None:
        text = box.add(attempt, now_ms())
        if text:
            await logs.admin_alarm(text)
    return hook


async def alarm_digest_loop(box: AlarmBox, logs: LogGroup, every_s: float = DIGEST_EVERY_S) -> None:
    """Раз в 15 минут — сводка накопленных попыток входа в тему «Админка»."""
    while True:
        await asyncio.sleep(every_s)
        try:
            text = box.drain(now_ms())
            if text:
                await logs.admin_alarm(text)
        except Exception as e:  # noqa: BLE001
            log.error("сводка попыток входа в админку: %s", error_kind(e))


PRUNE_EVERY_S = 3600      # чистка файлов обращений и кодов журнала — раз в час (и при старте)
RSS_EVERY_S = 300        # память процесса в журнал раз в 5 минут (контейнер 512 МБ: OOM снаружи = «порт не отвечает»)
HTTP_PAUSE_S = 5          # пауза перед новым стартом HTTP после падения; дальше удваивается
HTTP_PAUSE_MAX_S = 60
HTTP_STABLE_S = 600       # проработал столько — прошлые падения забыты, пауза снова с начала


async def _serve(app, host, settings, updater: Updater, pause_s: float = HTTP_PAUSE_S,
                 pause_max_s: float = HTTP_PAUSE_MAX_S, stable_s: float = HTTP_STABLE_S) -> None:
    """uvicorn на PORT; `/update` из бота перезапускает его в том же процессе.
    Упал сам (исключение, занятый порт) — поднимаем заново с паузой, а не живём ботом без HTTP (FIXES_PROMPT Э1а)."""
    import uvicorn

    from .api.status import HTTP

    tries = 0
    pause = pause_s
    while True:
        # ws_max_size: кадр WebSocket больше MSG_MAX uvicorn рвёт сам, а не держит 16 МБ в памяти (live.py)
        server = uvicorn.Server(uvicorn.Config(app, host=host, port=settings.port,
                                               log_level="warning", proxy_headers=True, ws_max_size=live.MSG_MAX,
                                               timeout_graceful_shutdown=10))
        # Сигналы (Ctrl+C) ловит бот; uvicorn свои обработчики не ставит.
        server.capture_signals = contextlib.nullcontext
        updater.api = server
        watcher = asyncio.create_task(_api_started(server, updater)) if updater.api_restart else None
        began = time.monotonic()
        log.info("HTTP: старт uvicorn на %s:%s (перезапусков за сутки: %d)", host, settings.port, HTTP.restarts_24h())
        marker = asyncio.create_task(_mark_started(server))   # старт считаем, когда порт реально занят
        crashed = False
        try:
            await server.serve()
        except SystemExit as e:                  # порт ещё занят (uvicorn выходит так)
            if updater.api_restart and tries < API_BIND_TRIES:   # перезапуск из бота: порт освобождается не сразу
                tries += 1
                log.warning("HTTP: порт занят при перезапуске, попытка %d (SystemExit %s)", tries, e.code if type(e.code) is int else "-")
                await asyncio.sleep(1)
                continue
            updater.api_restart = False
            log.error("HTTP: остановился, порт занят или uvicorn не стартовал (SystemExit %s)", e.code if type(e.code) is int else "-")
            crashed = True
        except asyncio.CancelledError:           # остановка процесса (в том числе перед execv по /update)
            log.info("HTTP: остановка вместе с процессом")
            raise
        except Exception as e:  # noqa: BLE001
            updater.api_restart = False
            log.error("HTTP: uvicorn упал: %s", error_kind(e))
            crashed = True
        finally:
            if watcher:
                watcher.cancel()
            marker.cancel()
        if crashed:
            if time.monotonic() - began >= stable_s:
                pause = pause_s                  # долго жил — это новая беда, а не продолжение старой
            log.warning("HTTP: поднимаю заново через %s с", pause)
            await asyncio.sleep(pause)
            pause = min(max(pause * 2, pause_s), pause_max_s)
            tries = 0
            continue
        if updater.restarting:                   # /update: процесс остановят и перезапустят через sync.py
            log.info("HTTP: остановлен штатно (перезапуск процесса по /update)")
            break
        # Любой другой возврат serve() — перезапуск из бота или неожиданный выход: поднимаем заново. Флаг
        # `api_restart` сам не решает: `restart_api` через 20 с его сбрасывает, а serve() мог вернуться позже.
        tries = 0
        log.warning("HTTP: serve() вернулся без остановки процесса (%s), поднимаю заново",
                    "перезапуск из бота" if updater.api_restart else "неожиданно")
        await asyncio.sleep(0.5)                 # порт освободится


async def _mark_started(server) -> None:
    """Отметить старт HTTP в `api.status.HTTP`, когда uvicorn стал `started` (порт привязан)."""
    from .api.status import HTTP
    while not server.started:
        await asyncio.sleep(0.1)
    HTTP.started()


async def rss_loop(every_s: float = RSS_EVERY_S) -> None:
    """Память процесса одной строкой в журнал (на Windows RSS нет — молчим)."""
    from . import diag
    while True:
        mb = diag.rss_mb()
        if mb is not None:
            log.info("память: RSS %.1f МБ", mb)
        await asyncio.sleep(every_s)


async def _api_started(server, updater: Updater) -> None:
    """Новый HTTP-сервер поднялся → перезапуск закончен (`Updater.restart_api` ждёт этого флага)."""
    for _ in range(int(API_WAIT_S * 4)):
        if server.started:
            break
        await asyncio.sleep(0.25)
    updater.api_restart = False


async def bans_loop(con, every_s: int = 60) -> None:
    """Временные баны снимаются сами: остальной код смотрит просто на `banned = 0` (bans.py)."""
    while True:
        try:
            for uid in bans.expire(con):
                log.info("срок бана вышел: %s", uid)
        except Exception as e:  # noqa: BLE001
            log.error("снятие просроченных банов: %s", error_kind(e))
        await asyncio.sleep(every_s)


async def prune_loop(con, every_s: float = PRUNE_EVERY_S) -> None:
    """Файлы обращений и коды журнала чистятся по расписанию (при старте и раз в час), а не только при новой загрузке."""
    while True:
        try:
            files, codes, summaries = support_store.prune(con), log_codes.prune(con), telemetry.prune(con)
            launch_stats.compact(con)
            if files or codes or summaries:
                log.info("чистка: файлов обращений %s, кодов журнала %s, сводок обучения %s", files, codes, summaries)
        except Exception as e:  # noqa: BLE001 — сбой чистки не должен ронять цикл
            log.error("плановая чистка файлов обращений, кодов журнала и сводок обучения: %s", error_kind(e))
        await asyncio.sleep(every_s)


async def _start_backups(con, settings, logs, issues, startup_notice: asyncio.Task[bool] | None) -> None:
    # A configured scheduler starts immediately. Only the duplicate missing-env
    # alert waits for the bounded report; HTTP and the bot never wait for it.
    missing = settings.backup_missing
    logged = bool(missing) and any(item.name in missing
                             and item.state == "не задано" for item in issues)
    sent = await startup_notice if logged and startup_notice is not None else False
    await backup_jobs.backup_loop(con, settings, logs.backup_notice,
                                  send_archive=logs.backup_document if settings.backup_local else None,
                                  startup_missing_logged=logged, startup_missing_sent=sent,
                                  startup_missing_group_explicit=(startup_environment.configured_log_group() is not None
                                                                  and settings.log_chat_id == startup_environment.configured_log_group()))


async def main() -> Updater:
    """Возвращает Updater: если из бота или админки запросили перезапуск, `finish()` делает его после выхода из цикла."""
    try:
        settings = config.load(startup_report=True)
    except (OSError, ValueError, OverflowError):
        issues = startup_environment.inspect()
        startup_environment.console(issues)
        chat_id, token = startup_environment.configured_log_group(), startup_environment.configured_bot_token()
        if chat_id and token and issues:
            try:
                async with Bot(token) as configured_bot:
                    await startup_environment.group(configured_bot, chat_id, issues)
            except Exception:  # noqa: BLE001
                log.warning("Проверка настроек запуска Sonar: временная сессия Telegram недоступна")
        raise SystemExit("Sonar не запустился: не удалось загрузить настройки окружения или каталог данных") from None
    issues = startup_environment.inspect()
    if not startup_environment.configured_bot_token():
        if not any(item.name == "SONAR_BOT_TOKEN" for item in issues):
            issues += (startup_environment.Finding("SONAR_BOT_TOKEN", "не задано или неверный формат",
                                                   "Бот и сервер не запустятся", True),)
        startup_environment.console(issues)
        sys.exit("Sonar не запустился: исправь настройки запуска")
    bot = Bot(settings.bot_token)
    try:
        me = await bot.get_me()
    except TelegramUnauthorizedError:
        await bot.session.close()
        rejected = startup_environment.Finding("SONAR_BOT_TOKEN", "Telegram отклонил токен", "Бот и сервер не запустятся", True)
        startup_environment.console((*issues, rejected))
        raise SystemExit("Sonar не запустился: Telegram отклонил авторизацию") from None
    except Exception:  # noqa: BLE001 — transport errors may contain request details
        startup_environment.console(issues)
        await bot.session.close()
        raise SystemExit("Sonar не запустился: не удалось проверить бота в Telegram") from None
    startup_environment.console(issues)
    con = connect(settings.db_path)
    promo_policy_issues = startup_environment.inspect_promo_payment_policy(con, settings, issues)
    if promo_policy_issues:
        startup_environment.console(promo_policy_issues)
        issues += promo_policy_issues  # keep one consolidated Telegram report
    status = Status(con, settings.data_dir, settings, bot)
    logs = LogGroup(bot, con, settings.log_chat_id, settings.owner_tg_id)
    ctx = Ctx(bot=bot, settings=settings, accounts=Accounts(con, settings.fernet_key), shower=Shower(bot, con),
              status=status, support=Support(bot, con, settings), logs=logs, releases=Releases(con),
              bot_username=me.username or "SonarMusicApp")
    dp = Dispatcher(storage=MemoryStorage())
    bot.session.middleware(trace_request)
    dp.update.outer_middleware(trace_update)
    ctx.updater = Updater(settings.data_dir, dp)
    ctx.github = builds.GitHub(os.getenv("GITHUB_TOKEN"))
    dp["ctx"] = ctx
    dp.include_router(chatmod_router)      # самым первым: /ban в группе — бан в чате, а не блокировка аккаунта Sonar
    dp.include_router(restore_router)      # локальная инструкция владельцу для /restore_likes
    dp.include_router(moderation_router)   # раньше основного: там есть «поймать всё» для личных сообщений
    dp.include_router(publishing_router)
    dp.include_router(order_router)        # /order: заказ оплаты, раньше основного (там «поймать всё» для личных)
    dp.include_router(people_router)
    dp.include_router(inline_router)
    dp.include_router(router)

    gate = AlertGate(con)

    async def on_status_change(change):
        if not gate.allow(change):   # короткие сбои и ⚠️ в лог не идут (status_alert.AlertGate)
            return
        await logs.event(MARKS[change.new], alert_title(change), lines=alert_lines(change), error=change.new == "down")

    status.on_change = on_status_change

    @dp.errors()
    async def on_error(event):
        upd = event.update
        who = (upd.message or upd.callback_query or upd.edited_message)
        log.error("ошибка в обработчике: %s", bot_error_detail(event.exception))
        await logs.bot_error(event.exception, getattr(who, "from_user", None))
        return True
    await bot.set_my_commands([BotCommand(command="start", description="Главное меню"),
                               BotCommand(command="status", description="Состояние Sonar")])
    log.info("бот Sonar запущен, база подключена")
    web = asyncio.create_task(serve_web(con, settings, status, ctx))
    checks = asyncio.create_task(status.loop())
    startup_notice = startup_environment.schedule_group(bot, issues, logs=logs)
    backups = asyncio.create_task(_start_backups(con, settings, logs, issues, startup_notice))
    expiry = asyncio.create_task(bans_loop(con))
    pruning = asyncio.create_task(prune_loop(con))
    deep_chat = asyncio.create_task(deep_chat_loop(ctx))
    gift_campaigns_task = asyncio.create_task(campaign_loop(con, bot))
    try:
        await logs.start_icons()
        await logs.event("▶️", "Бот запущен", lines=[f"пользователей: {ctx.accounts.users_count()}"])
        await announce_update(ctx)
        while True:
            await dp.start_polling(bot, allowed_updates=dp.resolve_used_update_types(), close_bot_session=False)
            if not ctx.updater.bot_restart:      # обычная остановка или полный перезапуск (`finish()`)
                break
            await bot.session.close()            # сессия откроется заново при первом запросе
            ctx.updater.bot_restart = False
            log.info("опрос бота перезапущен")
            await announce_part(ctx, "bot")
    finally:
        checks.cancel()
        backups.cancel()
        expiry.cancel()
        pruning.cancel()
        deep_chat.cancel()
        gift_campaigns_task.cancel()
        await asyncio.gather(gift_campaigns_task, return_exceptions=True)
        web.cancel()
        if startup_notice is not None:
            startup_notice.cancel()
            await asyncio.gather(startup_notice, return_exceptions=True)
        await bot.session.close()
    return ctx.updater


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    try:
        asyncio.run(main()).finish()
    except KeyboardInterrupt:
        pass
