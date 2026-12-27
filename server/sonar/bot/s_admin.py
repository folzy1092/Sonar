"""Экраны бота: /status, /update, /admin (только владелец)."""
from __future__ import annotations

from ..status import DOWN, OK, PARTIAL, Item
from .emoji import e, h
from .s_base import Btn, Screen, quote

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
    unset = unset & {"site", "proxy"}  # обязательный API и сервисы не маскируем под ненастроенные
    items = {k: v for k, v in items.items() if k not in unset}
    g = items.get
    # Хранилище и подробности — только владельцу (решение 2026-11-25); остальным — «Основной» и платформы.
    infra_keys = ["main", "media", "proxy", "bot", "site", "storage"] if owner else ["main"]
    bad = [k for k in infra_keys if g(k) and g(k).state == DOWN and k not in ("site", "proxy")]
    partial = any(i.state != OK for k, i in items.items() if k in infra_keys + ["bot", "soundcloud", "yandex"])
    names = {"main": "Основной", "media": "Медиа", "proxy": "Прокси", "bot": "Бот", "site": "Сайт", "storage": "Хранилище"}
    icons = {"main": "server", "media": "track", "proxy": "proxy", "bot": "bot", "site": "web", "storage": "storage"}
    if bad:
        head = f"{e('status_down')} <b>Сбой: {', '.join(names[k] for k in bad)}</b>"
    elif partial:
        head = f"{e('status_partial')} <b>Некоторые сервисы работают с перебоями</b>"
    elif not g("main") or not g("bot"):
        head = f"{e('info')} <b>Нет данных о состоянии Sonar</b>"
    else:
        head = f"{e('status_ok')} <b>По проверке основной сервер и бот работают штатно</b>"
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
    if g("main") and g("main").state == OK and g("bot") and g("bot").state == OK and not (bad or partial):
        html += ("\nЕсли приложение не подключается, открой Google или другой сайт. Если сайт открывается, "
                 "попробуй другую сеть или VPN. Если VPN уже включен, проверь, не идет ли try-sonar.ru напрямую по правилу для .ru.")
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

def admin_menu(admin_url: str = "", diag_url: str = "", *, allow_reset: bool = True) -> Screen:
    kb = [[Btn("Открыть админку", "web", url=admin_url)]] if admin_url else []
    if diag_url:     # страница проверки связи — её же можно скинуть другу, у кого «ничего не открывается»
        kb.append([Btn("Диагностика", "stats", url=diag_url)])
    # В Telegram у кнопки в паре места на ~12 знаков с иконкой: рядом только короткие подписи, длинные — по одной в строку.
    kb += [[Btn("Блокировки", "cancel", "mod:list"), Btn("Как банить", "info", "adm:help")],
           [Btn("Выпустить сборку", "download", "bld:list")],
           [Btn("Пост в канал", "sent", "post:new")]]
    if allow_reset:
        kb.append([Btn("Розыгрыши", "users", "gv:list:0")])
        kb.append([Btn("Сбросить пароль админки", "key", "adm:pw")])
    kb.append([Btn("Обновление", "refresh", "upd:chk"), Btn("Статус", "status_ok", "status")])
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
