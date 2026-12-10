"""Тексты и кнопки экранов бота по docs/BOT.md (вид сверен с макетом server/bot/mockup)."""
from __future__ import annotations

import json
from html import escape
from datetime import datetime, timezone

from ..accounts import User
from ..posts import Draft
from ..releases import AUDIENCES, PLATFORMS, Release, target_label
from ..builds_view import CHANNEL_LABELS as BUILD_CHANNELS   # одна копия подписей каналов с админкой
from ..builds import FILES as BUILD_FILES
from ..config import REPO_DIR, Settings
from ..status import DOWN, OK, PARTIAL, Item
from .emoji import e, h
from .ui import Btn, Screen, code, quote

MONTHS = ["января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"]
DAYS = ["воскресенье", "понедельник", "вторник", "среду", "четверг", "пятницу", "субботу"]
PERIODS = {"day": ("День", 1), "week": ("Неделя", 7), "month": ("Месяц", 30), "half": ("Полгода", 182), "year": ("Год", 365)}
PLATFORMS = {"windows": "Windows", "ios": "iOS", "android": "Android"}


def back(cb: str) -> Btn:
    return Btn("Назад", "back", cb)


def date_ru(ms: int) -> str:
    d = datetime.fromtimestamp(ms / 1000, tz=timezone.utc)
    return f"{d.day} {MONTHS[d.month - 1]} {d.year}"


# ---- без аккаунта, вход, регистрация ----

def notice(s: Settings | None) -> str:
    """Объявление из админки (Настройки → Тексты бота) цитатой; пусто — ничего."""
    return "\n" + quote(h(s.bot_notice)) if s and s.bot_notice.strip() else ""


def guest(s: Settings | None = None) -> Screen:
    return Screen(
        banner="main",
        html=f"Привет! Это <b>Sonar</b> — твой музыкальный плеер.\n"
             + quote("Аккаунт не привязан к Sonar\nВойди или зарегистрируйся, чтобы продолжить") + notice(s),
        kb=[[Btn("Войти", "login", "login"), Btn("Регистрация", "register", "register")]],
    )


def report_guest(s: Settings | None = None) -> Screen:
    """`start=report` с сайта, а Telegram не привязан: обращение пишут из аккаунта (FIXES Э8 п. 3)."""
    return Screen(
        banner="main",
        html=f"<b>Баг / Идея</b> {e('info')}\n"
             + quote("Привяжи аккаунт, чтобы написать\nВойди или зарегистрируйся, потом открой «Баг / Идея» в меню")
             + notice(s),
        kb=[[Btn("Войти", "login", "login"), Btn("Регистрация", "register", "register")]],
    )


def login_ask() -> Screen:
    return Screen(banner="login", html=f"<b>Вход</b> {e('login')}\n" + quote("Введи свой <b>логин</b>:"),
                  kb=[[Btn("Быстрая ссылка", "quick_link", "quick")], [Btn("Отмена", "cancel", "cancel")]])


def password_ask() -> Screen:
    return Screen(html=f"<b>Вход</b> {e('key')}\n" + quote("Теперь введи <b>пароль</b>:"),
                  kb=[[Btn("Отмена", "cancel", "cancel")]])


def no_user() -> Screen:
    return Screen(html=f"{e('cancel')} Такого аккаунта нет",
                  kb=[[Btn("Попробовать снова", "refresh", "login"), Btn("Регистрация", "register", "register")]])


def quick(url: str, until: str) -> Screen:
    return Screen(banner="login",
                  html=f"{e('quick_link')} <b>Быстрая ссылка</b>\n"
                       + quote(f"Открой на устройстве, где ты уже вошёл в Sonar. {e('wait')} Действует до <b>{until}</b>"),
                  kb=[[Btn("Открыть в Sonar", "logo_sonar", url=url)], [back("login")]])


def quick_expired() -> Screen:
    return Screen(banner="login", html=f"{e('wait')} <b>Ссылка истекла</b>\n" + quote("Ссылка живёт 5 минут. Сделай новую."),
                  kb=[[Btn("Новая ссылка", "refresh", "quick")], [back("login")]])


def success_linked(login: str) -> Screen:
    return Screen(html=f"<b>Успешно!</b> {e('success')}\n" + quote(f"Аккаунт {code(login)} теперь привязан к Telegram"))


def link_approve(login: str, who: str, ready: bool, code_: str) -> Screen:
    """Вход нового устройства через бота (BOT.md §3): «Разрешить» появляется через 3 секунды."""
    kb = ([[Btn("Разрешить", "confirm", f"lk:a:{code_}")]] if ready else []) + [[Btn("Отклонить", "cancel", f"lk:r:{code_}")]]
    return Screen(banner="login",
                  html=f"{e('status_down')} <b>Авторизация в аккаунт</b>\n"
                       + quote(f"Разрешить доступ к аккаунту {code('@' + login)} для: <b>{h(who)}</b>")
                       + quote("Если тебе прислали эту ссылку и просят нажать — не разрешай. Так получают доступ к чужим аккаунтам."),
                  kb=kb)


def tg_link_confirm(login: str, code_: str) -> Screen:
    return Screen(banner="login",
                  html=f"{e('integration')} <b>Привязать Telegram</b>\n"
                       + quote(f"Привязать этот Telegram к аккаунту {code('@' + login)}? Через него можно будет входить в Sonar."),
                  kb=[[Btn("Привязать", "confirm", f"lk:t:{code_}")], [Btn("Отмена", "cancel", f"lk:r:{code_}")]])


def link_done(text: str, ok: bool = True) -> Screen:
    return Screen(html=(f"<b>Готово</b> {e('success')}\n" if ok else f"{e('cancel')} ") + quote(text))


def register_ask() -> Screen:
    return Screen(banner="register",
                  html=f"<b>Регистрация</b> {e('register')}\n" + quote("Придумай <b>логин</b>:\n3–24 символа: a-z, 0-9, _ и точка"),
                  kb=[[Btn("Отмена", "cancel", "cancel")]])


def register_password(login: str) -> Screen:
    return Screen(html=f"<b>Регистрация</b> {e('key')}\n"
                       + quote(f"Логин {code(login)} свободен. Придумай <b>пароль</b> (от 8 символов):"),
                  kb=[[Btn("Отмена", "cancel", "cancel")]])


def register_again() -> Screen:
    return Screen(html=f"<b>Регистрация</b> {e('key')}\n" + quote("Введи пароль <b>ещё раз</b>:"),
                  kb=[[Btn("Отмена", "cancel", "cancel")]])


def registered(login: str, s: Settings) -> Screen:
    return Screen(html=f"<b>Успешно!</b> {e('success')}\n" + quote(f"Аккаунт {code(login)} создан и привязан к Telegram"),
                  kb=[[Btn("Скачать Sonar", "download", "versions")]])


def bye() -> Screen:
    return Screen(html=f"Ок, в другой раз {e('bye')}")


ERRORS = {
    "registration_closed": f"{e('cancel')} Регистрация сейчас закрыта. Загляни позже.",
    "login_format": f"{e('cancel')} Логин — 3–24 символа: <code>a-z 0-9 _ .</code>",
    "login_taken": f"{e('cancel')} Такой логин уже занят. Придумай другой:",
    "password_short": f"{e('cancel')} Пароль — от 8 символов",
    "password_mismatch": f"{e('cancel')} Пароли не совпадают. Придумай пароль заново:",
    "bad_password": f"{e('cancel')} Неверный пароль",
    "too_many": f"{e('warning')} Слишком много попыток, попробуй через 15 минут",
    "no_password": f"{e('warning')} Сначала задай пароль в приложении — иначе потом не войдёшь.",
    "tg_taken": f"{e('warning')} Этот Telegram уже привязан к другому аккаунту.",
}


# ---- главное меню и профиль ----

def main(user: User, s: Settings) -> Screen:
    return Screen(
        banner="main",
        html=f"Привет, <b>{h(user.display_name)}</b>! {e('profile')}\n\nЧем я могу помочь?\n"
             + quote(f"Поддержка — кнопка {e('bug')} Баг / Идея ниже") + notice(s),
        kb=[[Btn("Профиль", "profile", "profile"), Btn("Статистика", "stats", "stats:week")],
            [Btn("Сервисы", "services", "services"), Btn("Баг / Идея", "bug", "report")],
            [Btn("Скачать Sonar", "download", "versions")]],
    )


