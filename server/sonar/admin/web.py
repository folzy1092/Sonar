"""Страницы админки (секретный путь из SONAR_ADMIN_PATH, свой поддомен): FastAPI + Jinja, формы без JS.

Защита: сессия — httpOnly cookie (SameSite=Strict, Secure за HTTPS), CSRF-токен в каждой форме
(до входа — парный cookie), лимит попыток входа на IP и логин, пока не сменён заводской пароль —
доступна только форма смены. Заголовки: CSP без скриптов, no-store, запрет фреймов.
"""
from __future__ import annotations

import asyncio
import base64
import contextlib
import hashlib
import inspect
import ipaddress
import logging
import os
import re
import secrets
import time
import socket
import threading
from datetime import date, datetime, timezone
from pathlib import Path
from urllib.parse import urlencode, urlsplit

from fastapi import APIRouter, BackgroundTasks, Request
from fastapi.responses import HTMLResponse, RedirectResponse, Response
from fastapi.templating import Jinja2Templates

from .. import bans, gift_campaigns, build_access, build_pauses, builds, builds_view, lyrics, staff, subs, telemetry
from ..db import now_ms, tx
from ..events import tz
from ..web_sessions import COOKIE as SITE_COOKIE
from . import alarm, gift_admin, charts, dashboard, kassa, payments, prefs, promo_admin, user_io, users
from .auth import PASSWORD_MIN, AdminAuth, AuthError, Session

log = logging.getLogger("sonar.admin")
HERE = Path(__file__).resolve().parent
COOKIE = "sonar_admin"
PRE_COOKIE = "sonar_admin_pre"

templates = Jinja2Templates(directory=str(HERE / "templates"))
# Стили кладём прямо в страницу: на медленном и нестабильном канале (хостинг за прокси, мобильная сеть) второй запрос
# за admin.css иногда не доходит, и страница остаётся голой. CSP разрешает именно этот текст по хэшу, не любой <style>.
ADMIN_CSS = (HERE / "static" / "admin.css").read_text(encoding="utf-8")
CSS_HASH = base64.b64encode(hashlib.sha256(ADMIN_CSS.encode("utf-8")).digest()).decode()

SERVICE_NAMES = {"soundcloud": "SoundCloud", "yandex": "Яндекс Музыка", "youtube": "YouTube Music",
                 "spotify": "Spotify", "local": "Локальные файлы", None: "Без сервиса"}
PLATFORM_NAMES = {"windows": "Windows", "macos": "macOS", "ios": "iPhone", "android": "Android", "other": "Другое"}
MESSAGES = {
    "lyrics_saved": "Текст сохранён — клиенты возьмут его при следующем открытии трека (у кого текст уже в кэше — в течение нескольких часов)",
    "lyrics_removed": "Свой текст снят — трек снова ищет текст как обычно", "lyrics_rules": "Правила сохранены",
    "bad_ref": "Ссылка на трек — вида sc:123 или ym:456",
    "no_self": "Не нашёл твой аккаунт Sonar — «только себе» недоступно",
    "bad": "Неверный логин или пароль", "too_many": "Слишком много попыток. Подожди 15 минут",
    "csrf": "Форма устарела — открой страницу заново", "bad_old": "Текущий пароль неверный",
    "mismatch": "Новые пароли не совпадают", "short": f"Новый пароль — от {PASSWORD_MIN} символов",
    "weak": "Этот пароль не подойдёт: он совпадает с логином, старым или заводским",
    "login_format": "Логин — 3–24 символа: a-z 0-9 _ .", "login_taken": "Такой логин или @username уже занят",
    "no_change": "Ничего не изменилось", "no_user": "Пользователь не найден", "bad_plan": "Нет такого тарифа",
    "bad_days": "Срок — от 1 до 3660 дней", "bad_amount": "Сумма не может быть меньше нуля",
    "banned": "Пользователь заблокирован, все его сессии закрыты", "unbanned": "Блокировка снята",
    "login_set": "Логин изменён", "sub_granted": "Подписка выдана", "saved": "Сохранено",
    "promo_review_closed": "Сверка закрыта без выдачи и без возврата средств",
    "promo_link_pending": "Касса подтвердила привязку, заказ ожидает оплаты",
    "promo_link_paid": "Касса подтвердила оплату, заказ обработан по обычным правилам",
    "promo_link_mismatch": "Заказ требует отдельной сверки",
    "promo_link_noop": "Касса не подтвердила точное соответствие или изменений нет; заказ не изменен",
    "promo_link_canceled": "Касса подтвердила отмену заказа",
    "promo_link_disputed": "По данным кассы открыт спор", "promo_link_refunded": "Касса подтвердила возврат",
    "promo_link_chargeback": "Касса подтвердила чарджбек", "promo_link_partial_review": "Требуется сверка возврата",
    "promo_link_unknown": "Проверь текущее состояние заказа",
    "sub_repeat": "Это действие уже выполнено. Повторно подписка не менялась",
    "sub_form": "Форма устарела. Обнови карточку и попробуй снова",
    "sub_busy": "База занята. Изменения не внесены, попробуй ещё раз",
    "sub_revoked": "Подписка снята, места друзей погасли", "no_sub": "Подписки нет — снимать нечего",
    "no_confirm": "Поставь галочку, что действительно снимаешь подписку",
    "password_changed": "Пароль изменён, остальные сессии закрыты", "too_long": "Слишком длинно",
    "not_https": "Ссылка должна начинаться с https://", "bad_percent": "Ставка комиссии — число от 0 до 100, например 7,5",
    "bad_contact": "Контакт — почта, @ник в Telegram или ссылка https://", "bad_period": "Неверный период",
    "device_ended": "Сессия устройства завершена", "logged_out": "Вышел на всех устройствах",
    "sessions_closed": "Остальные сессии админки закрыты",
    "published": "Сборка выпущена: файлы скачаны, клиенты увидят её при следующей проверке",
    "revoked": "Сборка отозвана — клиенты её больше не видят", "restored": "Сборка снова доступна",
    "promoted": "Сборка выпущена всем", "to_beta": "Сборка выдана в бету",
    "bad_target": "Так сборку не перевести: только выше по каналам (Только мне → Бета → Для всех)",
    "no_user": "Нет аккаунта с таким логином", "beta_granted": "Бета выдана", "beta_revoked": "Бета убрана", "configured": "Аудитория и обязательность сохранены",
    "paused": builds.PAUSED_MESSAGE,
    "build_paused": "Сборка поставлена на паузу: клиентам она не предлагается", "build_resumed": "Пауза снята, сборка снова доступна",
    "pause_already": "Сборка уже на паузе", "resume_already": "У сборки нет паузы",
    "site_shown": "Версия показывается на сайте", "site_hidden": "Версия скрыта с сайта (текущая релизная видна всегда)",
    "not_release": "На сайте показываются только релизные сборки",
    "already_public": "Эта сборка уже выпущена всем — для Deep её не сузить",
    "no_file": "Файла сборки нет на диске — выпусти заново",
    "bad_minimum": "«Обязательно ниже»: ПК — версия вида 0.3.0, iPhone и Android — номер сборки",
    "bad_audience": "В аудитории незнакомый логин, больше 50 человек или процент не от 1 до 99",
    "broadcast_sent": "Рассылка пошла", "broadcast_dup": "Такая же рассылка ушла пару минут назад — повторно не шлю", "broadcast_empty": "Пустой текст", "broadcast_none": "Получателей нет: ни у кого не привязан Telegram",
    "no_bot": "Бот не запущен — рассылать некому",
    "bad_tag": "Нет такого тега сборки", "bad_channel": "Нет такого канала", "no_build": "Сборка не найдена",
    "no_release": "На GitHub нет такого релиза", "no_assets": "В релизе нет файлов сборки (exe с .sig, Sonar.ipa или Sonar.apk)",
    "invalid_artifact_signature": "Подписанные метаданные не совпадают с файлом сборки",
    "no_version": "Не понял версию из названия релиза", "github": "GitHub не ответил или оборвал загрузку, попробуй ещё",
    "bad_host": "GitHub отправил на незнакомый адрес — загрузка остановлена", "too_big": "Файл больше 200 МБ",
    "no_notes": "Описание на русском и английском обязательно",
    "site_updated": "Сайт обновлён на лету — перезапуск не понадобился", "site_same": "Сайт уже актуален",
    "site_none": "В релизе site-latest нет архива сайта — ничего не менял",
    "site_failed": "Сайт не обновился, остаётся прежний — подробности в журнале сервера",
    "restarting": "Перезапускаюсь: страница не ответит секунд 20–40, потом обнови её",
    "no_restart": "Перезапуск недоступен: сервер запущен не через sync.py, это не бот, или перезапуск уже идёт",
    "bad_part": "Нечего обновлять с таким названием", "bad_duration": "Срок: 30м, 2ч, 3д, 1н или навсегда",
    "no_tg": "У пользователя не привязан Telegram — обращения идут только через бота",
    "report_blocked": "Обращения закрыты", "report_unblocked": "Обращения снова открыты",
    "no_access": "Доступ к админке закрыт", "owner": "Это аккаунт владельца — его не трогаем",
    "self": "Себя не блокируем", "admin_login_taken": "Такой логин уже занят другим входом в админку",
    "pay_no_order": "Такого заказа нет", "pay_off": "Оплата не подключена: ключей Platega на сервере нет, спросить кассу нечем",
    "pay_no_provider": "У заказа нет номера платежа в кассе, сверять нечего",
    "pay_out_topup_paid": "Касса подтвердила оплату: на баланс зачислена сумма заказа",
    "pay_out_topup_mismatch": "Расхождение при сверке пополнения: деньги не зачислены. Проверь сумму и валюту в кассе; не оплачивай повторно.",
    "pay_out_topup_refunded": "Возврат подтвержден: пополнение отменено",
    "pay_out_topup_chargeback": "Касса подтвердила чарджбек: пополнение отменено",
    "pay_out_partial_review": "Частичный возврат: нужно сверить сумму в кабинете кассы",
    "pay_no_answer": "Касса не ответила, заказ не тронут. Попробуй позже",
    "pay_out_paid": "Касса подтвердила оплату: подписка выдана", "pay_out_canceled": "Касса отменила платёж, заказ закрыт",
    "pay_out_refunded": "У кассы возврат: подписка снята", "pay_out_chargeback": "У кассы чарджбек: подписка снята",
    "pay_out_disputed": "У кассы спор: деньги заморожены, заказ помечен", "pay_out_released": "Спор снят, заказ снова оплачен",
    "pay_out_mismatch": "Сумма у кассы не сошлась с заказом: подписку не выдавал, заказ помечен",
    "pay_out_noop": "Сверка прошла: у кассы то же, что у нас, заказ не изменился",
    "pay_need_reason": "Причина обязательна: впиши, почему зачитываешь вручную", "pay_reason_long": "Причина длиннее 300 знаков",
    "pay_already": "Заказ уже оплачен: второй раз не зачитываю", "pay_not_creditable": "Из этого статуса вручную не зачесть",
    "pay_no_user": "Аккаунт покупателя удалён: зачесть некому", "pay_credited": "Заказ зачтён вручную, подписка выдана",
    "pay_test_need_reason": "Укажите результат сверки с кассой",
    "pay_test_not_reviewable": "Закрыть так можно только незачисленное тестовое пополнение с расхождением",
    "pay_test_reviewed": "Сверка закрыта без зачисления. Новый тест доступен в профиле",
    "pay_not_closable": "Закрыть можно только заказ, который ждёт оплаты", "pay_closed": "Заказ закрыт как неудачный",
    "pay_not_refundable": "Вернуть можно только оплаченный заказ", "pay_refund_sent": "Касса приняла возврат. Подписка снимется, когда касса подтвердит его колбэком (или нажми «Сверить сейчас»)",
    "pay_refund_running": "Возврат по этому платежу у кассы уже выполняется: второй раз не запускал",
    "pay_refund_blocked": "Касса не даёт вернуть платёж: чаще всего на балансе кассы не хватает средств. Причина записана в журнал, деньги не двигались",
    "pay_refund_unknown": "Касса не ответила на возврат: он мог пройти. Повторно не жми, через пару минут нажми «Сверить сейчас»",
    "pay_no_confirm": "Поставь галочку, что действительно возвращаешь деньги покупателю",
    "bal_bad_amount": "Сумма — целое число рублей со знаком, например +500 или -200, не больше 100 000",
    "bal_need_reason": "Причина обязательна: впиши, почему меняешь баланс", "bal_negative": "Недостаточно бонусов для корректировки. Внесенные деньги не списываются",
    "bal_no_user": "Такого пользователя нет", "bal_done": "Баланс изменён, запись в журнале",
    "kassa_checked": "Касса проверена, итог в блоке «Касса»",
    "staff_saved": "Права сохранены", "staff_revoked": "Права забраны, вход в админку и его сессии удалены",
}
ACTIONS = {"login": "Вход в админку", "password": "Смена пароля", "ban": "Блокировка", "unban": "Разблокировка",
           "set_login": "Смена логина", "grant_sub": "Подписка вручную", "revoke_sub": "Подписка снята", "settings": "Настройки",
           "end_device": "Завершена сессия устройства", "logout_all": "Выход на всех устройствах",
           "close_sessions": "Закрыты другие сессии админки", "login_failed": "Неудачный вход в админку",
           "publish_build": "Выпуск сборки", "revoke_build": "Отзыв сборки", "restore_build": "Возврат сборки",
           "promote_build": "Выпуск сборки в канал", "beta_grant": "Выдана бета", "beta_revoke": "Бета убрана", "configure_build": "Аудитория сборки", "delete_build": "Сборка убрана",
           "build_pause": "Сборка на паузе", "build_resume": "Пауза сборки снята",
           "site_show": "Версия на сайте", "site_hide": "Версия скрыта с сайта", "broadcast": "Рассылка",
           "reset_admin_password": "Сброс пароля админки из бота", "ban_expired": "Срок бана вышел",
           "report_block": "Закрыты обращения", "report_unblock": "Открыты обращения", "update_site": "Обновление сайта", "update_server": "Обновление сервера", "restart_server": "Перезапуск сервера", "restart_bot": "Перезапуск бота", "restart_api": "Перезапуск API",
           "grant_staff": "Выданы права", "revoke_staff": "Забраны права",
           "pay_test_review": "Тестовое пополнение сверено без зачисления",
           "pay_reconcile": "Оплата: сверка с кассой", "pay_credit": "Оплата: зачтено вручную", "pay_close": "Оплата: закрыт как неудачный",
           "pay_refund": "Оплата: возврат отправлен в кассу", "pay_refund_refused": "Оплата: касса отказала в возврате",
           "balance_adjust": "Баланс: корректировка вручную",
           "kassa_check": "Проверка кассы",
           "lyrics_set": "Свой текст на трек", "lyrics_removed": "Снят свой текст", "lyrics_rules": "Правила текстов"}
