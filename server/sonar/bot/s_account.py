"""Экраны бота: вход и регистрация, меню и профиль, статистика, сервисы, баг / идея, блокировки, друзья, сообщения."""
from __future__ import annotations

from ..accounts import User
from ..config import Settings
from .emoji import e, h
from .s_base import DAYS, PERIODS, Btn, Screen, back, code, date_ru, notice, quote

# ---- без аккаунта, вход, регистрация ----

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


def link_approve(login: str, who: str, left_s: int, code_: str) -> Screen:
    """Вход нового устройства через бота (BOT.md §3): «Разрешить» видна сразу, с отсчётом «(3)» → «(1)»; пока left_s > 0,
    сервер отвергает нажатие (`h_link.link_button`). «Отклонить» активно всегда."""
    allow = f"Разрешить ({left_s})" if left_s > 0 else "Разрешить"
    kb = [[Btn(allow, "confirm", f"lk:a:{code_}")], [Btn("Отклонить", "cancel", f"lk:r:{code_}")]]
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
    # у отказа тоже заголовок: голый значок над цитатой выглядит как обломок (владелец, 2026-12-12)
    return Screen(html=(f"<b>Готово</b> {e('success')}\n" if ok else f"<b>Не вышло</b> {e('cancel')}\n") + quote(text))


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
        [Btn("Windows", "logo_windows", f"report:{kind}:windows"), Btn("macOS", "logo_apple", f"report:{kind}:macos")],
        [Btn("iOS", "logo_apple", f"report:{kind}:ios"), Btn("Android", "logo_android", f"report:{kind}:android")],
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
    """Групповой чат («Общий» / «Deep»), Sonar закрыт: упомянули (@ник) или включён `notify.group_chats`."""
    title = {"public": "Общий", "deep": "Deep"}.get(chat, chat)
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