def profile(user: User, services: dict[str, bool], week: tuple[int, int], s: Settings,
            login_code: str | None = None, lounge: bool = False) -> Screen:
    """Профиль. `login_code` — свежий одноразовый код: первой строкой «Открыть кабинет» с входом (web_login_codes.py);
    `lounge` — у человека действующая Deep и есть закрытый чат: кнопка «Sonar Deep Lounge»."""
    mark = lambda ok: e("ok") if ok else e("down")  # noqa: E731
    svc = [f"{e('logo_soundcloud')} SoundCloud {mark(services['soundcloud'])}",
           f"{e('logo_yandex_music')} Яндекс Музыка {mark(services['yandex'])}"]
    html = (f"{e('profile')} <b>Твой профиль</b>\n"
            + quote(f"Имя: <a href=\"{s.site_url}/@{h(user.username)}\"><b>@{h(user.username)}</b></a>\n"
                    f"Логин: <tg-spoiler>{h(user.login)}</tg-spoiler> · {code(f'#{user.number}')}\n"
                    f"{e('date')} с {date_ru(user.created_at)}", "Аккаунт")
            + quote("\n".join(svc), "Сервисы")
            + quote(f"{e('time')} {week[0]} мин · {e('track')} {week[1]} треков", "Неделя"))
    kb = []
    if login_code:
        html += f"\n{e('info')} Ссылка входа живёт 5 минут и сработает один раз."
        kb.append([Btn("Открыть кабинет", "profile", url=f"{s.site_url}/account?t={login_code}")])
    kb += [[Btn("Рефералка", "referral", "referral"), Btn("Интеграция", "integration", "integration")]]
    if lounge:
        kb.append([Btn("Sonar Deep Lounge", "users", "deep:chat")])
    kb += [[Btn("Выйти", "logout", "logout")], [Btn("Версии", "versions", "versions")], [back("main")]]
    return Screen(banner="profile", html=html, kb=kb)


def integration(token: str | None, s: Settings) -> Screen:
    head = f"{e('integration')} <b>Интеграция</b>\n\n"
    if not token:
        return Screen(html=head + quote("Токена нет. Он нужен selfbot и своим сервисам: «сейчас играет», профиль."),
                      kb=[[Btn("Создать токен", "success", "token:new")], [back("profile")]])
    api = (s.public_url or "https://try-sonar.ru") + "/api"
    return Screen(
        html=head
        + f"Сейчас играет {e('listening')}\n" + quote(f"GET {api}/oauth/now?token=...\nТекущий трек, обложка, тайминги") + "\n"
        + f"Профиль {e('profile')}\n" + quote(f"GET {api}/oauth/profile?token=...\nНикнейм и аватарка") + "\n"
        + f"{e('key')} Токен: <tg-spoiler>{code(token)}</tg-spoiler>",
        kb=[[Btn("Скопировать токен", "copy", copy=token)],
            [Btn("Обновить токен", "refresh", "token:ask_new")],
            [Btn("Отозвать токен", "revoke", "token:ask_revoke")],
            [back("profile")]],
    )


def ask(text: str, yes_cb: str, no_cb: str) -> Screen:
    return Screen(html=f"{e('warning')} <b>Точно?</b>\n" + quote(text),
                  kb=[[Btn("Да", "confirm", yes_cb), Btn("Назад", "back", no_cb)]])


def referral(user: User, invited: int, bot_username: str, balance: int = 0) -> Screen:
    link = f"https://t.me/{bot_username}?start=ref_{user.referral_code}"
    share = f"https://t.me/share/url?url={link}&text=Слушаю музыку в Sonar — заходи"
    return Screen(
        html=f"{e('referral')} <b>Рефералка</b>\n"
        + quote(f"{e('key')} Код: {code(user.referral_code)}\n{e('integration')} <a href=\"{link}\">Открыть ссылку</a>\n"
                f"{e('users')} Приглашено: <b>{invited}</b>\n{e('badge_diamond')} Баланс: <b>{balance} ₽</b>")
        + quote(f"{e('info')} Друг пришёл по твоей ссылке — 20 % от его оплат идут тебе на баланс. "
                "Вывести баланс нельзя."),
        kb=[[Btn("Поделиться", "share", url=share)], [back("profile")]],
    )


def _latest_release() -> dict | None:
    try:
        items = json.loads((REPO_DIR / "updates" / "changelog.json").read_text(encoding="utf-8"))
        return items[0] if items else None
    except (OSError, ValueError):
        return None


VERSION_PLATFORMS = ("windows", "ios", "android")


def download_url(s: Settings, platform: str) -> str:
    """Общая ссылка «Скачать» платформы: Windows и iPhone — из настроек, остальные (Android) — файл выпущенной сборки на сайте."""
    own = {"windows": s.download_url, "ios": s.download_url_ios}.get(platform)
    return own or f"{s.site_url.rstrip('/')}/downloads/release/{BUILD_FILES[platform]}"


def versions(s: Settings, current: dict | None = None, owner: bool = False) -> Screen:
    """«Версии»: то, что владелец выпустил на сайте (`builds`, канал «релиз»). Ничего не выпущено — так и пишем, а не прочерк.
    `current` — {платформа: Build | None}. Владельцу — кнопка «Выпустить сборку» (`bot/publishing.py`)."""
    cur = current or {}

    def line(platform: str, name: str) -> str:
        b = cur.get(platform)
        if b is None:
            return f"{name}: ещё не выпущено"
        return f"{name}: <b>{h(b.version)}</b>" + (f" ({b.build})" if b.build else "")

    html = f"{e('versions')} <b>Версии</b>\n" + quote("Скачивай свежие сборки. Выбери платформу:")
    html += quote("\n".join([line("windows", "Windows"), line("ios", "iOS"), line("android", "Android")]), "Актуальные версии")
    notes = next((b.notes_for("ru") for b in (cur.get(p) for p in VERSION_PLATFORMS) if b and b.notes_for("ru")), "")
    if notes:
        html += quote(f"{e('new')} <b>Что нового:</b>\n{h(notes[:700])}")
    html += quote("iPhone: ставь IPA через ESign / Feather своей парой, дальше Sonar обновляется сам.")
    # Android: подсказка и кнопка — только когда сборка выпущена, иначе /downloads/release/Sonar.apk отдаёт 404
    has_android = cur.get("android") is not None
    if has_android:
        html += quote("Android: скачай APK и поставь, разреши установку из этого источника; дальше Sonar обновляется сам.")
    kb = [[Btn(name, icon, url=download_url(s, p)) for p, (name, icon) in BUILD_PLATFORMS.items()
           if p != "android" or has_android]]
    if owner:
        kb.append([Btn("Выпустить сборку", "download", "bld:list")])
    kb.append([back("profile")])
    return Screen(html=html, kb=kb)


# ---- выпуск сборок из бота (только владелец, bot/publishing.py) ----

BUILD_PLATFORMS = {"windows": ("Windows", "logo_windows"), "ios": ("iPhone", "logo_apple"), "android": ("Android", "logo_android")}


def builds_platforms(new: dict[str, int], error: str | None = None, fresh: list[str] | None = None) -> Screen:
    """Сборки с GitHub, шаг 1: платформа. `new` — сколько сборок CI ещё не выпущено у каждой; `fresh` — самые свежие
    невыпущенные (по одной на платформу) — для зелёной «Выпустить свежие везде»."""
    lines = []
    for p, (name, _) in BUILD_PLATFORMS.items():
        n = new.get(p, 0)
        lines.append(f"{name}: " + (f"{e('new')} не выпущено — {n}" if n else "всё выпущено или сборок нет"))
    body = "\n".join(lines)
    if error:
        body = f"{e('warning')} {h(error)}\n" + body
    kb = []
    if fresh:
        kb.append([Btn(f"Выпустить свежие везде ({len(fresh)})", "download", "bld:fresh:all", style="success")])
    kb += [[Btn(name, icon, f"bld:gh:{p}") for p, (name, icon) in BUILD_PLATFORMS.items()],
           [Btn("Обновить", "refresh", "bld:gh"), Btn("Назад", "back", "bld:list")]]
    return Screen(html=f"{e('versions')} <b>Сборки с GitHub</b>\n" + quote(body, "Выбери платформу"), kb=kb)