PERIODS = {"today": 1, "7": 7, "30": 30, "90": 90}
PAGE_MAX = 1_000_000  # дальше страниц всё равно нет, а огромный OFFSET роняет SQLite

router = APIRouter()   # префикс — секретный путь из настроек, его ставит `web.create_app` при подключении


# ---- общее ----

def _fmt_num(n) -> str:
    if n is None:
        return "—"
    if isinstance(n, float) and not n.is_integer():
        return f"{n:.1f}".replace(".", ",")
    return f"{int(n):,}".replace(",", " ")


def _fmt_dt(ms, with_time: bool = True) -> str:
    if not ms:
        return "—"
    d = datetime.fromtimestamp(ms / 1000, tz())
    return d.strftime("%d.%m.%Y %H:%M" if with_time else "%d.%m.%Y")


def _fmt_day(day: str) -> str:
    return date.fromisoformat(day).strftime("%d.%m.%Y")


templates.env.filters.update(num=_fmt_num, dt=_fmt_dt, day=_fmt_day, promo_utc=promo_admin.utc_display)
templates.env.globals.update(ADMIN_CSS=ADMIN_CSS, SERVICE_NAMES=SERVICE_NAMES, PLATFORM_NAMES=PLATFORM_NAMES, PLANS=subs.PLANS,
                             PLAN_NAMES={k: v[0] for k, v in subs.PLANS.items()},
                             MESSAGES=MESSAGES, ACTIONS=ACTIONS, PERMS=staff.PERMS, PERM_NAMES=staff.PERM_NAMES)


def _state(request: Request):
    return request.app.state


def _base(request: Request) -> str:
    """Адрес админки на этом сервере: «/<секретный путь>» (задаётся при создании приложения, `web.create_app`)."""
    return request.app.state.admin_base


_DEFAULT_PROXIES = "127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,198.18.0.0/15,fc00::/7"


def _trusted_networks() -> list:
    """Прокси, которым можно верить в X-Forwarded-For (SONAR_TRUSTED_PROXIES, IP/CIDR через запятую).
    По умолчанию — локальные и внутренние сети: прокси хостинга перед контейнером."""
    nets = []
    for item in (os.getenv("SONAR_TRUSTED_PROXIES") or _DEFAULT_PROXIES).split(","):
        with contextlib.suppress(ValueError):
            if item.strip():
                nets.append(ipaddress.ip_network(item.strip(), strict=False))
    return nets


SITE_ADDRS_TTL_S = 600
_site_addrs: tuple[float | None, frozenset[str]] = (None, frozenset())   # None — DNS ещё не спрашивали
_dns_lock = threading.Lock()
_dns_busy = False


def _site_host() -> str | None:
    return urlsplit(os.getenv("SONAR_PUBLIC_URL") or "").hostname


def refresh_site_addresses() -> frozenset[str]:
    """Спросить DNS синхронно — только из фонового потока (`warm_site_addresses`) или теста, не из запроса."""
    global _site_addrs
    host = _site_host()
    found: set[str] = set()
    if host:
        with contextlib.suppress(OSError):
            found = {info[4][0] for info in socket.getaddrinfo(host, None)}
    _site_addrs = (time.monotonic(), frozenset(found) or _site_addrs[1])   # DNS не ответил — остаёмся с прежними
    return _site_addrs[1]


def warm_site_addresses() -> threading.Thread | None:
    """Обновить адреса в фоновом потоке, если он ещё не идёт. Зовётся при старте HTTP и когда кэш устарел."""
    global _dns_busy
    with _dns_lock:
        if _dns_busy or not _site_host():
            return None
        _dns_busy = True

    def run() -> None:
        global _dns_busy
        try:
            refresh_site_addresses()
        finally:
            with _dns_lock:
                _dns_busy = False
    thread = threading.Thread(target=run, name="site-dns", daemon=True)
    thread.start()
    return thread


def _site_addresses() -> frozenset[str]:
    """Адреса, в которые смотрит домен сайта (`SONAR_PUBLIC_URL`): на них стоит nginx хостинга. Прокси хостинга подключается
    к контейнеру с публичного адреса, а он не входит в списки частных сетей — без этого сервер принимал адрес прокси за адрес
    клиента, и лимиты входа, регистрации и запросов были общими на всех.

    Запрос DNS не ждёт: синхронный `getaddrinfo` в event loop держал бы и бота, и весь HTTP, пока резолвер думает
    (SERVER_DIAG_PROMPT §4.1.2). Отдаём то, что знаем, а устаревший кэш (10 минут) обновляется в фоне."""
    asked, known = _site_addrs
    if asked is None or time.monotonic() - asked >= SITE_ADDRS_TTL_S:
        warm_site_addresses()
    return known


def _trusted(addr: str) -> bool:
    try:
        ip = ipaddress.ip_address(addr.strip())
    except ValueError:
        return False
    return any(ip in net for net in _trusted_networks()) or str(ip) in _site_addresses()


IP_TEXT_MAX = 45   # самая длинная запись IPv6 с IPv4-хвостом


def _access_ip(request: Request) -> str | None:
    """IP клиента, который после проверки подписи Cloudflare Access положил middleware (`sonar_client_ip`)."""
    value = getattr(request.state, "sonar_client_ip", None)
    if not isinstance(value, str):
        return None
    value = value.strip()
    if not value or len(value) > IP_TEXT_MAX:
        return None
    try:
        return str(ipaddress.ip_address(value))
    except ValueError:
        return None


def _ip(request: Request) -> str:
    verified = _access_ip(request)
    if verified:
        return verified
    # Лимит попыток входа держится на том, что IP нельзя подделать: заголовкам верим, только если
    # соединение пришло от доверенного прокси. Порт открыт наружу — напрямую клиент пишет их сам.
    remote = request.client.host if request.client else "?"
    if not _trusted(remote):
        return remote
    chain = [p.strip() for p in request.headers.get("x-forwarded-for", "").split(",") if p.strip()]
    for candidate in reversed(chain):
        if not _trusted(candidate):
            return candidate
    return request.headers.get("x-real-ip", "").strip() or (chain[0] if chain else remote)