def builds_list(rows: list[dict], platform: str, error: str | None = None) -> Screen:
    """Сборки с GitHub, шаг 2: сборки одной платформы.
    rows: {tag, platform, version, state} — state: `release` (выпущена), `part` (людям / процентом), `revoked`, `new` (ещё нет на сайте)."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    lines = []
    for r in rows:
        mark = {"release": f"{e('ok')} на сайте", "part": f"{e('ok')} части людей", "revoked": f"{e('warning')} отозвана", "new": f"{e('new')} не выпущена"}[r["state"]]
        lines.append(f"<code>{h(r['tag'])}</code> · {mark}")
    body = "\n".join(lines) or "Сборок CI на GitHub не нашлось."
    if error:
        body = f"{e('warning')} {h(error)}\n" + body
    kb = []
    if rows and rows[0]["state"] == "new":
        kb.append([Btn(f"Выпустить свежую · {rows[0]['tag']}", "download", f"bld:fresh:{platform}", style="success")])
    for r in rows:
        tag = r["tag"]
        if r["state"] == "new":
            kb.append([Btn(f"Выпустить {tag}", "download", f"bld:pub:{tag}")])
        else:
            kb.append([Btn(f"Убрать с сайта {tag}", "cancel", f"bld:del:{tag}")])
    kb += [[Btn("Обновить список", "refresh", f"bld:gh:{platform}")], [Btn("Назад", "back", "bld:gh")]]
    return Screen(html=f"{e('versions')} <b>Сборки с GitHub · {h(name)}</b>\n"
                       + quote(body, "Последние сборки CI") +
                  quote("«Выпустить» скачивает сборку с GitHub на сервер и делает её релизом: приложения обновятся с сайта, "
                        "кнопки «Скачать» отдадут файл с try-sonar.ru. Описание берётся из заметок сборки. "
                        "«Убрать с сайта» удаляет сборку с сервера совсем — приложения её больше не видят, место освобождается."), kb=kb)


def builds_fresh_done(done: list, failed: list[tuple[str, str]]) -> Screen:
    """Итог «Выпустить свежую / свежие везде»: что вышло, что нет."""
    lines = [f"{e('ok')} {BUILD_PLATFORMS.get(b.platform, (b.platform, ''))[0]} <b>{h(b.version)}</b>"
             + (f" ({b.build})" if b.build else "") for b in done]
    lines += [f"{e('cancel')} <code>{h(tag)}</code> — {h(why)}" for tag, why in failed]
    head = f"{e('success')} <b>Выпущено</b>" if done and not failed else f"{e('warning')} <b>Выпуск</b>"
    return Screen(html=head + "\n" + quote("\n".join(lines) or "Выпускать нечего — всё свежее уже на сайте."),
                  kb=[[Btn("К сборкам", "back", "bld:list")]])


def build_publishing(tag: str) -> Screen:
    return Screen(html=f"{e('wait')} Скачиваю <code>{h(tag)}</code> с GitHub и выпускаю…")


CHANNEL_NOTE = {
    "release": "Приложения увидят обновление при следующей проверке, файл — на try-sonar.ru.",
    "beta": "Её видят тестеры беты и ты; всем — кнопкой «Выпустить всем».",
    "dev": "Видишь только ты.",
}


def build_published(b) -> Screen:
    size = f"{b.size / 1048576:.1f} МБ"
    name = BUILD_PLATFORMS.get(b.platform, (b.platform, ""))[0]
    kb = []
    if b.channel == "release":    # объявление — только по кнопке, само не уходит
        kb += [[Btn("Разослать людям", "sent", f"bld:cast:{b.id}")], [Btn("Пост в канал", "sent", "post:new")]]
    kb.append([Btn("К сборкам", "back", f"bld:list:{b.platform}")])
    return Screen(html=f"{e('success')} <b>Выпущено</b>\n" + quote(
        f"{name} <b>{h(b.version)}</b>" + (f" ({b.build})" if b.build else "") + f" · {size}\n"
        f"Канал: {BUILD_CHANNELS.get(b.channel, b.channel)}. {CHANNEL_NOTE.get(b.channel, '')}"), kb=kb)


def build_cast_confirm(b, people: int) -> Screen:
    """Подтверждение рассылки «вышла версия» всем, у кого привязан Telegram."""
    name = BUILD_PLATFORMS.get(b.platform, (b.platform, ""))[0]
    return Screen(html=f"{e('warning')} <b>Разослать о выходе?</b>\n" + quote(
        f"{name} <b>{h(b.version)}</b> — получателей: {people}. Так же, как галочка «разослать» в админке."),
        kb=[[Btn("Разослать", "success", f"bld:castok:{b.id}", style="success"), Btn("Отмена", None, f"bld:list:{b.platform}")]])


def build_cast_done(count: int | None) -> Screen:
    text = ("Такая же рассылка ушла пару минут назад — повторно не шлю." if count is None
            else f"Рассылка пошла. Получателей: {count}." if count else "Получателей нет: ни у кого не привязан Telegram.")
    return Screen(html=f"{e('success') if count else e('warning')} {text}", kb=[[Btn("К сборкам", "back", "bld:list")]])


def build_failed(text: str) -> Screen:
    return Screen(html=f"{e('cancel')} <b>Не выпустилось</b>\n" + quote(h(text)), kb=[[Btn("К сборкам", "back", "bld:list")]])


# ---- сборки по каналам и веткам (только владелец, bot/publishing.py; WEB_ACCOUNT Э9) ----

BRANCH_BUILDS_SHOWN = 8    # кнопок «выдать» в одном списке — Telegram держит до ~100 кнопок, но читать больше незачем


def _ver(b) -> str:
    return h(b.version) + (f" ({b.build})" if b.build else "")


def builds_home(latest: dict) -> Screen:
    """Главный экран сборок: платформа → последняя версия в каждом канале. `latest` — {платформа: {канал: Build | None}}."""
    lines = []
    for p, (name, _) in BUILD_PLATFORMS.items():
        if p not in latest:
            continue
        per = [f"{BUILD_CHANNELS[c]} {_ver(latest[p][c]) if latest[p].get(c) else '—'}" for c in BUILD_CHANNELS]
        lines.append(f"<b>{name}</b>: " + " · ".join(per))
    kb = [[Btn(name, icon, f"bld:list:{p}") for p, (name, icon) in BUILD_PLATFORMS.items() if p in latest],
          [Btn("Бета-тестеры", "key", "bld:tst")],
          [Btn("Сборки с GitHub", "download", "bld:gh")],
          [Btn("Назад", "back", "adm:menu")]]
    return Screen(html=f"{e('versions')} <b>Сборки</b>\n" + quote("\n".join(lines), "Последние в каналах")
                  + quote("CI кладёт сборки только в «Только мне». Проверил — «Выдать в бету», потом «Выпустить всем»."), kb=kb)


def builds_channels(platform: str, counts: dict[str, int], latest: dict) -> Screen:
    """Платформа → выбор канала. `counts` — сколько сборок в канале, `latest` — {канал: Build | None}."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    lines = [f"{BUILD_CHANNELS[c]}: " + (f"<b>{_ver(latest[c])}</b> · всего {counts.get(c, 0)}" if latest.get(c) else "пусто")
             for c in BUILD_CHANNELS]
    return Screen(html=f"{e('versions')} <b>Сборки · {h(name)}</b>\n" + quote("\n".join(lines), "Выбери канал"),
                  kb=[[Btn(label, None, f"bld:br:{platform}:{c}:0") for c, label in BUILD_CHANNELS.items()],
                      [Btn("Назад", "back", "bld:list")]])


def _build_line(b, also: list[str]) -> str:
    line = f"<code>{h(b.tag)}</code> · <b>{_ver(b)}</b>"
    if b.revoked:
        line += f" · {e('warning')} отозвана"
    if also:
        line += " · уже: " + ", ".join(BUILD_CHANNELS[c] for c in also)
    return line