def _https(request: Request) -> bool:
    if request.url.scheme == "https":
        return True
    remote = request.client.host if request.client else ""
    return _trusted(remote) and request.headers.get("x-forwarded-proto") == "https"


def _secure(resp: Response) -> Response:
    resp.headers.update({
        "Content-Security-Policy": "default-src 'none'; style-src 'self' 'sha256-" + CSS_HASH + "'; style-src-attr 'unsafe-inline'; img-src 'self' data:; form-action 'self';"
                                   " frame-ancestors 'none'; base-uri 'none'",
        "X-Content-Type-Options": "nosniff", "Referrer-Policy": "no-referrer", "Cache-Control": "no-store",
        "X-Frame-Options": "DENY",
    })
    return resp


def _go(request: Request, path: str, **q) -> RedirectResponse:
    q = {k: v for k, v in q.items() if v not in (None, "")}
    return _secure(RedirectResponse(_base(request) + path + ("?" + urlencode(q) if q else ""), status_code=303))


def _page(request: Request, name: str, s: Session | None, status: int = 200, **ctx) -> HTMLResponse:
    msg = request.query_params.get("m")
    err = request.query_params.get("e")
    ctx.update(admin=s.admin if s else None, csrf=s.csrf if s else "", msg=MESSAGES.get(msg), err=MESSAGES.get(err),
               perms=_perms(request, s) if s else staff.NONE)
    return _secure(templates.TemplateResponse(request, name, ctx, status_code=status))


def _set_session_cookie(request: Request, resp: Response, token: str) -> None:
    resp.set_cookie(COOKIE, token, max_age=12 * 3600, httponly=True, samesite="strict", secure=_https(request),
                    path=_base(request))


def _auth(request: Request) -> AdminAuth:
    return _state(request).admin_auth


def _session(request: Request) -> Session | None:
    return _auth(request).session(request.cookies.get(COOKIE))


async def _form(request: Request) -> dict[str, str]:
    return {k: v for k, v in (await request.form()).items() if isinstance(v, str)}


def _same(a: str, b: str) -> bool:
    """compare_digest для строк падает на не-ASCII: токен из формы приходит от клиента, сравниваем байты."""
    return secrets.compare_digest(a.encode(), b.encode())


def _csrf_ok(s: Session, form: dict) -> bool:
    return _same(form.get("csrf", ""), s.csrf)


def _int(v: str, low: int = 1) -> int:
    """Номер страницы из адреса: мусор и меньше `low` — `low`, огромное — `PAGE_MAX` (OFFSET в SQLite — int64)."""
    try:
        return min(max(low, int(v)), PAGE_MAX)
    except ValueError:
        return low


def _perms(request: Request, s: Session) -> frozenset[str]:
    """Права админа: владелец — все, помощник — из `staff` (перечитываются на каждом запросе, отзыв действует сразу)."""
    return staff.admin_perms(_state(request).con, s.admin.user_id)


def _forbidden(request: Request, s: Session) -> HTMLResponse:
    return _page(request, "403.html", s, status=403)


def _guard(request: Request, need: str = "panel") -> Session | Response:
    """Вошёл, сменил заводской пароль и есть право `need` — сессия; иначе — куда отправить или 403."""
    s = _session(request)
    if s is None:
        return _go(request, "/login")
    if s.admin.must_change:
        return _go(request, "/password")
    perms = _perms(request, s)
    if "panel" not in perms:            # помощника заблокировали — сессия больше не нужна
        _auth(request).logout(s)
        resp = _go(request, "/login", e="no_access")
        resp.delete_cookie(COOKIE, path=_base(request))
        return resp
    return s if need in perms else _forbidden(request, s)


# ---- вход ----

@router.get("/login", response_class=HTMLResponse)
async def login_page(request: Request):
    if _session(request):
        return _go(request, "/")
    pre = secrets.token_urlsafe(24)
    resp = _page(request, "login.html", None, pre=pre)
    resp.set_cookie(PRE_COOKIE, pre, max_age=3600, httponly=True, samesite="strict", secure=_https(request), path=_base(request))
    return resp


async def _run_alarm(hook, attempt: alarm.Attempt) -> None:
    """Тревога уходит после ответа; сбой отправки — в журнал, не наружу."""
    try:
        result = hook(attempt)
        if inspect.isawaitable(result):
            await result
    except Exception:  # noqa: BLE001
        log.exception("тревога админки не отправлена")


async def _run_sub_notice(hook, user_id: str) -> None:
    """Уведомление о выданной подписке уходит после ответа; сбой — в журнал, не наружу."""
    try:
        result = hook(user_id, "admin", None)
        if inspect.isawaitable(result):
            await result
    except Exception:  # noqa: BLE001
        log.exception("выдача Deep из админки: уведомление не ушло")


def _notify_sub(request: Request, background: BackgroundTasks, user_id: str) -> None:
    """Выдали Deep вручную — получателю в бота. Нет обработчика (бот не запущен) — ничего не делаем."""
    hook = getattr(request.app.state, "on_sub_granted", None)
    if hook is not None:
        background.add_task(_run_sub_notice, hook, user_id)


def _raise_alarm(request: Request, background: BackgroundTasks, reason: str, login: str) -> None:
    """Собрать попытку входа и поставить тревогу в фон. Нет обработчика (нет лог-группы) — ничего не делаем."""
    hook = getattr(request.app.state, "on_admin_alarm", None)
    if hook is None:
        return
    try:
        attempt = alarm.make_attempt(_state(request).con, reason, login, _ip(request),
                                     request.headers.get("cf-ipcountry", ""), request.headers.get("user-agent", ""),
                                     request.cookies.get(SITE_COOKIE))
    except Exception:  # noqa: BLE001 — тревога не должна ломать вход; токен в журнал не попадает
        log.exception("тревога админки: не удалось собрать попытку")
        return
    background.add_task(_run_alarm, hook, attempt)


def _alarm_if_new_ip(request: Request, background: BackgroundTasks, admin_login: str) -> None:
    """Тревога о входе с нового IP; сбой базы при проверке не должен ронять успешный вход."""
    try:
        seen = alarm.ip_seen(_state(request).con, admin_login, _ip(request))
    except Exception:  # noqa: BLE001
        log.exception("тревога админки: не удалось проверить IP")
        return
    if not seen:
        _raise_alarm(request, background, alarm.NEW_IP, admin_login)


@router.post("/login")
async def login_submit(request: Request, background: BackgroundTasks):
    form = await _form(request)
    pre = request.cookies.get(PRE_COOKIE, "")
    if not pre or not _same(form.get("csrf", ""), pre):
        return _go(request, "/login", e="csrf")
    try:
        token, s = await _auth(request).login(form.get("login", ""), form.get("password", ""), _ip(request),
                                        request.headers.get("user-agent", ""))
    except AuthError as err:
        users.login_failed(_state(request).con, form.get("login", ""), _ip(request), err.code)
        _raise_alarm(request, background, alarm.TOO_MANY if err.code == "too_many" else alarm.BAD,
                     form.get("login", ""))
        return _go(request, "/login", e=err.code)
    _alarm_if_new_ip(request, background, s.admin.login)    # до записи «login» в журнал
    users.audit(_state(request).con, s.admin.login, "login", None, ip=_ip(request))
    resp = _go(request, "/password" if s.admin.must_change else "/")
    _set_session_cookie(request, resp, token)
    resp.delete_cookie(PRE_COOKIE, path=_base(request))
    return resp


@router.post("/logout")
async def logout(request: Request):
    s = _session(request)
    form = await _form(request)
    if s and _csrf_ok(s, form):
        _auth(request).logout(s)
    resp = _go(request, "/login")
    resp.delete_cookie(COOKIE, path=_base(request))
    return resp


@router.get("/password", response_class=HTMLResponse)
async def password_page(request: Request):
    s = _session(request)
    if s is None:
        return _go(request, "/login")
    return _page(request, "password.html", s, forced=s.admin.must_change, min_len=PASSWORD_MIN,
                 sessions=_auth(request).sessions(s))


@router.post("/sessions/close_others")
async def close_other_sessions(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/password", e="csrf")
    n = _auth(request).close_others(s)
    if not n:
        return _go(request, "/password", e="no_change")
    users.audit(_state(request).con, s.admin.login, "close_sessions", None, sessions=n)
    return _go(request, "/password", m="sessions_closed")


@router.post("/password")
async def password_submit(request: Request):
    s = _session(request)
    if s is None:
        return _go(request, "/login")
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/password", e="csrf")
    try:
        token, new = await _auth(request).change_password(s, form.get("old", ""), form.get("new", ""), form.get("again", ""),
                                                    _ip(request), request.headers.get("user-agent", ""))
    except AuthError as err:
        return _go(request, "/password", e=err.code)
    users.audit(_state(request).con, new.admin.login, "password", None)
    resp = _go(request, "/", m="password_changed")
    _set_session_cookie(request, resp, token)
    return resp


# ---- дашборд ----

def _period(request: Request) -> tuple[str, str, str]:
    """?p=today|7|30|90 или ?p=custom&from=YYYY-MM-DD&to=YYYY-MM-DD → (ключ, начало, конец)."""
    today = dashboard.today()
    p = request.query_params.get("p", "30")
    if p == "custom":
        try:
            a = date.fromisoformat(request.query_params.get("from", ""))
            b = date.fromisoformat(request.query_params.get("to", ""))
        except ValueError:
            return "30", dashboard.shift(today, -29), today
        a, b = min(a, b), max(a, b)
        b = min(b, date.fromisoformat(today))
        a = min(a, b)  # оба дня в будущем — период из одного сегодняшнего дня, а не «с завтра по сегодня»
        if (b - a).days > 366:
            a = date.fromordinal(b.toordinal() - 366)
        return "custom", a.isoformat(), b.isoformat()
    n = PERIODS.get(p, 30)
    return (p if p in PERIODS else "30"), dashboard.shift(today, 1 - n), today


@router.get("/", response_class=HTMLResponse)
async def dashboard_page(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    key, start, end = _period(request)
    d = dashboard.build(_state(request).con, start, end, owner=staff.OWNER in _perms(request, s))
    return _page(request, "dashboard.html", s, d=d, period=key, nav="dash",
                 main_chart=charts.lines(d["series"], [("openers", "открыли", "muted"), ("listeners", "слушали", "accent")]),
                 plays_chart=charts.bars(d["series"], "plays", "треков"),
                 regs_chart=charts.bars(d["series"], "registrations", "регистраций"),
                 subs_chart=charts.bars(d["series"], "subs", "подписок"), heat_chart=charts.heat(d["heatmap"]))


# ---- пользователи ----

@router.get("/users", response_class=HTMLResponse)
@user_io.timed("GET users")
async def users_page(request: Request):
    with user_io.stage("guard"):
        s = _guard(request)
    if not isinstance(s, Session):
        return s
    qp = request.query_params
    q, flt, sort = qp.get("q", "")[:64], qp.get("f", "all"), qp.get("sort", "new")
    flt = flt if flt in users.FILTERS else "all"
    page = _int(qp.get("page", "1"))
    with user_io.stage("listing"):
        rows, total = await user_io.run_db(_state(request).con, users.listing, q, flt, sort, page)
    pages = max(1, (total + users.PAGE - 1) // users.PAGE)
    link = lambda n: _base(request) + "/users?" + urlencode({"q": q, "f": flt, "sort": sort, "page": n})  # noqa: E731
    with user_io.stage("html"):
        return _page(request, "users.html", s, rows=rows, total=total, q=q, f=flt, sort=sort, page=page, pages=pages,
                     link=link, nav="users")


def _user_detail(con, user_id):
    with user_io.stage("card"):
        card = users.card(con, user_id)
    if card is None:
        return None
    with user_io.stage("tracks"):
        tracks = lyrics.user_tracks(con, user_id, 20)
    with user_io.stage("payments"):
        pay = payments.user_block(con, user_id)
    return card, tracks, pay


@router.get("/users/{user_id}", response_class=HTMLResponse)
@user_io.timed("GET users/{id}")
async def user_page(request: Request, user_id: str):
    with user_io.stage("guard"):
        s = _guard(request)
    if not isinstance(s, Session):
        return s
    with user_io.stage("detail"):
        data = await user_io.run_db(_state(request).con, _user_detail, user_id)
    with user_io.stage("html"):
        if data is None:
            return _page(request, "404.html", s, status=404, nav="users")
        card, tracks, pay = data
        return _page(request, "user.html", s, c=card, nav="users", tracks=tracks, pay=pay,
                     grant_key=secrets.token_hex(16), revoke_key=secrets.token_hex(16),
                     STATUS_NAMES=payments.STATUS_NAMES, METHOD_NAMES=payments.METHOD_NAMES,
                     LEDGER_NAMES=payments.LEDGER_NAMES)


# Действия в карточке пользователя, доступные помощнику с правом moderation; остальные (логин, подписка) — владельцу.
MOD_NEEDS = {a: "moderation" for a in ("ban", "unban", "rblock", "runblock", "device", "logout_all")}


def _moderation_refusal(request: Request, s: Session, perms: frozenset[str], user_id: str, action: str) -> str | None:
    """Себя не банят; владельца не банит никто, а помощник не трогает его аккаунт вообще. → код ошибки или None."""
    blocking = action in ("ban", "rblock")
    if blocking and user_id == s.admin.user_id:
        return "self"
    owner_tg = _state(request).settings.owner_tg_id
    row = _state(request).con.execute("SELECT tg_id FROM users WHERE id = ?", (user_id,)).fetchone()
    if owner_tg and row is not None and row["tg_id"] == owner_tg and (blocking or staff.OWNER not in perms):
        return "owner"
    return None


@router.post("/users/{user_id}/{action}")
@user_io.timed("action")
async def user_action(request: Request, user_id: str, action: str, background: BackgroundTasks):
    with user_io.stage("guard"):
        s = _guard(request)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    path = f"/users/{user_id}"
    if not _csrf_ok(s, form):
        return _go(request, path, e="csrf")
    perms = _perms(request, s)
    if (MOD_NEEDS.get(action) or staff.OWNER) not in perms:
        return _forbidden(request, s)
    refusal = _moderation_refusal(request, s, perms, user_id, action)
    if refusal:
        return _go(request, path, e=refusal)
    con, who = _state(request).con, s.admin.login
    try:
        if action == "ban":
            ok, duration = bans.parse_duration(form.get("duration", "") or "навсегда")
            if not ok:
                return _go(request, path, e="bad_duration")
            users.ban(con, who, user_id, form.get("reason", ""), bans.until_from(duration))
            msg = "banned"
        elif action in ("rblock", "runblock"):
            row = con.execute("SELECT tg_id FROM users WHERE id = ?", (user_id,)).fetchone()
            if row is None or not row["tg_id"]:
                return _go(request, path, e="no_tg")
            if action == "runblock":
                bans.report_unblock(con, who, row["tg_id"])
                msg = "report_unblocked"
            else:
                ok, duration = bans.parse_duration(form.get("duration", "") or "навсегда")
                if not ok:
                    return _go(request, path, e="bad_duration")
                bans.report_block(con, who, row["tg_id"], form.get("reason", ""), bans.until_from(duration))
                msg = "report_blocked"
        elif action == "unban":
            users.unban(con, who, user_id)
            msg = "unbanned"
        elif action == "login":
            users.set_login(con, who, user_id, form.get("login", ""))
            msg = "login_set"
        elif action == "sub":
            try:
                days, amount = int(form.get("days", "")), int(form.get("amount", "0") or 0)
            except ValueError:
                return _go(request, path, e="bad_days")
            applied = await user_io.run_db(con, users.subscription_action, s, user_id, form.get("operation", ""),
                                           action, form.get("plan", ""), days, amount, form.get("note", ""), write=True)
            if applied:
                _notify_sub(request, background, user_id)
            msg = "sub_granted" if applied else "sub_repeat"
        elif action == "revoke_sub":
            if form.get("confirm") != "1":
                return _go(request, path, e="no_confirm")
            applied = await user_io.run_db(con, users.subscription_action, s, user_id, form.get("operation", ""),
                                           action, write=True)
            msg = "sub_revoked" if applied else "sub_repeat"
        elif action == "balance":
            msg = payments.adjust_balance(con, who, user_id, form.get("amount", ""), form.get("reason", ""))
        elif action == "device":
            users.end_device(con, who, user_id, form.get("device", ""))
            msg = "device_ended"
        elif action == "logout_all":
            users.logout_all(con, who, user_id)
            msg = "logged_out"
        else:
            return _go(request, path)
    except users.UserError as err:
        return _go(request, path, e=err.code)
    except payments.PayAdminError as err:
        return _go(request, path, e="bal_need_reason" if err.code == "pay_need_reason" else err.code)
    except bans.ModerationError as err:
        return _go(request, path, e="no_change" if err.code == "no_change" else err.code)
    return _go(request, path, m=msg)


# ---- настройки и журнал ----

@router.get("/settings", response_class=HTMLResponse)
async def settings_page(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    values = prefs.values(_state(request).con)
    return _page(request, "settings.html", s, sections=prefs.SECTIONS, values=values,
                 android_download_default=prefs.android_download_default(values["site_url"]),
                 pay_state=kassa.state(_state(request)), FEE_SECTION=prefs.FEE_SECTION, bad=request.query_params.get("k"),
                 nav="settings")


@router.post("/settings")
async def settings_submit(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/settings", e="csrf")
    st = _state(request)
    try:
        new = prefs.parse(form)
    except prefs.PrefError as err:
        return _go(request, "/settings", e=err.code, k=err.key)
    changed = prefs.save(st.con, new)
    if changed:
        prefs.apply(st.con, st.settings)
        users.audit(st.con, s.admin.login, "settings", None, changed=changed)
    return _go(request, "/settings", m="saved" if changed else "no_change")


# ---- оплаты ----

# ---- Промокоды (P04): только владелец, без изменения выпущенных условий ----


def _promo_origin_ok(request: Request) -> bool:
    """Только точный origin хоста админки. Для POST без Origin допускается собственный Referer."""
    expected = ("https" if _https(request) else "http") + "://" + request.url.netloc.lower()
    supplied = request.headers.get("origin")
    if supplied is not None:
        return supplied.strip().lower() == expected
    try:
        referer = urlsplit(request.headers.get("referer", ""))
        return f"{referer.scheme}://{referer.netloc}".lower() == expected
    except ValueError:
        return False


async def _promo_write(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    if not _promo_origin_ok(request):
        return _forbidden(request, s)
    form = await _form(request)
    # Форма читается асинхронно: после её чтения повторно подтверждаем сессию и право.
    current = _guard(request, staff.OWNER)
    if not isinstance(current, Session):
        return current
    if current.token_hash != s.token_hash or not _csrf_ok(current, form):
        return _forbidden(request, current)
    return current, form


def _promo_page(request: Request, s: Session, campaign=None, *, values=None, error="", status=200, simulation=None, q="", selected=""):
    st = _state(request)
    q = q.strip()[:100]
    if selected not in promo_admin.STATUSES:
        selected = ""
    if values is not None:
        view = "form"
    elif campaign is not None:
        view = "detail"
    else:
        view = "list"
    response = _page(request, "promotions.html", s, status=status, nav="promos", view=view,
                     enabled=st.settings.promotions_enabled, methods=payments.METHOD_NAMES,
                     floors=st.settings.promo_method_minimums, periods=promo_admin.PERIODS,
                     states=promo_admin.STATUSES, rows=promo_admin.list_campaigns(st.con, q, selected) if view == "list" else [],
                     q=q, selected=selected, c=campaign, values=values, error=error,
                     history=promo_admin.history(st.con, campaign["id"]) if view == "detail" else [],
                     usage=promo_admin.usage(st.con, campaign["id"]) if view == "detail" else {},
                     reviews=promo_admin.review_rows(st.con, campaign["id"]) if view == "detail" else [], simulation=simulation)
    # no-referrer превращает Origin навигационного POST в null в браузерах. Скрываем Referer
    # от других хостов, но оставляем same-origin формы совместимыми со строгим Origin/CSRF.
    response.headers["Referrer-Policy"] = "same-origin"
    return response


@router.get("/promotions", response_class=HTMLResponse)
async def promotions_page(request: Request):
    s = _guard(request, staff.OWNER)
    return s if not isinstance(s, Session) else _promo_page(request, s)


@router.post("/promotions/search", response_class=HTMLResponse)
async def promo_search(request: Request):
    # Поиск по коду только в теле формы: не оставляем код в URL, истории браузера и журнале запросов.
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    return _promo_page(request, s, q=form.get("q", ""), selected=form.get("status", ""))


@router.get("/promotions/new", response_class=HTMLResponse)
async def promo_new(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    return _promo_page(request, s, values=promo_admin.form_of())


@router.post("/promotions/new")
async def promo_create(request: Request):
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    try:
        campaign_id = promo_admin.create(_state(request).con, form, s.admin.login)
    except promo_admin.PromoError as exc:
        return _promo_page(request, s, values=promo_admin.form_of(form, raw=True), error=promo_admin.message(exc), status=400)
    return _go(request, f"/promotions/{campaign_id}", m="saved")


@router.get("/promotions/{campaign_id}/copy", response_class=HTMLResponse)
async def promo_copy(request: Request, campaign_id: int):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    c = promo_admin.get_campaign(_state(request).con, campaign_id)
    if c is None:
        return _page(request, "404.html", s, status=404)
    return _promo_page(request, s, values=promo_admin.form_of(c, clone=True))


@router.get("/promotions/{campaign_id}", response_class=HTMLResponse)
async def promo_detail(request: Request, campaign_id: int):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    c = promo_admin.get_campaign(_state(request).con, campaign_id)
    if c is None:
        return _page(request, "404.html", s, status=404)
    return _promo_page(request, s, c)


@router.post("/promotions/{campaign_id}/review/{selector}/{action}")
async def promotion_review_action(request: Request, campaign_id: int, selector: str, action: str):
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    st = _state(request)
    c = promo_admin.get_campaign(st.con, campaign_id)
    if c is None:
        return _page(request, "404.html", s, status=404)
    try:
        result = await promo_admin.review_action(st, campaign_id, selector, action, form, s.admin.login)
    except promo_admin.PromoError as exc:
        return _promo_page(request, s, c, error=promo_admin.message(exc), status=400)
    return _go(request, f"/promotions/{campaign_id}", m=result)


@router.post("/promotions/{campaign_id}/{action}")
async def promo_action(request: Request, campaign_id: int, action: str):
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    st = _state(request)
    c = promo_admin.get_campaign(st.con, campaign_id)
    if c is None:
        return _page(request, "404.html", s, status=404)
    try:
        if action == "preview":
            simulation = promo_admin.simulate(c, form, st.settings.promo_method_minimums)
            return _promo_page(request, s, c, simulation=simulation)
        if action not in ("active", "paused", "archived") or form.get("confirm") != "1":
            raise promo_admin.PromoError("no_confirm")
        promo_admin.set_status(st.con, campaign_id, action, s.admin.login)
    except promo_admin.PromoError as exc:
        return _promo_page(request, s, c, error=promo_admin.message(exc), status=400)
    return _go(request, f"/promotions/{campaign_id}", m="saved")


# ---- Подарочные акции (отдельно от денежных промокодов) ----


def _gift_page(request: Request, s: Session, campaign=None, *, values=None, error="", status=200):
    con = _state(request).con
    page = _int(request.query_params.get("page", "1"))
    preview, rows, history, account_names = {}, [], [], {}
    pages = 1
    view = "list"
    if values is not None:
        view = "form"
    elif campaign is not None:
        view = "detail"
        preview = gift_campaigns.preview(con, campaign["id"])
        pages = max(1, (campaign["grant_count"] + gift_admin.PAGE - 1) // gift_admin.PAGE)
        page = min(page, pages)
        history = gift_campaigns.history(con, campaign["id"], limit=gift_admin.PAGE, offset=(page - 1) * gift_admin.PAGE)
        ids = tuple(h["user_id"] for h in history if h["user_id"])
        if ids:
            account_names = {r["id"]: r["username"] or r["login"] for r in con.execute(
                "SELECT id, username, login FROM users WHERE id IN (" + ",".join("?" for _ in ids) + ")", ids)}
    else:
        rows = gift_campaigns.list_campaigns(con)
    response = _page(request, "gift_campaigns.html", s, status=status, nav="gifts", view=view,
                     c=campaign, values=values, rows=rows, error=error, preview=preview, history=history,
                     states=gift_admin.STATUSES, audiences=gift_admin.AUDIENCES,
                     notification_states=gift_admin.NOTIFICATION_STATES, account_names=account_names,
                     msk=gift_admin.display_date, page=page, pages=pages)
    response.headers["Referrer-Policy"] = "same-origin"
    return response


@router.get("/gift-campaigns", response_class=HTMLResponse)
async def gift_list(request: Request):
    s = _guard(request, staff.OWNER)
    return s if not isinstance(s, Session) else _gift_page(request, s)


@router.get("/gift-campaigns/new", response_class=HTMLResponse)
async def gift_new(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    return _gift_page(request, s, values=gift_admin.form_of(preset=request.query_params.get("preset") == "new-year-2027"))


@router.post("/gift-campaigns/new")
async def gift_create(request: Request):
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    try:
        campaign_id = gift_admin.create(_state(request).con, form, s.admin.login)
    except ValueError as exc:
        return _gift_page(request, s, values=gift_admin.form_of(form), error=gift_admin.error_message(exc), status=400)
    return _go(request, f"/gift-campaigns/{campaign_id}", m="saved")


@router.get("/gift-campaigns/{campaign_id}", response_class=HTMLResponse)
async def gift_detail(request: Request, campaign_id: int):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    c = gift_campaigns.get_campaign(_state(request).con, campaign_id) if 0 < campaign_id <= 2**63 - 1 else None
    if c is None:
        return _page(request, "404.html", s, status=404)
    return _gift_page(request, s, c)


@router.post("/gift-campaigns/{campaign_id}/{action}")
async def gift_action(request: Request, campaign_id: int, action: str):
    pair = await _promo_write(request)
    if not isinstance(pair, tuple):
        return pair
    s, form = pair
    con = _state(request).con
    c = gift_campaigns.get_campaign(con, campaign_id) if 0 < campaign_id <= 2**63 - 1 else None
    if c is None:
        return _page(request, "404.html", s, status=404)
    try:
        if action not in ("activate", "stop") or form.get("confirm") != "1":
            raise gift_admin.FormError("Подтверди действие на странице акции.")
        if action == "activate":
            # Hold the same write transaction for count confirmation and activation.
            # A second server process cannot register a new account between these steps.
            with tx(con):
                now = now_ms()
                current = gift_campaigns.preview(con, campaign_id, now=now)["eligible_count"]
                if form.get("eligible_count") != str(current):
                    raise gift_admin.FormError("Число подходящих аккаунтов изменилось. Проверь актуальный результат и подтверди запуск заново.")
                gift_campaigns.activate(con, campaign_id, s.admin.login, now=now)
        else:
            gift_campaigns.stop(con, campaign_id, s.admin.login)
    except ValueError as exc:
        return _gift_page(request, s, gift_campaigns.get_campaign(con, campaign_id), error=gift_admin.error_message(exc), status=400)
    return _go(request, f"/gift-campaigns/{campaign_id}", m="saved")


PAY_ACTIONS = ("check", "credit", "close", "refund", "close-test-review")


def _pay_query(f: dict[str, str]) -> str:
    return urlencode({k: v for k, v in f.items() if v})


@router.get("/payments", response_class=HTMLResponse)
async def payments_page(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    con = _state(request).con
    f = payments.parse_filters(request.query_params)
    page = _int(request.query_params.get("page", "1"))
    rows, total = payments.listing(con, f, page)
    pages = max(1, (total + payments.PAGE - 1) // payments.PAGE)
    link = lambda n: _base(request) + "/payments?" + urlencode({**{k: v for k, v in f.items() if v}, "page": n})  # noqa: E731
    dash = payments.dashboard(con, payments.dash_days(f))
    return _page(request, "payments.html", s, rows=rows, total=total, f=f, page=page, pages=pages, link=link,
                 dash=dash, dash_chart=charts.bars(dash["series"], "revenue", "выручка, ₽"), DASH_PERIODS=payments.DASH_PERIODS,
                 csv_query=_pay_query({k: v for k, v in f.items() if k != "d"}), dash_link=lambda d: _base(request) + "/payments?" + _pay_query({**f, "d": d}),
                 att=payments.attention(con), STATUS_NAMES=payments.STATUS_NAMES, METHOD_NAMES=payments.METHOD_NAMES,
                 METHOD_ANY=payments.METHOD_ANY, reason_of=payments.reason_of, nav="pay")


@router.get("/payments.csv")
async def payments_csv(request: Request):
    """Заказы под те же фильтры, что и список (право `panel`, как у списка). UTF-8 с BOM, без почты и ключей."""
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    f = payments.parse_filters(request.query_params)
    iso = lambda ms: datetime.fromtimestamp(ms / 1000, tz()).isoformat(timespec="seconds")  # noqa: E731
    body = "\ufeff" + payments.export_csv(_state(request).con, f, iso)   # BOM — Excel узнаёт UTF-8
    return Response(body, media_type="text/csv; charset=utf-8", headers={
        "Content-Disposition": f'attachment; filename="sonar-payments-{date.today().isoformat()}.csv"', "Cache-Control": "no-store"})


@router.get("/payments/{order_id}/refund", response_class=HTMLResponse)
async def payment_refund_page(request: Request, order_id: str):
    """Подтверждение возврата: номер заказа и сумма на виду. Только владелец."""
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    c = payments.card(_state(request).con, order_id)
    if c is None:
        return _go(request, "/payments", e="pay_no_order")
    if not c["can_refund"]:
        return _go(request, f"/payments/{order_id}", e="pay_not_refundable")
    return _page(request, "payment_refund.html", s, c=c, nav="pay")


@router.get("/payments/{order_id}", response_class=HTMLResponse)
async def payment_page(request: Request, order_id: str):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    c = payments.card(_state(request).con, order_id)
    if c is None:
        return _go(request, "/payments", e="pay_no_order")
    return _page(request, "payment.html", s, c=c, STATUS_NAMES=payments.STATUS_NAMES,
                 METHOD_NAMES=payments.METHOD_NAMES, LEDGER_NAMES=payments.LEDGER_NAMES, nav="pay")


@router.post("/payments/{order_id}/{action}")
async def payment_action(request: Request, order_id: str, action: str):
    """Деньги — только владельцу (как «Доступ» и «Настройки»). Всё идёт через `payments.apply`, см. admin/payments.py."""
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    path = f"/payments/{order_id}"
    if action not in PAY_ACTIONS:
        return _go(request, path)
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, path, e="csrf")
    st = _state(request)
    try:
        if action == "check":
            msg = await payments.reconcile(st, s.admin.login, order_id)
        elif action == "refund":
            if form.get("confirm") != "1":
                return _go(request, path, e="pay_no_confirm")
            msg = await payments.refund(st, s.admin.login, order_id, form.get("reason", ""))
        elif action == "credit":
            msg = await payments.credit(st, s.admin.login, order_id, form.get("reason", ""))
        elif action == "close-test-review":
            if form.get("confirm") != "1":
                return _go(request, path, e="pay_no_confirm")
            msg = payments.close_test_mismatch(st.con, s.admin.login, order_id, form.get("reason", ""))
        else:
            msg = payments.close_failed(st.con, s.admin.login, order_id, form.get("reason", ""))
    except payments.PayAdminError as err:
        return _go(request, path, e=err.code)
    return _go(request, path, m=msg)


def _audit_action(request: Request) -> str:
    action = request.query_params.get("a", "")
    return action if action in ACTIONS else ""


@router.get("/audit.csv")
async def audit_csv(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    action = _audit_action(request)
    iso = lambda ms: datetime.fromtimestamp(ms / 1000, tz()).isoformat(timespec="seconds")  # noqa: E731
    body = "\ufeff" + users.audit_csv(_state(request).con, action or None, iso)  # BOM — Excel узнаёт UTF-8
    name = f"sonar-audit{'-' + action if action else ''}-{date.today().isoformat()}.csv"
    return Response(body, media_type="text/csv; charset=utf-8",
                    headers={"Content-Disposition": f'attachment; filename="{name}"', "Cache-Control": "no-store"})


@router.get("/telemetry/{kind}.csv")
async def telemetry_csv(request: Request, kind: str):
    """Сводки для обучения Mix и сведения за 30 дней (telemetry.py): `mix` — треки и режимы, `blend` — переходы."""
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    view = request.query_params.getlist("view")
    if kind not in ("mix", "blend") or view not in ([], ["text"]):
        return _secure(Response(status_code=404)) if view else Response(status_code=404)
    con = _state(request).con
    diagnostic = kind == "blend" and request.query_params.getlist("schema") == ["diagnostic"]
    body = "\ufeff" + (telemetry.mix_csv(con) if kind == "mix" else telemetry.blend_csv(con, diagnostic=diagnostic))
    if view == ["text"]:
        # Тот же экспорт, но обычная навигация открывает его в браузере, а не в менеджере загрузок.
        return _secure(Response(body, media_type="text/plain", headers={"Content-Disposition": "inline"}))
    label = "blend-diagnostic" if diagnostic else kind
    return Response(body, media_type="text/csv; charset=utf-8", headers={
        "Content-Disposition": f'attachment; filename="sonar-{label}-{date.today().isoformat()}.csv"', "Cache-Control": "no-store"})


@router.get("/telemetry/{kind}/preview", response_class=HTMLResponse)
async def telemetry_preview(request: Request, kind: str):
    """Маленькая страница без скачивания файла, с тем же доступом, что у CSV."""
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    if kind != "mix" and kind != "blend":
        return _secure(Response(status_code=404))
    raw = request.query_params.get("page", "1")
    if len(raw) > len(str(telemetry.PREVIEW_MAX_PAGES)) or not raw.isascii() or not raw.isdecimal():
        return _secure(Response(status_code=404))
    page = int(raw)
    if not 1 <= page <= telemetry.PREVIEW_MAX_PAGES:
        return _secure(Response(status_code=404))
    data = telemetry.preview(_state(request).con, kind, page)
    return _page(request, "telemetry_preview.html", s, nav="audit", kind=kind,
                 title="Mix" if kind == "mix" else "Сведение", data=data, page=page,
                 max_rows=telemetry.PREVIEW_PAGE_SIZE * telemetry.PREVIEW_MAX_PAGES,
                 max_summaries=telemetry.PREVIEW_MAX_SUMMARIES)


@router.get("/audit", response_class=HTMLResponse)
async def audit_page(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    action = _audit_action(request)
    page = _int(request.query_params.get("page", "1"))
    rows, total = users.audit_page(_state(request).con, action or None, page)
    pages = max(1, (total + users.AUDIT_PAGE - 1) // users.AUDIT_PAGE)
    link = lambda n: _base(request) + "/audit?" + urlencode({"a": action, "page": n})  # noqa: E731
    return _page(request, "audit.html", s, rows=rows, total=total, a=action, page=page, pages=pages, link=link,
                 nav="audit")


# ---- сборки (SERVER_PROMPT этап 7) ----

CHANNEL_NAMES = builds_view.CHANNEL_LABELS   # release · beta · dev → «Для всех», «Бета», «Только мне»
LANG_NAMES = {"ru": "Русский", "en": "English", "uk": "Українська", "es": "Español", "de": "Deutsch", "pl": "Polski"}
templates.env.globals.update(CHANNEL_NAMES=CHANNEL_NAMES, LANG_NAMES=LANG_NAMES, BUILD_LANGS=builds.LANGS,
                             REQUIRED_LANGS=builds.REQUIRED_LANGS, BUILD_KEEP=builds.KEEP, BUILD_PLATFORMS=tuple(builds.FILES),
                             branch_title=builds_view.branch_title, fresh_build=builds_view.fresh,
                             releasable_to=builds_view.releasable_to)
LOGIN_SHOWN_MAX = 64


def _tab(source) -> tuple[str, str]:
    """Вкладки «Сборок»: платформа и канал из адреса или формы; мусор — первая платформа и «Для всех»."""
    platform, channel = source.get("p", ""), source.get("c", "")
    return (platform if platform in builds.FILES else next(iter(builds.FILES)),
            channel if channel in builds.CHANNELS else "release")


def _back(form) -> dict[str, str]:
    """Вернуть на ту же вкладку после кнопки."""
    platform, channel = _tab(form)
    return {"p": platform, "c": channel}


def _pauses(con, published: list) -> dict[int, dict]:
    """Действующие паузы сборок страницы: `{id сборки: {at, auto, who, reason}}`; `who` — логин администратора, поставившего вручную."""
    out = {}
    for b in published:
        paused = build_pauses.active(con, b.id)
        if paused is None:
            continue
        auto = paused["paused_by"] == "auto"
        row = None if auto else con.execute("SELECT login FROM admins WHERE id = ?", (paused["paused_by"],)).fetchone()
        out[b.id] = {"at": paused["paused_at"], "auto": auto, "who": row["login"] if row else paused["paused_by"],
                     "reason": paused["reason"]}
    return out


@router.get("/builds", response_class=HTMLResponse)
async def builds_page(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    st = _state(request)
    published = builds.listing(st.con)
    candidates, gh_error, chosen = [], None, None
    try:
        candidates = await st.github.releases()
    except builds.BuildError as err:
        gh_error = MESSAGES.get(err.code, err.code)
    tag = request.query_params.get("tag", "")
    if tag and builds.TAG_RE.match(tag):
        chosen = next((r for r in candidates if r.get("tag_name") == tag), None)
    platform, channel = _tab(request.query_params)
    names = {b.id: builds.audience_names(st.con, b) for b in published if b.audience}
    labels = {b.id: builds.audience_label(st.con, b) for b in published}
    site = [x for p in builds.FILES for x in builds.site_builds(st.con, p)]
    counts = {(b.platform, b.channel): 0 for b in published}
    for b in published:
        counts[(b.platform, b.channel)] += 1
    beta_error = MESSAGES.get(request.query_params.get("be", ""))
    return _page(request, "builds.html", s, pauses=_pauses(st.con, published), published=published, candidates=candidates, gh_error=gh_error,
                 chosen=chosen, out={b.tag for b in published}, names=names, labels=labels,
                 on_site={b.id for b, _ in site}, current_ids={b.id for b, is_current in site if is_current},
                 platform=platform, channel=channel, counts=counts,
                 selected_id=builds.selected_id(st.con, platform, channel),
                 branches=builds_view.group(published, platform, channel),
                 beta_holders=build_access.beta_holders(st.con), beta_error=beta_error,
                 beta_login=request.query_params.get("bl", "")[:LOGIN_SHOWN_MAX], nav="builds")


@router.post("/builds/publish")
async def builds_publish(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    tag = form.get("tag", "")
    if not _csrf_ok(s, form):
        return _go(request, "/builds", e="csrf")
    st = _state(request)
    notes = {lang: form.get(f"notes_{lang}", "") for lang in builds.LANGS}
    try:
        audience, rollout, deep = builds.parse_audience(st.con, form.get("audience", ""))
        b = await builds.publish(st.con, st.settings.data_dir, st.github, tag, form.get("channel", ""), notes,
                                 s.admin.login, audience=audience, minimum=form.get("minimum", ""), rollout=rollout, deep=deep)
    except builds.BuildError as err:
        return _go(request, "/builds", e=err.code, tag=tag if builds.TAG_RE.match(tag) else None)
    users.audit(st.con, s.admin.login, "publish_build", b.tag, channel=b.channel, version=b.version, size=b.size,
                sha256=b.sha256, audience=builds.audience_label(st.con, b) or None, minimum=b.minimum)
    if form.get("notify") and b.channel == "release":
        _broadcast(request, s, _bot_people().build_html(b), builds.recipient_ids(st.con, b), b.tag)
    return _go(request, "/builds", m="published")


def _bot_people():
    from ..bot import people   # бот подтягивает aiogram — админке он нужен только для текста и рассылки
    return people


def _broadcast(request: Request, s: Session, html: str, user_ids: list[str] | None, target: str | None) -> str:
    """Рассылка через бота; → код сообщения для админки."""
    st = _state(request)
    hook = getattr(st, "on_broadcast", None)
    if hook is None:
        return "no_bot"
    count = hook(html, user_ids)
    if count is None:
        return "broadcast_dup"
    users.audit(st.con, s.admin.login, "broadcast", target, recipients=count, audience="все" if user_ids is None else len(user_ids))
    return "broadcast_sent" if count else "broadcast_none"


@router.post("/builds/{build_id}/configure")
async def builds_configure(request: Request, build_id: int):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/builds", e="csrf", **_back(form))
    st = _state(request)
    try:
        audience, rollout, deep = builds.parse_audience(st.con, form.get("audience", ""))
        b = builds.configure(st.con, build_id, audience, form.get("minimum", ""), rollout=rollout, deep=deep)
    except builds.BuildError as err:
        return _go(request, "/builds", e=err.code, **_back(form))
    users.audit(st.con, s.admin.login, "configure_build", b.tag, channel=b.channel,
                audience=builds.audience_label(st.con, b) or "все", minimum=b.minimum)
    return _go(request, "/builds", m="configured", **_back(form))


@router.get("/broadcast", response_class=HTMLResponse)
async def broadcast_page(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    st = _state(request)
    reach = st.con.execute("SELECT COUNT(*) FROM users WHERE tg_id IS NOT NULL AND banned = 0").fetchone()[0]
    return _page(request, "broadcast.html", s, reach=reach, bot=getattr(st, "on_broadcast", None) is not None,
                 nav="broadcast")


@router.post("/broadcast")
async def broadcast_send(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/broadcast", e="csrf")
    text = (form.get("text") or "").strip()
    if not text:
        return _go(request, "/broadcast", e="broadcast_empty")
    if len(text) > 3000:
        return _go(request, "/broadcast", e="too_long")
    st = _state(request)
    try:
        ids = builds.resolve_audience(st.con, form.get("audience", ""))
    except builds.BuildError as err:
        return _go(request, "/broadcast", e=err.code)
    code = _broadcast(request, s, _bot_people().broadcast_html(text), ids, None)
    return _go(request, "/broadcast", **({"m": code} if code == "broadcast_sent" else {"e": code}))


@router.post("/builds/{build_id}/{action}")
async def builds_action(request: Request, build_id: int, action: str):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    back = _back(form)
    if not _csrf_ok(s, form):
        return _go(request, "/builds", e="csrf", **back)
    if action not in ("revoke", "restore", "promote", "site_show", "site_hide", "pin", "unpin", "pause", "resume"):
        return _go(request, "/builds", e="no_build", **back)
    st = _state(request)
    if action in ("pause", "resume"):
        return _pause_action(request, s, build_id, action, back)
    if action in ("pin", "unpin"):
        try:
            target = builds.get(st.con, build_id)
            if not target or (action == "pin" and not builds.file_path(st.settings.data_dir, target).is_file()):
                raise builds.BuildError("no_build")
            b = builds.select_build(st.con, build_id, action == "pin")
        except builds.BuildError as err:
            return _go(request, "/builds", e=err.code, **back)
        users.audit(st.con, s.admin.login, f"{action}_build", b.tag, channel=b.channel, platform=b.platform)
        return _go(request, "/builds", **back)
    if action in ("site_show", "site_hide"):
        try:
            b = builds.set_on_site(st.con, build_id, action == "site_show")
        except builds.BuildError as err:
            return _go(request, "/builds", e=err.code, **back)
        users.audit(st.con, s.admin.login, action, b.tag, channel=b.channel, version=b.version)
        return _go(request, "/builds", m="site_shown" if action == "site_show" else "site_hidden", **back)
    if action == "promote":
        return _promote(request, s, build_id, form, back)
    try:
        b = builds.set_revoked(st.con, build_id, action == "revoke")
    except builds.BuildError as err:
        return _go(request, "/builds", e=err.code, **back)
    users.audit(st.con, s.admin.login, f"{action}_build", b.tag, channel=b.channel)
    return _go(request, "/builds", m="revoked" if action == "revoke" else "restored", **back)


def _pause_action(request: Request, s: Session, build_id: int, action: str, back: dict) -> RedirectResponse:
    """Ручная пауза и возобновление: повтор не ошибка и в журнал второй раз не пишется."""
    st = _state(request)
    b = builds.get(st.con, build_id)
    if b is None:
        return _go(request, "/builds", e="no_build", **back)
    by = str(s.admin.id)
    if action == "pause":
        changed = build_pauses.pause(st.con, b.id, by=by, reason={"rule": "manual"}, now=now_ms())
    else:
        changed = build_pauses.resume(st.con, b.id, by=by, now=now_ms())
    if changed:
        users.audit(st.con, s.admin.login, f"build_{action}", b.tag, build_id=b.id, channel=b.channel, version=b.version)
    done = {"pause": ("build_paused", "pause_already"), "resume": ("build_resumed", "resume_already")}[action]
    return _go(request, "/builds", m=done[0] if changed else done[1], **back)


def _promote(request: Request, s: Session, build_id: int, form: dict, back: dict) -> RedirectResponse:
    """«Выдать в бету» / «Выпустить всем» (`target` в форме; без него — всем). Объявление в Telegram — только по галочке."""
    st = _state(request)
    target = form.get("target") or "release"
    try:
        b = builds.promote(st.con, st.settings.data_dir, build_id, s.admin.login, target)
    except builds.BuildError as err:
        return _go(request, "/builds", e=err.code, **back)
    users.audit(st.con, s.admin.login, "promote_build", b.tag, channel=b.channel, to=target)
    if form.get("notify") and b.channel == "release":
        _broadcast(request, s, _bot_people().build_html(b), None, b.tag)
    return _go(request, "/builds", m="to_beta" if b.channel == "beta" else "promoted", **back)


@router.post("/beta/grant")
async def beta_grant(request: Request):
    """Выдать бету по логину; неизвестный логин — ошибка рядом с полем, а не на всю страницу."""
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    back = _back(form)
    if not _csrf_ok(s, form):
        return _go(request, "/builds", e="csrf", **back)
    login = form.get("login", "").strip()[:LOGIN_SHOWN_MAX]
    try:
        build_access.grant_beta(_state(request).con, login, True, s.admin.login)
    except builds.BuildError as err:
        return _go(request, "/builds", be=err.code, bl=login, **back)
    return _go(request, "/builds", m="beta_granted", **back)


@router.post("/beta/revoke")
async def beta_revoke(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    back = _back(form)
    if not _csrf_ok(s, form):
        return _go(request, "/builds", e="csrf", **back)
    try:
        build_access.grant_beta(_state(request).con, form.get("login", ""), False, s.admin.login)
    except builds.BuildError as err:
        return _go(request, "/builds", e=err.code, **back)
    return _go(request, "/builds", m="beta_revoked", **back)


# ---- сервер: обновление по частям без панели (sonar/updater.py) ----

SITE_RESULT = {"updated": "site_updated", "same": "site_same", "none": "site_none", "failed": "site_failed"}


@router.get("/server", response_class=HTMLResponse)
async def server_page(request: Request):
    s = _guard(request, 'server')
    if not isinstance(s, Session):
        return s
    upd = _state(request).updater
    checked = request.query_params.get("check") == "1"
    from .. import diag
    from ..api.status import HTTP   # локально: не плодим связей на уровне модуля
    return _page(request, "server.html", s, available=upd.available(), current=upd.current(),
                 http_start=HTTP.last_start_ms, http_restarts=HTTP.restarts_24h(), rss=diag.rss_mb(),
                 st=await upd.check(force=True) if checked and upd.available() else None, checked=checked,
                 last=upd.last_result(), restarting=upd.restarting, kassa=kassa.page_data(_state(request)), nav="server")


LAUNCH_FILTER_MAX_LEN = 64


def _launch_query(request: Request) -> tuple[int, dict[str, str]]:
    """Период и фильтры из query: только белый список измерений, невалидный период — 7 суток."""
    from .. import launch_stats
    raw_days = request.query_params.get("days", "")
    days = int(raw_days) if raw_days.isdigit() and int(raw_days) in launch_stats.PERIOD_DAYS else launch_stats.PERIOD_DAYS[0]
    filters = {}
    for dim in launch_stats.DIMENSIONS:
        value = request.query_params.get(dim, "").strip()
        if value and len(value) <= LAUNCH_FILTER_MAX_LEN:
            filters[dim] = value
    return days, filters


@router.get("/launch-stats", response_class=HTMLResponse)
async def launch_stats_page(request: Request):
    session = _guard(request, staff.OWNER)
    if not isinstance(session, Session):
        return session
    from .. import launch_stats
    from ..db import now_ms
    days, filters = _launch_query(request)
    data = launch_stats.summary(_state(request).con, now_ms(), days=days, filters=filters)
    data["daily"] = [{**d, "label": datetime.fromtimestamp(d["day"] / 1000, timezone.utc).strftime("%d.%m")}
                     for d in data["daily"]]
    return _page(request, "launch_stats.html", session, stats=data, filters=filters, periods=launch_stats.PERIOD_DAYS,
                 dimensions=launch_stats.DIMENSIONS, nav="launch_stats")


@router.get("/monitor", response_class=HTMLResponse)
async def monitor_page(request: Request):
    session = _guard(request, staff.OWNER)
    if not isinstance(session, Session):
        return session
    from . import monitor_view
    state = _state(request)
    period = request.query_params.get("period", "hour")
    if period not in monitor_view.PERIODS:
        period = "hour"
    if state.monitor_db_path is None:
        data = monitor_view.data(state.con, period)
    else:
        data = await asyncio.to_thread(monitor_view.read_path, state.monitor_db_path, period)
    return _page(request, "monitor.html", session, monitor=data, nav="monitor")


@router.post("/server/kassa")
async def server_kassa(request: Request):
    """«Проверить» в блоке «Касса»: DNS, HTTPS, ключи, callback; итог сохраняется и виден на странице. Право то же, что у «Сервера»."""
    s = _guard(request, 'server')
    if not isinstance(s, Session):
        return s
    if not _csrf_ok(s, await _form(request)):
        return _go(request, "/server", e="csrf")
    st = _state(request)
    result = await kassa.run(st)
    users.audit(st.con, s.admin.login, "kassa_check", None, failed=[i["key"] for i in result["items"] if i["ok"] is False])
    return _go(request, "/server", m="kassa_checked")


@router.post("/server/{part}")
async def server_update(request: Request, part: str):
    s = _guard(request, 'server')
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/server", e="csrf")
    st = _state(request)
    if part not in ("site", "server", "all", "restart"):
        return _go(request, "/server", e="bad_part")
    if not st.updater.available():
        return _go(request, "/server", e="no_restart")
    if part == "site":
        state = await st.updater.update_site()
        users.audit(st.con, s.admin.login, "update_site", state)
        return _go(request, "/server", m=SITE_RESULT[state])
    if part != "restart":
        await st.updater.check()   # нужна цель, с которой потом сверим коммит
    if not st.updater.request_restart(part, source="admin", by=s.admin.login):
        return _go(request, "/server", e="no_restart")
    users.audit(st.con, s.admin.login, "restart_server" if part == "restart" else "update_server", part)
    return _go(request, "/server", m="restarting")


# ---- доступ: права помощников (staff.py), только владелец ----

def _access_page(request: Request, s: Session, **ctx) -> HTMLResponse:
    return _page(request, "access.html", s, rows=staff.listing(_state(request).con), nav="access", **ctx)


@router.get("/access", response_class=HTMLResponse)
async def access_page(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    return _access_page(request, s)


@router.post("/access")
async def access_grant(request: Request):
    """Поставить права галочками; новый вход в админку — пароль показывается прямо в ответе, не в адресе."""
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/access", e="csrf")
    st = _state(request)
    user = staff.find(st.con, form.get("user", ""))
    if user is None:
        return _go(request, "/access", e="no_user")
    perms = {p for p in staff.PERMS if form.get("perm_" + p) == "1"}
    try:
        password = staff.grant(st.con, _auth(request), s.admin.login, user, perms, st.settings.owner_tg_id)
    except staff.StaffError as err:
        return _go(request, "/access", e=err.code)
    if password is None:
        return _go(request, "/access", m="staff_saved" if perms else "staff_revoked")
    return _access_page(request, s, new_login=user["login"], new_password=password)


@router.post("/access/revoke")
async def access_revoke(request: Request):
    s = _guard(request, staff.OWNER)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/access", e="csrf")
    st = _state(request)
    user = st.con.execute("SELECT * FROM users WHERE id = ?", (form.get("user", ""),)).fetchone()
    if user is None:
        return _go(request, "/access", e="no_user")
    try:
        staff.revoke(st.con, _auth(request), s.admin.login, user)
    except staff.StaffError as err:
        return _go(request, "/access", e=err.code)
    return _go(request, "/access", m="staff_revoked")


# ---- тексты (PACK_1 §5) ----

LYRICS_BODY_MAX = lyrics.MAX_BYTES * 2 + 64 * 1024   # текст + файл + поля формы
LYRICS_TABS = {"popular": "Популярное без текста", "misses": "Треки без текста", "ignored": "Игнорируемые",
               "rules": "Словарь и перезаливщики"}


def _self_user(request: Request, s: Session) -> str | None:
    """Аккаунт Sonar того, кто в админке: у помощника — его, у владельца — по Telegram из настроек (`SONAR_OWNER_TG_ID`)."""
    if s.admin.user_id:
        return s.admin.user_id
    st = _state(request)
    if st.settings.owner_tg_id:   # по логину не ищем: регистрация открыта, «folzy» может оказаться кто угодно
        r = st.con.execute("SELECT id FROM users WHERE tg_id = ?", (st.settings.owner_tg_id,)).fetchone()
        if r:
            return r["id"]
    return None


@router.get("/lyrics", response_class=HTMLResponse)
async def lyrics_page(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    con = _state(request).con
    qp = request.query_params
    tab = qp.get("tab", "popular") if qp.get("tab", "popular") in LYRICS_TABS else "popular"
    days = 30 if qp.get("days") == "30" else 7
    page = _int(qp.get("page", "1"))
    ctx = {"tab": tab, "tabs": LYRICS_TABS, "days": days, "page": page, "pages": 1, "rows": [], "total": 0}
    if tab == "popular":
        ctx["rows"] = lyrics.popular(con, days)
    elif tab in ("misses", "ignored"):
        rows, total = lyrics.misses(con, ignored=tab == "ignored", page=page, per=25 if tab == "misses" else 10)
        ctx.update(rows=rows, total=total, pages=max(1, -(-total // (25 if tab == "misses" else 10))))
    else:
        ctx["rules"] = lyrics.rules(con)
    return _page(request, "lyrics.html", s, nav="lyrics", **ctx)


@router.post("/lyrics/rules")
async def lyrics_rules_submit(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not _csrf_ok(s, form):
        return _go(request, "/lyrics", tab="rules", e="csrf")
    con = _state(request).con
    r = lyrics.rules(con)
    r["dash_artists"] = lyrics.split_names(form.get("dash_artists", ""))
    r["reuploaders"] = lyrics.split_names(form.get("reuploaders", ""))
    r["authors"] = lyrics.split_names(form.get("authors", ""))
    lyrics.save_rules(con, r)
    users.audit(con, s.admin.login, "lyrics_rules", None, dash=len(r["dash_artists"]), reuploaders=len(r["reuploaders"]),
                authors=len(r["authors"]))
    return _go(request, "/lyrics", tab="rules", m="lyrics_rules")


@router.post("/lyrics/miss/{action}")
async def lyrics_miss_action(request: Request, action: str):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    back = form.get("back", "misses") if form.get("back") in LYRICS_TABS else "misses"
    if not _csrf_ok(s, form):
        return _go(request, "/lyrics", tab=back, e="csrf")
    if action not in ("ignore", "unignore", "forget"):
        return _go(request, "/lyrics", tab=back)
    con = _state(request).con
    ref = form.get("ref", "")
    if action == "forget":
        con.execute("DELETE FROM lyrics_misses WHERE ref = ?", (ref,))
    else:
        lyrics.set_ignored(con, ref, action == "ignore")
    return _go(request, "/lyrics", tab=back)


def _lyrics_card(request: Request, s: Session, ref: str, status: int = 200, **ctx) -> HTMLResponse:
    con = _state(request).con
    title, artist = lyrics.meta(con, ref)
    r = lyrics.rules(con)
    return _page(request, "lyrics_track.html", s, status=status, nav="lyrics", ref=ref, title=title, artist=artist,
                 overrides=lyrics.overrides(con, ref), self_id=_self_user(request, s), pair=r["pairs"].get(ref),
                 instrumental=ref in r["ignore"], miss=con.execute("SELECT * FROM lyrics_misses WHERE ref = ?", (ref,)).fetchone(),
                 **ctx)


@router.get("/lyrics/go")
async def lyrics_go(request: Request):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    ref = request.query_params.get("ref", "").strip()
    return _go(request, "/lyrics/" + ref) if lyrics.valid_ref(ref) else _go(request, "/lyrics", e="bad_ref")


@router.get("/lyrics/{ref}", response_class=HTMLResponse)
async def lyrics_track(request: Request, ref: str):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    if not lyrics.valid_ref(ref):
        return _page(request, "404.html", s, status=404, nav="lyrics")
    return _lyrics_card(request, s, ref)


@router.post("/lyrics/{ref}", response_class=HTMLResponse)
async def lyrics_track_submit(request: Request, ref: str):
    """Предпросмотр или сохранение: вставленный текст, файл .lrc/.txt или ID на lrclib; кому — всем или себе."""
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    if not lyrics.valid_ref(ref):
        return _page(request, "404.html", s, status=404, nav="lyrics")
    # файл Starlette пишет на диск целиком ещё до нашей проверки — огромное тело отбиваем по заголовку
    if int(request.headers.get("content-length") or 0) > LYRICS_BODY_MAX:
        return _lyrics_card(request, s, ref, status=413, error="Файл больше 256 КБ")
    raw = await request.form()
    form = {k: v for k, v in raw.items() if isinstance(v, str)}
    if not _csrf_ok(s, form):
        return _go(request, "/lyrics/" + ref, e="csrf")
    con = _state(request).con
    scope = "self" if form.get("scope") == "self" else "all"
    # источник после предпросмотра файла или lrclib едет скрытым полем, иначе при сохранении стал бы «paste»
    kept = form.get("source", "")
    text, source = form.get("text", ""), kept if kept in ("paste", "file") or kept.startswith("lrclib:") else "paste"
    try:
        upload = raw.get("file")
        if upload is not None and not isinstance(upload, str) and getattr(upload, "filename", ""):
            data = await upload.read(lyrics.MAX_BYTES + 1)
            text, source = lyrics.read_upload(data, upload.filename), "file"
        elif form.get("lrclib_id", "").strip():
            lid = form["lrclib_id"].strip()
            text, source = await lyrics.fetch_lrclib(lid), f"lrclib:{lid}"
        text = lyrics.clean_text(text)
    except lyrics.LyricsError as err:
        return _lyrics_card(request, s, ref, status=400, error=str(err), draft=text, scope=scope)
    parsed = lyrics.parse(text)
    if form.get("action") != "save" or parsed.errors:
        return _lyrics_card(request, s, ref, status=400 if parsed.errors else 200, preview=parsed, draft=text,
                            scope=scope, source=source)
    who = _self_user(request, s) if scope == "self" else "all"
    if who is None:
        return _go(request, "/lyrics/" + ref, e="no_self")
    lyrics.set_override(con, ref, who, text, source, s.admin.login)
    users.audit(con, s.admin.login, "lyrics_set", ref, scope=scope, source=source, synced=parsed.synced)
    return _go(request, "/lyrics/" + ref, m="lyrics_saved")


@router.post("/lyrics/{ref}/{action}")
async def lyrics_track_action(request: Request, ref: str, action: str):
    s = _guard(request)
    if not isinstance(s, Session):
        return s
    form = await _form(request)
    if not lyrics.valid_ref(ref):
        return _go(request, "/lyrics", e="bad_ref")
    if not _csrf_ok(s, form):
        return _go(request, "/lyrics/" + ref, e="csrf")
    con = _state(request).con
    if action == "remove":
        scope = form.get("scope", "all")
        if scope != "all" and scope != _self_user(request, s):
            return _go(request, "/lyrics/" + ref)   # чужой «только себе» снимает только он сам
        if lyrics.remove_override(con, ref, scope):
            users.audit(con, s.admin.login, "lyrics_removed", ref, scope="all" if scope == "all" else "self")
        return _go(request, "/lyrics/" + ref, m="lyrics_removed")
    if action == "pair":
        lyrics.set_pair(con, ref, form.get("artist", ""), form.get("title", ""), display=form.get("display") == "1")
        users.audit(con, s.admin.login, "lyrics_rules", ref, pair=bool(form.get("artist") and form.get("title")))
        return _go(request, "/lyrics/" + ref, m="lyrics_rules")
    if action == "instrumental":
        lyrics.set_instrumental(con, ref, form.get("on") == "1")
        users.audit(con, s.admin.login, "lyrics_rules", ref, instrumental=form.get("on") == "1")
        return _go(request, "/lyrics/" + ref, m="lyrics_rules")
    return _go(request, "/lyrics/" + ref)


from . import flags  # noqa: E402,F401  (страница «Функции»: роуты на этом же `router`, подключается после всех общих помощников)