def _build_buttons(b, channel: str, also: list[str]) -> list[list[Btn]]:
    if b.revoked:
        return []
    rows = []
    if channel == "dev" and "beta" not in also:
        rows.append([Btn(f"Выдать в бету · {b.version}", "download", f"bld:tobeta:{b.id}")])
    if channel in ("dev", "beta") and "release" not in also:
        rows.append([Btn(f"Выпустить всем · {b.version}", "download", f"bld:prom:{b.id}")])
    return rows


def builds_branch(platform: str, channel: str, branch: dict | None, others: int, fresh) -> Screen:
    """Одна ветка канала: сборки по Z (свежая сверху) с пометкой, где уже выпущены. `others` — сколько есть ещё веток,
    `fresh` — её последняя не отозванная сборка (для «Выпустить свежую»)."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    head = f"{e('versions')} <b>{h(name)} · {BUILD_CHANNELS[channel]}</b>\n"
    back_row = [Btn("Назад", "back", f"bld:list:{platform}")]
    if branch is None:
        return Screen(html=head + quote("В этом канале пока пусто." + (" Сборки CI сами попадают сюда." if channel == "dev" else "")),
                      kb=[back_row])
    from ..builds_view import branch_title
    shown = branch["builds"][:BRANCH_BUILDS_SHOWN]
    also = {b.tag: [c for c in branch["released_in"][b.tag] if c != channel] for b in shown}
    body = "\n".join(_build_line(b, also[b.tag]) for b in shown)
    kb: list[list[Btn]] = []
    if fresh is not None and channel in ("dev", "beta") and "release" not in branch["released_in"][fresh.tag]:
        kb.append([Btn(f"Выпустить свежую · {fresh.version}", "download", f"bld:prom:{fresh.id}", style="success")])
    for b in shown:
        kb += _build_buttons(b, channel, also[b.tag])
    if others:
        kb.append([Btn("Другие ветки", "versions", f"bld:brs:{platform}:{channel}")])
    kb.append(back_row)
    return Screen(html=head + quote(body, h(branch_title(branch))), kb=kb)


def builds_branches(platform: str, channel: str, branches: list[dict]) -> Screen:
    """Список веток канала: «1.1.x — 5 сборок», свежая сверху."""
    from ..builds_view import branch_title
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    kb = [[Btn(branch_title(br), None, f"bld:br:{platform}:{channel}:{i}")] for i, br in enumerate(branches)]
    kb.append([Btn("Назад", "back", f"bld:br:{platform}:{channel}:0")])
    return Screen(html=f"{e('versions')} <b>{h(name)} · {BUILD_CHANNELS[channel]}</b>\n" + quote("Выбери ветку версий."), kb=kb)


def beta_testers(logins: list[str], notice: str | None = None) -> Screen:
    """Бета-тестеры: список, «Убрать» у каждого. Добавить — командой `/beta логин`."""
    body = "\n".join(f"@{h(x)}" for x in logins) or "Бета пока никому не выдана."
    head = f"{e('key')} <b>Бета-тестеры</b>\n" + (f"{notice}\n" if notice else "")
    kb = [[Btn(f"Убрать @{x}", "cancel", f"bld:tstx:{x}")] for x in logins]
    kb.append([Btn("Назад", "back", "bld:list")])
    return Screen(html=head + quote(body, "Видят канал «Бета»")
                  + quote("Добавить: <code>/beta логин</code> — например <code>/beta lev</code>."), kb=kb)


# ---- управление версиями (только владелец, BOT.md §2.12) ----

def _audience(r: Release) -> str:
    if r.audience == "all":
        return "всем"
    names = ", ".join(target_label(t) for t in r.targets[:6]) + (" …" if len(r.targets) > 6 else "")
    return ("только: " if r.audience == "only" else "всем, кроме: ") + h(names)


def rel_admin(current: dict[str, Release | None], s: Settings, published: dict | None = None) -> Screen:
    """`current` — закреплённые релизы; `published` — {платформа: Build | None}, выпущенные на сайте (`builds`, канал
    «релиз»). Общую ссылку показываем, только если по ней есть сборка, иначе — «нет сборки» (ссылка дала бы 404)."""
    published = published or {}
    rows = []
    for key, name in PLATFORMS.items():
        r = current.get(key)
        if r:
            rest = f"{h(r.version)} · {_audience(r)}"
        elif published.get(key) is not None:
            rest = f"общая ссылка ({h(download_url(s, key))})"
        else:
            rest = "нет сборки"
        rows.append(f"<b>{name}</b>: {rest}")
    return Screen(
        html=f"{e('versions')} <b>Управление версиями</b>\n"
        + quote("\n".join(rows), "Сейчас у всех")
        + quote("Закрепи проверенную сборку ссылкой — её увидят в «Версии» и «Скачать». Можно показать только "
                "списку аккаунтов (тестерам) или скрыть от кого-то; алерт — сообщение всем, кому версия видна."),
        kb=[[Btn(f"+ {name}", icon, f"rel:new:{p}") for p, (name, icon) in BUILD_PLATFORMS.items()],
            [Btn(f"История {name}", icon, f"rel:list:{p}") for p, (name, icon) in BUILD_PLATFORMS.items()],
            [Btn("Пост в канал", "sent", "post:new")],
            [back("versions")]],
    )


def rel_ask_url(platform: str) -> Screen:
    return Screen(html=f"{e('versions')} <b>Новая версия · {PLATFORMS[platform]}</b>\n"
                  + quote("Пришли ссылку на сборку: прямую на файл (.exe / .ipa / .apk) или на страницу релиза GitHub."),
                  kb=[[Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_version(platform: str, guess: str | None) -> Screen:
    return Screen(html=f"{e('versions')} <b>Номер версии · {PLATFORMS[platform]}</b>\n"
                  + quote("Как подписать версию? Например <code>0.1.42</code> или <code>build 229</code>."
                          + (f"\nИз ссылки: <code>{h(guess)}</code> — нажми кнопку, чтобы взять его." if guess else "")),
                  kb=([[Btn(guess, "confirm", "rel:ver")]] if guess else []) + [[Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_notes() -> Screen:
    return Screen(html=f"{e('new')} <b>Что нового</b>\n" + quote("Коротко, что в этой версии (покажется в «Версии» и в алерте)."),
                  kb=[[Btn("Без описания", "noop", "rel:nonotes")], [Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_audience() -> Screen:
    return Screen(html=f"{e('users')} <b>Кому видна версия?</b>\n"
                  + quote("«Только списку» — тестерам, остальные видят прошлую проверенную. «Всем, кроме» — спрятать от кого-то."),
                  kb=[[Btn(AUDIENCES["all"], "users", "rel:aud:all")],
                      [Btn(AUDIENCES["only"], "profile", "rel:aud:only")],
                      [Btn(AUDIENCES["except"], "warning", "rel:aud:except")],
                      [Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_targets(audience: str) -> Screen:
    what = "кому показать" if audience == "only" else "от кого спрятать"
    return Screen(html=f"{e('users')} <b>Список аккаунтов</b>\n"
                  + quote(f"Пришли, {what}: <code>@username</code>, логин, <code>#номер</code> или Telegram id — "
                          "через пробел, запятую или с новой строки."),
                  kb=[[Btn("Отмена", "cancel", "rel:admin")]])


def rel_confirm(d: dict) -> Screen:
    aud = AUDIENCES[d["audience"]] + (": " + ", ".join(target_label(t) for t in d.get("targets", [])) if d.get("targets") else "")
    return Screen(
        html=f"{e('versions')} <b>Проверь</b>\n"
        + quote(f"Платформа: <b>{PLATFORMS[d['platform']]}</b>\nВерсия: <b>{h(d['version'])}</b>\n"
                f"Ссылка: {h(d['url'])}\nКому: {h(aud)}" + (f"\n\n{h(d['notes'])}" if d.get("notes") else "")),
        kb=[[Btn("Сохранить", "confirm", "rel:save:0"), Btn("Сохранить и разослать", "sent", "rel:save:1")],
            [Btn("Отмена", "cancel", "rel:admin")]],
    )


def rel_list(platform: str, items: list[Release]) -> Screen:
    if not items:
        body = quote("Закреплённых версий пока нет — у всех общая ссылка.")
    else:
        body = quote("\n".join(f"{'🟢' if r.active else '⚪️'} <b>{h(r.version)}</b> · {date_ru(r.created_at)} · {_audience(r)}"
                                for r in items))
    kb = [[Btn(f"{'' if r.active else '(снята) '}{r.version}", "versions", f"rel:item:{r.id}")] for r in items]
    kb.append([back("rel:admin")])
    return Screen(html=f"{e('versions')} <b>История · {PLATFORMS[platform]}</b>\n" + body, kb=kb)


def rel_item(r: Release, recipients: int) -> Screen:
    state = "закреплена" if r.active else "снята"
    alerted = f"\nАлерт: {date_ru(r.alerted_at)}" if r.alerted_at else ""
    return Screen(
        html=f"{e('versions')} <b>{r.platform_name} · {h(r.version)}</b>\n"
        + quote(f"Статус: {state}\nКому: {_audience(r)}\nПолучат алерт: <b>{recipients}</b>{alerted}\nСсылка: {h(r.url)}")
        + (quote(h(r.notes)) if r.notes else ""),
        kb=[[Btn("Разослать алерт", "sent", f"rel:alert:{r.id}")],
            [Btn("Снять" if r.active else "Вернуть", "revoke" if r.active else "refresh", f"rel:toggle:{r.id}")],
            [back(f"rel:list:{r.platform}")]],
    )


# ---- пост в канал (только владелец, BOT.md §2.6д) ----

def post_ask(channel: str) -> Screen:
    return Screen(html=f"{e('sent')} <b>Пост в {h(channel)}</b>\n"
                  + quote("Пришли пост — текст, фото или видео с подписью, как его увидит канал. "
                          "Форматирование сохранится. Кнопки добавим дальше."),
                  kb=[[Btn("Отмена", "cancel", "rel:admin")]])


def post_builder(d: Draft, channel: str, chat_url: str | None = None) -> Screen:
    """`chat_url` — ссылка на «Sonar Chat» (`SONAR_CHAT_URL`): нет её — в подвале поста нет ссылки на чат."""
    if d.buttons:
        lines = "\n".join(f"{i}. <b>{h(t)}</b> → {h(u)}" for i, (t, u) in enumerate(d.buttons, 1))
    else:
        lines = "Кнопок пока нет — пост уйдёт без них."
    footer = "включён" if d.footer else "выключен"
    presets = [Btn("Шаблон Sonar", "logo_sonar", "post:template")]
    return Screen(
        html=f"{e('sent')} <b>Кнопки поста</b>\n" + quote(lines, f"В ряд по {d.per_row}")
        + quote(f"Подвал со ссылками в тексте «бот · сайт · Sonar Chat · Баг или идея»: <b>{footer}</b>.\n"
                f"Канал: {h(channel)}. «Предпросмотр» пришлёт пост сюда — так он будет выглядеть."),
        kb=[[Btn("+ Своя кнопка", "success", "post:add")],
            [Btn("+ Windows", "logo_windows", "post:preset:windows"), Btn("+ iPhone", "logo_apple", "post:preset:ios"),
             Btn("+ Android", "logo_android", "post:preset:android")],
            presets,
            [Btn(f"В ряд: {d.per_row}", "refresh", "post:row"), Btn("Убрать последнюю", "revoke", "post:pop")],
            [Btn("Подвал: вкл" if d.footer else "Подвал: выкл", "info", "post:footer")],
            [Btn("Предпросмотр", "versions", "post:preview"), Btn("Опубликовать", "confirm", "post:ask")],
            [Btn("Отмена", "cancel", "rel:admin")]],
    )


def group_start(bot_username: str) -> Screen:
    """`/start` в группе: меню живёт в личке, в группе — только ответ и кнопка перехода."""
    return Screen(html="Я работаю в личных сообщениях",
                  kb=[[Btn("Открыть бота", "bot", url=f"https://t.me/{bot_username}?start=")]])


def post_ask_button_text() -> Screen:
    return Screen(html=f"{e('success')} <b>Текст кнопки</b>\n" + quote("Например: <code>Windows</code>, <code>как запустить…</code>"),
                  kb=[[Btn("Назад", "back", "post:back")]])


def post_ask_button_url(text: str) -> Screen:
    return Screen(html=f"{e('integration')} <b>Ссылка для «{h(text)}»</b>\n" + quote("Пришли ссылку https://…"),
                  kb=[[Btn("Назад", "back", "post:back")]])


def post_confirm(channel: str, buttons: int) -> Screen:
    return Screen(html=f"{e('warning')} <b>Опубликовать?</b>\n" + quote(f"Пост с {buttons} кнопк. уйдёт в {h(channel)} от имени бота."),
                  kb=[[Btn("Опубликовать", "confirm", "post:publish"), Btn("Назад", "back", "post:back")]])


def rel_alert(r: Release) -> Screen:
    """Само сообщение пользователю о новой версии."""
    return Screen(
        html=f"{e('new')} <b>Новая версия Sonar · {r.platform_name}</b>\n"
        + quote(f"<b>{h(r.version)}</b>" + (f"\n{h(r.notes)}" if r.notes else "")),
        kb=[[Btn("Скачать", "download", url=r.url)]],
    )


def logout_ask() -> Screen:
    return Screen(html=f"{e('logout')} <b>Выход</b>\n" + quote("Ты уверен, что хочешь выйти? Придётся авторизоваться заново."),
                  kb=[[Btn("Подтвердить", "confirm", "logout:yes")], [back("profile")]])


# ---- статистика и сервисы ----

def stats(period: str, st: dict) -> Screen:
    name, _ = PERIODS[period]
    per = lambda k: Btn(("• " if k == period else "") + PERIODS[k][0], None, f"stats:{k}")  # noqa: E731
    kb = [[per("day"), per("week"), per("month")], [per("half"), per("year")], [back("main")]]
    if not st["tracks"]:
        return Screen(banner="stats", kb=kb, html=f"{e('stats')} <b>Статистика · {name}</b>\n"
                      + quote(f"{e('info')} Пока нет прослушиваний за этот период — включи музыку в Sonar."))
    delta = "" if st["delta"] is None else f" · <b>{st['delta']:+d}%</b> к прошлому периоду"
    html = f"{e('stats')} <b>Статистика · {name}</b>\n" + quote(f"{e('time')} {st['minutes']} мин{delta}\n{e('track')} {st['tracks']} треков")
    if st["artists"]:
        html += quote("\n".join(f"{i}. {h(a)}" for i, a in enumerate(st["artists"], 1)), "Топ артистов")
    if st["top_tracks"]:
        html += quote("\n".join(f"{i}. {h(t)}" for i, t in enumerate(st["top_tracks"], 1)), "Топ треков")
    if st["day"] is not None:
        html += quote(f"{e('date')} Самый активный день: <b>{DAYS[st['day']]}</b>\n{e('time')} Самый активный час: <b>{st['hour']:02d}:00</b>")
    return Screen(banner="stats", html=html, kb=kb)


YM_HELP = ("1. Открой ссылку кнопкой ниже.\n2. Войди в Яндекс и нажми «Разрешить».\n"
           "3. Адрес станет вида music.yandex.ru/#access_token=…\n   Не успел — возьми его из истории (Ctrl+H).\n"
           "4. Токен — между access_token= и &amp;token_type.\n   Вставь в Sonar → Настройки → Сервисы.")
SC_HELP = ("1. Открой soundcloud.com и войди.\n2. OAuth-токен: F12 → Application → Cookies → oauth_token.\n"
           "3. client_id: F12 → Network → F5 → фильтр client_id → значение после client_id=.\n"
           "4. Вставь оба в Sonar → Настройки → Сервисы.")
YM_OAUTH = "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"


YT_HELP = ("1. В приложении: Сервисы → YouTube Music → «Войти через YouTube Music» — откроется окно входа в Google.\n"
           "2. Поиск и треки работают и без входа, вход нужен для лайков и плейлистов аккаунта.\n"
           "3. Окно не пустило? Cookie вручную: music.youtube.com → F12 → Сеть → любой запрос к youtubei → заголовок Cookie → "
           "вставь в приложении («Заменить cookie»).")
SP_HELP = ("1. На компьютере: Сервисы → Spotify → «Войти через Spotify» — окно входа откроется внутри Sonar.\n"
           "2. Вошёл на ПК — на iPhone Spotify подключится сам после входа в тот же аккаунт Sonar.\n"
           "3. Нужно вручную? open.spotify.com → F12 → Приложение → Файлы cookie → значение <code>sp_dc</code> → вставь в приложении.\n"
           "Spotify даёт медиатеку и ссылки; играет резервный сервис (Яндекс, SoundCloud, YouTube Music).")


def services(tab: str | None = None) -> Screen:
    tabs = [[Btn("Яндекс Музыка", "logo_yandex_music", "services:ym"), Btn("SoundCloud", "logo_soundcloud", "services:sc")],
            [Btn("YouTube Music", "logo_youtube", "services:yt"), Btn("Spotify", "logo_spotify", "services:sp")]]
    tail = "\n" + quote(f"{e('info')} Токены вставляй в приложении, не сюда — бот такие сообщения удаляет.")
    if tab == "ym":
        return Screen(banner="main", html=f"{e('logo_yandex_music')} <b>Яндекс Музыка</b>\n" + quote(YM_HELP)
                      + quote(f"{e('warning')} Никому не отправляй токен. В приложении есть вход в один клик — он делает то же самое сам.") + tail,
                      kb=[[Btn("Открыть ссылку Яндекса", "integration", url=YM_OAUTH)], *tabs, [back("services")]])
    if tab == "sc":
        return Screen(banner="main", html=f"{e('logo_soundcloud')} <b>SoundCloud</b> (с компьютера)\n" + quote(SC_HELP)
                      + quote(f"{e('warning')} Никому не отправляй oauth_token — это доступ к твоему аккаунту.") + tail,
                      kb=[*tabs, [back("services")]])
    if tab == "yt":
        return Screen(banner="main", html=f"{e('logo_youtube')} <b>YouTube Music</b>\n" + quote(YT_HELP)
                      + quote(f"{e('warning')} Никому не отправляй cookie — это доступ к твоему аккаунту Google.") + tail,
                      kb=[[Btn("Открыть YouTube Music", "web", url="https://music.youtube.com")], *tabs, [back("services")]])
    if tab == "sp":
        return Screen(banner="main", html=f"{e('logo_spotify')} <b>Spotify</b>\n" + quote(SP_HELP)
                      + quote(f"{e('warning')} Никому не отправляй sp_dc — это доступ к твоему аккаунту Spotify.") + tail,
                      kb=[[Btn("Открыть Spotify", "web", url="https://open.spotify.com")], *tabs, [back("services")]])
    return Screen(banner="main", html=f"{e('services')} <b>Сервисы</b>\n\nКак подключить музыку к Sonar. Выбери сервис:" + tail,
                  kb=[*tabs, [back("main")]])


# ---- баг / идея ----

def report_kind() -> Screen:
    return Screen(banner="main", html=f"<b>Баг или идея?</b> {e('bug')}",
                  kb=[[Btn("Баг", "bug", "report:bug"), Btn("Идея", "idea", "report:idea")], [back("main")]])


def report_platform(kind: str) -> Screen:
    title = "Где произошёл баг?" if kind == "bug" else "В какое приложение добавить?"
    return Screen(banner="main", html=f"<b>{title}</b>", kb=[
        [Btn("Windows", "logo_windows", f"report:{kind}:windows"), Btn("iOS", "logo_apple", f"report:{kind}:ios")],
        [Btn("Android", "logo_android", f"report:{kind}:android")],
        [back("report")],
    ])


def report_prompt(kind: str) -> Screen:
    html = "<b>Что случилось?</b>\nМожно приложить скриншот или видео." if kind == "bug" else "<b>Расскажи идею</b>\nМожно приложить картинку."
    return Screen(banner="main", html=html, kb=[[Btn("Отмена", "cancel", "cancel")]])


def ticket_opened(tid: str) -> Screen:
    return Screen(html=f"<b>Отправлено!</b> {e('success')}\n" + quote(f"Обращение {code('#' + tid)} создано. Пиши сюда — всё уйдёт в поддержку."),
                  kb=[[Btn("Закрыть обращение", "cancel", f"ticket:close:{tid}")]])


def ticket_closed(tid: str) -> str:
    return f"{e('closed')} Обращение {code('#' + tid)} закрыто.\n" + quote(f"Если вопрос не решён — открой новое: {e('bug')} Баг / Идея")


# ---- /status ----

STATE_TEXT = {OK: "Работает", PARTIAL: "С перебоями", DOWN: "Недоступен"}


def _st(i: Item | None, ms: bool = False, extra: str = "") -> str:
    if i is None:
        return f"{e('partial')} нет данных"
    icon = {OK: "ok", PARTIAL: "partial", DOWN: "down"}[i.state]
    parts = [STATE_TEXT[i.state]]
    if ms and i.ms is not None and i.state != DOWN:
        parts.append(f"{i.ms} мс" if i.ms else "&lt; 1 мс")
    if extra:
        parts.append(extra)
    return f"{e(icon)} " + " · ".join(parts)


def _mark(i: Item | None, why: bool = False) -> str:
    """why — владельцу: у ⚠️ / ❌ причина (HTTP-код, таймаут, медленно)."""
    if i is None:
        return f"{e('info')} нет данных"   # Яндекс: судим по отчётам устройств, их может не быть
    mark = e({OK: "ok", PARTIAL: "partial", DOWN: "down"}[i.state])
    if why and i.state != OK and i.note:
        return f"{mark} {i.note}"
    if i.state == PARTIAL and i.ms:
        return f"{mark} {i.ms / 1000:.1f} с"
    return mark


def _tree(lines: list[str]) -> str:
    return "\n".join(("└ " if n == len(lines) - 1 else "├ ") + x for n, x in enumerate(lines))


STATUS_PLATFORMS = [("soundcloud", "SoundCloud", "logo_soundcloud"), ("yandex", "Яндекс Музыка", "logo_yandex_music"),
                    ("youtube", "YouTube Music", "logo_youtube"), ("spotify", "Spotify", "logo_spotify"),
                    ("apple", "Apple Music", "logo_apple_music")]


def status(items: dict[str, Item], online: int, users: int, uptime: float | None, owner: bool,
           unset: set[str] = frozenset(), day: int | None = None) -> Screen:
    """unset — пункты, которые ещё ни разу не работали (сайт, туннель до запуска): «не настроен», шапку не портят."""
    items = {k: v for k, v in items.items() if k not in unset}
    g = items.get
    # Хранилище и подробности — только владельцу (решение 2026-11-25); остальным — «Основной» и платформы.
    infra_keys = ["main", "media", "proxy", "bot", "site", "storage"] if owner else ["main"]
    bad = [k for k in infra_keys if g(k) and g(k).state == DOWN and k not in ("site", "proxy")]
    partial = any(i.state != OK for k, i in items.items() if k in infra_keys + ["soundcloud", "yandex"])
    names = {"main": "Основной", "media": "Медиа", "proxy": "Прокси", "bot": "Бот", "site": "Сайт", "storage": "Хранилище"}
    icons = {"main": "server", "media": "track", "proxy": "proxy", "bot": "bot", "site": "web", "storage": "storage"}
    if bad:
        head = f"{e('status_down')} <b>Сбой: {', '.join(names[k] for k in bad)}</b>"
    elif partial:
        head = f"{e('status_partial')} <b>Некоторые сервисы работают с перебоями</b>"
    else:
        head = f"{e('status_ok')} <b>Все системы работают штатно</b>"
    infra = []
    for k in infra_keys:
        if k in unset:
            infra.append(f"{e(icons[k])} {names[k]}: {e('info')} не настроен")
            continue
        if k == "proxy" and not g(k):
            continue
        i = g(k)
        extra = i.note if (owner and i and i.note and (k == "storage" or i.state != OK)) else ""
        infra.append(f"{e(icons[k])} {names[k]}: {_st(g(k), ms=k == 'main' or (owner and k != 'storage'), extra=extra)}")
    up = "—" if uptime is None else f"{uptime:.2f}%"
    people = [f"{e('listening')} Слушают онлайн: <b>{online}</b>"]
    if day is not None:
        people.append(f"{e('profile')} Слушателей за 24 часа: <b>{day}</b>")
    people += [f"{e('users')} Пользователей: <b>{users}</b>", f"{e('time')} Аптайм: <b>{up}</b>"]
    # SoundCloud и Яндекс — с чем Sonar работает; остальные — видит ли их сервер (подключатся позже).
    platforms = [f"{e(icon_key)} {name}: {_mark(g(k), owner)}" for k, name, icon_key in STATUS_PLATFORMS
                 if k in ("soundcloud", "yandex") or g(k)]
    html = (f"{head}\n"
            + quote("\n".join(people))
            + quote(_tree(infra), "Инфраструктура:")
            + quote(_tree(platforms), "Музыкальные платформы:"))
    if owner:
        other = [f"{e('lyrics')} lrclib: {_mark(g('lrclib'), True)}", f"{e('lyrics')} Genius: {_mark(g('genius'), True)}"]
        other.append(f"{e('logo_telegram')} Telegram: {_mark(g('telegram'), True)}")
        html += quote(_tree(other), "Тексты и прочее:")
    return Screen(html=html, kb=[[Btn("Обновить", "refresh", "status")], [Btn("Страница статуса", "web", url="https://try-sonar.ru/status")]])


# ---- обновление сервера: скрытая /update, только владелец (sonar/updater.py) ----

def _update_lines(st: dict) -> list[str]:
    err, code_, site_ = st.get("errors", {}), st.get("code"), st.get("site")
    lines = []
    if err.get("code") or code_ is None:
        lines.append(f"{e('warning')} Сервер: GitHub не ответил — <code>{h(err.get('code', '?'))}</code>")
    elif code_["changed"]:
        lines.append(f"{e('new')} <b>Сервер</b> (бот, API, админка): <code>{h(_sha(code_['have']))}</code> → "
                     f"<code>{h(_sha(code_['remote']))}</code>")
        for c in code_["commits"]:
            sha, _, subject = c.partition(" ")
            lines.append(f"• <code>{h(sha)}</code> {h(subject)}")
        if code_["deps"]:
            lines.append("Поменяются зависимости — поставятся при старте.")
        lines.append("Перезапуск займёт секунд 20–40: бот и API на это время недоступны.")
    elif code_["new"]:
        lines.append(f"{e('ok')} Сервер: актуален <code>{h(_sha(code_['have']))}</code> "
                     "(в репо есть новое, но не в <code>server/</code>)")
    else:
        lines.append(f"{e('ok')} Сервер: актуален <code>{h(_sha(code_['have']))}</code>")
    if err.get("site") or site_ is None:
        lines.append(f"{e('warning')} Сайт: GitHub не ответил — <code>{h(err.get('site', '?'))}</code>")
    elif not site_["remote"]:
        lines.append(f"{e('info')} Сайт: в релизе <code>site-latest</code> нет архива")
    elif site_["new"]:
        lines.append(f"{e('new')} <b>Сайт</b>: есть новая сборка — обновится на лету, без перезапуска")
    else:
        lines.append(f"{e('ok')} Сайт: актуален")
    return lines


def _sha(sha: str) -> str:
    return (sha or "")[:8] or "—"


def update_menu(st: dict) -> Screen:
    code_, site_ = st.get("code") or {}, st.get("site") or {}
    new_code, new_site = bool(code_.get("changed")), bool(site_.get("new"))
    kb: list[list[Btn]] = []
    if new_code and new_site:
        kb.append([Btn("Обновить всё", "download", "upd:all")])
    row = ([Btn("Только сервер", "download", "upd:server")] if new_code else []) \
        + ([Btn("Только сайт", "web", "upd:site")] if new_site else [])
    if row:
        kb.append(row)
    kb += [[Btn("Проверить снова", "refresh", "upd:chk")], [Btn("Перезапуск", "logout", "upd:rst")],
           [Btn("Назад", "back", "adm:menu")]]
    return Screen(html=f"{e('refresh')} <b>Обновление сервера</b>\n" + quote("\n".join(_update_lines(st))), kb=kb)


def update_checking() -> Screen:
    return Screen(html=f"{e('wait')} Проверяю GitHub…")


def update_unavailable() -> Screen:
    return Screen(html=f"{e('info')} <b>Обновление недоступно</b>\n"
                       + quote("Сервер запущен не через <code>sync.py</code> — обновлять нечем. "
                               "На хостинге Velt он запускается именно так."))


def update_pending(what: str, st: dict) -> Screen:
    title = {"server": "Обновляю сервер", "all": "Обновляю сервер и сайт", "restart": "Перезапускаю сервер"}[what]
    lines = _update_lines(st) if what != "restart" else []
    lines.append("Бот и API остановятся секунд на 20–40, потом это сообщение изменится на итог.")
    return Screen(html=f"{e('wait')} <b>{title}</b>\n" + quote("\n".join(lines)))


def update_restart_menu() -> Screen:
    text = ("Бот и HTTP (API, админка, сайт) — части одного процесса, но перезапускаются порознь.\n"
            "Только бота: опрос Telegram заново, HTTP не прерывается.\n"
            "Только API: HTTP заново, бот не прерывается.\n"
            "Код и <code>.env</code> при этом не перечитываются — для них «Весь сервер» или обновление.")
    return Screen(html=f"{e('refresh')} <b>Что перезапустить</b>\n" + quote(text),
                  kb=[[Btn("Только бота", "refresh", "upd:rst_bot"), Btn("Только API", "refresh", "upd:rst_api")],
                      [Btn("Весь сервер", "logout", "upd:rst_all")], [Btn("Назад", "back", "upd:menu")]])


def update_part_pending(part: str) -> Screen:
    word = {"bot": "Перезапускаю бота", "api": "Перезапускаю API"}[part]
    note = "Секунду-две бот не ответит." if part == "bot" else "Админка и приложения не ответят секунд 5, бот работает."
    return Screen(html=f"{e('wait')} <b>{word}</b>\n" + quote(note))


def update_part_done(part: str, ok: bool) -> Screen:
    name = {"bot": "Бот", "api": "API"}[part]
    head = f"{e('ok')} <b>{name} перезапущен</b>" if ok else f"{e('cancel')} <b>{name} не перезапустился</b>"
    tail = "" if ok else "\n" + quote("Уже идёт другой перезапуск или часть не успела подняться — смотри журнал сервера.")
    return Screen(html=head + tail, kb=[[Btn("К обновлению", "refresh", "upd:menu")]])


def update_confirm_restart() -> Screen:
    return Screen(html=f"{e('refresh')} <b>Перезапустить сервер?</b>\n"
                       + quote("Код и сайт не обновляются — только перезапуск (подхватит правки <code>.env</code>). "
                               "Бот и API недоступны секунд 20–40."),
                  kb=[[Btn("Да, перезапустить", "confirm", "upd:rst_yes")], [Btn("Отмена", "cancel", "upd:menu")]])


def update_site_done(state: str) -> Screen:
    text = {"updated": f"{e('ok')} <b>Сайт обновлён</b> — перезапуск не понадобился",
            "same": f"{e('ok')} Сайт уже актуален",
            "none": f"{e('info')} В релизе <code>site-latest</code> нет архива сайта — ничего не менял",
            "failed": f"{e('cancel')} <b>Сайт не обновился</b> — остаётся прежний. Подробности в журнале сервера"}[state]
    return Screen(html=text, kb=[[Btn("К обновлению", "back", "upd:menu")]])


def update_done(r: dict) -> Screen:
    old, cur, target = _sha(r.get("old", "")), _sha(r.get("current", "")), _sha(r.get("target", ""))
    what = r.get("what")
    if what == "restart":
        head, tail = f"{e('ok')} <b>Сервер перезапущен</b>", f"<code>{cur}</code>"
    elif r.get("ok"):
        head, tail = f"{e('ok')} <b>Сервер обновлён</b>", f"<code>{old}</code> → <code>{cur}</code>"
    elif r.get("ok") is False:
        head = f"{e('cancel')} <b>Перезапущен, но версия не та</b>"
        tail = f"ждал <code>{target}</code>, стоит <code>{cur}</code> — смотри журнал <code>sync.py</code>"
    else:
        head = f"{e('info')} <b>Сервер перезапущен</b>"
        tail = f"<code>{cur}</code> (новую версию GitHub проверить не удалось)"
    return Screen(html=head + "\n" + quote(tail), kb=[[Btn("К обновлению", "refresh", "upd:menu")]])


# ---- /admin: команды владельца (скрытая, только владелец) ----

def admin_menu(admin_url: str = "", diag_url: str = "") -> Screen:
    kb = [[Btn("Открыть админку", "web", url=admin_url)]] if admin_url else []
    if diag_url:     # страница проверки связи — её же можно скинуть другу, у кого «ничего не открывается»
        kb.append([Btn("Диагностика", "stats", url=diag_url)])
    # В Telegram у кнопки в паре места на ~12 знаков с иконкой: рядом только короткие подписи, длинные — по одной в строку.
    kb += [[Btn("Блокировки", "cancel", "mod:list"), Btn("Как банить", "info", "adm:help")],
           [Btn("Выпустить сборку", "download", "bld:list")],
           [Btn("Пост в канал", "sent", "post:new")],
           [Btn("Сбросить пароль админки", "key", "adm:pw")],
           [Btn("Обновление", "refresh", "upd:chk"), Btn("Статус", "status_ok", "status")]]
    return Screen(html=f"{e('warning')} <b>Админ</b>\n"
                       + quote("Команды только для владельца. Обновление и перезапуск сервера — по частям, "
                               "сброс пароля — если забыл вход в админку."), kb=kb)


def admin_reset_confirm(login: str) -> Screen:
    return Screen(html=f"{e('key')} <b>Сбросить пароль админки?</b>\n"
                       + quote(f"Для <code>{h(login)}</code> появится новый случайный пароль, старый перестанет работать, "
                               "все сессии админки закроются. После входа сайт сразу попросит придумать свой."),
                  kb=[[Btn("Да, сбросить", "confirm", "adm:pw_yes")], [Btn("Отмена", "cancel", "adm:menu")]])


def admin_reset_done(login: str, password: str, url: str, minutes: int) -> Screen:
    link = f"\nВход: {h(url)}" if url else ""
    return Screen(html=f"{e('success')} <b>Новый пароль админки</b>\n"
                       + quote(f"Логин: <code>{h(login)}</code>\nПароль: <code>{h(password)}</code>{link}\n"
                               f"Сообщение удалится через {minutes} мин — сохрани пароль сейчас. "
                               "После входа придумай свой."))


# ---- блокировки (sonar/bans.py, sonar/bot/moderation.py) ----

def _when(until: int | None) -> str:
    from .. import bans
    from ..events import tz
    return bans.describe(until, tz())


def banned(b) -> Screen:
    """Заблокированному на любое сообщение или кнопку: срок и причина."""
    lines = [f"Срок: <b>{h(_when(b.until))}</b>"]
    if b.reason:
        lines.append(f"Причина: {h(b.reason)}")
    lines.append("Если это ошибка — напиши владельцу Sonar.")
    return Screen(html=f"{e('cancel')} <b>Учётная запись заблокирована</b>\n" + quote("\n".join(lines)))


def report_blocked(b) -> Screen:
    lines = [f"Срок: <b>{h(_when(b.until))}</b>"]
    if b.reason:
        lines.append(f"Причина: {h(b.reason)}")
    return Screen(html=f"{e('warning')} <b>Обращения отключены</b>\n"
                       + quote("Отправка багов и идей для тебя закрыта.\n" + "\n".join(lines)))


# ---- друзья (sonar/friends.py, API.md «Друзья») ----

def friend_request(username: str, display: str, request_id: str) -> Screen:
    """Новая заявка в друзья: принять или отклонить прямо здесь."""
    who = h(display or username)
    html = (f"{e('users')} <b>Заявка в друзья</b>\n"
            + quote(f"<b>{who}</b> (@{h(username)}) хочет добавить тебя в друзья. Друзья видят то, что ты открыл им в "
                    "приватности профиля, и могут кидать тебе треки."))
    return Screen(html=html, kb=[[Btn("Принять", "ok", f"fr:acc:{request_id}", style="success"),
                                  Btn("Отклонить", None, f"fr:dec:{request_id}")]])


def friend_accepted(username: str, display: str) -> Screen:
    return Screen(html=f"{e('users')} <b>{h(display or username)}</b> (@{h(username)}) теперь у тебя в друзьях.")


def friend_answered(accepted: bool, username: str | None) -> Screen:
    if accepted:
        return Screen(html=f"{e('ok')} Готово: @{h(username or '')} теперь у тебя в друзьях.")
    return Screen(html="Заявка отклонена. Этот человек сможет отправить новую не раньше чем через неделю.")


def friend_gone() -> Screen:
    return Screen(html="Этой заявки уже нет — её отозвали или ты уже ответил в приложении.")


# ---- личные сообщения (sonar/dm.py): пуш тому, у кого Sonar закрыт ----

def dm_message(username: str, display: str, msg: dict) -> Screen:
    """«Новое сообщение»: кто и начало текста (или что приложено); пожаловаться и заблокировать — прямо здесь."""
    text = (msg.get("text") or "").strip()
    atts = msg.get("attachments") or []
    if not text and atts:
        a = atts[0]
        text = {"track": "🎵 трек", "playlist": "плейлист", "room": "приглашение в комнату"}.get(a.get("kind"), "вложение")
        if a.get("title"):
            text += f": {a['title']}"
    preview = text if len(text) <= 300 else text[:300] + "…"
    html = (f"{e('users')} <b>{h(display or username)}</b> (@{h(username)}) пишет тебе в Sonar\n"
            + quote(h(preview) or "…"))
    return Screen(html=html, kb=[[Btn("Пожаловаться", None, f"dm:rep:{msg.get('id', '')}"),
                                  Btn("Заблокировать", None, f"dm:blk:{msg.get('id', '')}", style="danger")]])


def group_message(chat: str, msg: dict, mention: bool) -> Screen:
    """Групповой чат («Общий» / «Deep» / «Новости»), Sonar закрыт: упомянули (@ник) или включён `notify.group_chats`."""
    title = {"public": "Общий", "deep": "Deep", "news": "Новости"}.get(chat, chat)
    who = msg.get("author") or {}
    text = (msg.get("text") or "").strip()
    if not text and msg.get("attachments"):
        text = "🎵 " + (msg["attachments"][0].get("title") or "трек")
    preview = text if len(text) <= 300 else text[:300] + "…"
    head = "упомянул тебя в чате" if mention else "пишет в чате"
    return Screen(html=f"{e('users')} <b>{h(who.get('display_name') or who.get('username') or '')}</b>"
                       f" (@{h(who.get('username') or '')}) {head} «{h(title)}»\n" + quote(h(preview) or "…"))


def reaction(item: dict) -> Screen:
    """Реакция друга на «сейчас играет» (PACK_2 §12), когда Sonar у получателя закрыт: «@ник: 🔥 на „Название“»."""
    who, track = item.get("from") or {}, item.get("track") or {}
    title = track.get("title") or "трек"
    song = f"{title} — {track['artist']}" if track.get("artist") else title
    return Screen(html=f"{h(item.get('emoji') or '')} <b>{h(who.get('display_name') or who.get('username') or '')}</b>"
                       f" (@{h(who.get('username') or '')}) на «{h(song[:200])}»")


def dm_reported() -> Screen:
    return Screen(html=f"{e('ok')} Жалоба отправлена. Спасибо — посмотрим.")


def dm_blocked(username: str) -> Screen:
    return Screen(html=f"{e('ok')} Готово: @{h(username)} больше не сможет писать тебе и звать в друзья.")


def dm_report_card(reporter: str, author: str, text: str) -> str:
    return (f"⚠️ <b>Жалоба на сообщение</b>\nОт @{h(reporter)} на @{h(author)}\n"
            + quote(h(text[:1500]) or "(без текста)"))
