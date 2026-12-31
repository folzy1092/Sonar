"""Экраны бота: «Версии», управление версиями и пост в канал (только владелец, BOT.md §2.6д, §2.12)."""
from __future__ import annotations

import json

from ..builds import FILES as BUILD_FILES, Build, _parse_notes
from ..config import REPO_DIR, Settings
from ..posts import Draft
from ..releases import AUDIENCES, NOTES_MAX, Release, target_label
from .emoji import e, h
from .s_base import BUILD_PLATFORMS, PLATFORMS, Btn, Screen, back, date_ru, quote

def _latest_release() -> dict | None:
    try:
        items = json.loads((REPO_DIR / "updates" / "changelog.json").read_text(encoding="utf-8"))
        return items[0] if items else None
    except (OSError, ValueError):
        return None


# Здесь только ссылки на установщики. Пакеты обновления macOS в меню скачивания не попадают.
VERSION_PLATFORMS = ("windows", "macos", "android", "ios")
_VERSION_BUTTONS = {**BUILD_PLATFORMS, "macos": ("Mac", "logo_apple")}
_REL_ADMIN_BUTTONS = {p: _VERSION_BUTTONS[p] for p in VERSION_PLATFORMS}
VERSION_NOTES_SHOWN = 1000
ITEM_NOTES_SHOWN = 3300   # заметки в карточке версии: вместе с остальными строками должны влезть в 4096 знаков Telegram
URL_SHOWN = 300           # ссылка в карточке версии (в БД лежит целиком)
ALERT_NOTES_SHOWN = 3800  # то же в алерте (заголовок и версия до ~120 знаков)


def download_url(s: Settings, platform: str) -> str:
    """Общая ссылка «Скачать»: из настроек или файл выпущенной сборки на указанном сайте."""
    if platform == "macos":
        return f"{s.site_url.rstrip('/')}/downloads/release/Sonar.dmg"
    own = {"windows": s.download_url, "ios": s.download_url_ios, "android": s.download_url_android}.get(platform)
    return own or f"{s.site_url.rstrip('/')}/downloads/release/{BUILD_FILES[platform]}"


def versions(s: Settings, current: dict[str, Build | None] | None = None, owner: bool = False) -> Screen:
    """«Версии»: то, что владелец выпустил на сайте (`builds`, канал «релиз»). Ничего не выпущено — так и пишем, а не прочерк.
    `current` — {платформа: Build | None}. Владельцу — кнопка «Выпустить сборку» (`bot/publishing.py`)."""
    cur = current or {}

    def line(platform: str, name: str) -> str:
        b = cur.get(platform)
        if b is None:
            return f"{name}: ещё не выпущено"
        if platform == "windows":
            return f"{name}: <b>{h(b.display_version)}</b>"
        return f"{name}: <b>{h(b.version)}</b>" + (f" ({b.build})" if b.build else "")

    html = f"{e('versions')} <b>Версии</b>\n" + quote("Скачивай свежие сборки. Выбери платформу:")
    html += quote("\n".join([line("windows", "Windows"), line("macos", "Mac"), line("android", "Android"), line("ios", "iOS")]), "Актуальные версии")
    notes_limit = 750 if cur.get("macos") is not None else VERSION_NOTES_SHOWN
    for platform in VERSION_PLATFORMS:
        label = PLATFORMS[platform]
        b = cur.get(platform)
        if b and (notes := b.notes_for("ru")):
            html += quote(f"{e('new')} <b>Что нового · {label}:</b>\n{notes_html(notes, notes_limit)}")
    html += quote("iPhone: ставь IPA через ESign / Feather своей парой, дальше Sonar обновляется сам.")
    # Android: подсказка и кнопка — только когда сборка выпущена, иначе /downloads/release/Sonar.apk отдаёт 404
    has_android = cur.get("android") is not None
    if has_android:
        html += quote("Android: скачай APK и поставь, разреши установку из этого источника; дальше Sonar обновляется сам.")
    rows = (("windows", "macos"), ("android", "ios")) if cur.get("macos") is not None else (("windows", "ios", "android"),)
    kb = [[Btn(*_VERSION_BUTTONS[p], url=download_url(s, p)) for p in row
           if p not in ("android", "macos") or cur.get(p) is not None] for row in rows]
    if owner:
        kb.append([Btn("Выпустить сборку", "download", "bld:list")])
    kb.append([back("profile")])
    return Screen(html=html, kb=kb)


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
    for key in _REL_ADMIN_BUTTONS:
        name = PLATFORMS[key]
        r = current.get(key)
        if key == "macos":
            rest = (f"общая ссылка ({h(download_url(s, key))})" if published.get(key) is not None
                    else "нет публичной сборки с проверенным DMG")
        elif r:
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
                "списку аккаунтов (тестерам) или скрыть от кого-то; алерт — сообщение всем, кому версия видна. "
                "Mac: после выпуска проверенного DMG для всех шаблон использует постоянную ссылку сайта."),
        kb=[[Btn(f"+ {name}", icon, f"rel:new:{p}") for p, (name, icon) in _REL_ADMIN_BUTTONS.items()],
            [Btn(f"История {name}", icon, f"rel:list:{p}") for p, (name, icon) in _REL_ADMIN_BUTTONS.items()],
            [Btn("Пост в канал", "sent", "post:new")],
            [back("versions")]],
    )


def rel_ask_url(platform: str) -> Screen:
    return Screen(html=f"{e('versions')} <b>Новая версия · {PLATFORMS[platform]}</b>\n"
                  + quote("Пришли проверенную публичную HTTPS-ссылку на DMG для ручной установки на Mac."
                          if platform == "macos" else
                          "Пришли ссылку на сборку: прямую на файл (.exe / .ipa / .apk) или на страницу релиза GitHub."),
                  kb=[[Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_version(platform: str, guess: str | None) -> Screen:
    return Screen(html=f"{e('versions')} <b>Номер версии · {PLATFORMS[platform]}</b>\n"
                  + quote("Как подписать версию? Например <code>0.1.42</code> или <code>build 229</code>."
                          + (f"\nИз ссылки: <code>{h(guess)}</code> — нажми кнопку, чтобы взять его." if guess else "")),
                  kb=([[Btn(guess, "confirm", "rel:ver")]] if guess else []) + [[Btn("Отмена", "cancel", "rel:admin")]])


def rel_ask_notes() -> Screen:
    return Screen(html=f"{e('new')} <b>Что нового</b>\n"
                  + quote(f"Вставь текст поста целиком, до {NOTES_MAX} знаков (покажется в «Версии» и в алерте). "
                          "Разделы «Добавлено», «Изменено», «Исправлено» разберу сам, на следующем шаге покажу как."),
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


NOTE_TITLES = {"added": "Добавлено", "changed": "Изменено", "fixed": "Исправлено", "removed": "Удалено"}
NOTE_PREVIEW_ITEMS = 3   # пунктов раздела в подтверждении
NOTE_PREVIEW_CHARS = 70  # длина пункта в подтверждении


def _clip(text: str, n: int) -> str:
    return text if len(text) <= n else text[:n - 1].rstrip() + "…"


def notes_html(notes: str, limit: int) -> str:
    """Заметки версии для карточки и алерта: разделы жирным («Добавлено», «Изменено», «Исправлено», «Удалено» только если есть),
    пункты «•». Разбор — `builds._parse_notes` (один вызов). Пунктов нет совсем — сырой текст. Длиннее `limit` знаков — с «…»."""
    parts, _ = _parse_notes(notes)
    if not parts:
        return h(_clip(notes.strip(), limit))
    rows: list[tuple[str, str]] = []   # (видимый текст, html)
    for kind, title in NOTE_TITLES.items():
        if items := parts.get(kind):
            rows += [(title, f"<b>{title}</b>")] + [(i, f"• {h(i)}") for i in items]
    out, used = [], 0
    for text, html in rows:
        used += len(text) + 2
        if used > limit:
            out.append("…")
            break
        out.append(html)
    return "\n".join(out)


def notes_preview(notes: str) -> str:
    """Как бот разобрал пост: по непустому разделу — число пунктов и первые три (`builds._parse_notes`, тот же разбор, что
    у ответов обновлений). Заголовков разделов в тексте нет: тематические блоки всё равно идут в «Изменено», так и пишем."""
    parts, titled = _parse_notes(notes)
    if not parts:
        return "Разбор: пунктов не нашёл, текст уйдёт как есть."
    lines = ["Разбор:" if titled else "Разделов нет, пункты пойдут в «Изменено»:"]
    for kind, title in NOTE_TITLES.items():
        items = parts.get(kind)
        if not items:
            continue
        lines.append(f"<b>{title}</b>: {len(items)}")
        lines += [f"• {h(_clip(i, NOTE_PREVIEW_CHARS))}" for i in items[:NOTE_PREVIEW_ITEMS]]
        if len(items) > NOTE_PREVIEW_ITEMS:
            lines.append(f"и ещё {len(items) - NOTE_PREVIEW_ITEMS}")
    return "\n".join(lines)


def rel_confirm(d: dict) -> Screen:
    aud = AUDIENCES[d["audience"]] + (": " + ", ".join(target_label(t) for t in d.get("targets", [])) if d.get("targets") else "")
    notes = d.get("notes") or ""
    return Screen(
        html=f"{e('versions')} <b>Проверь</b>\n"
        + quote(f"Платформа: <b>{PLATFORMS[d['platform']]}</b>\nВерсия: <b>{h(d['version'])}</b>\n"
                f"Ссылка: {h(d['url'])}\nКому: {h(aud)}")
        + (quote(f"{e('new')} <b>Что нового</b> ({len(notes)} из {NOTES_MAX} знаков)\n{notes_preview(notes)}") if notes else ""),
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
        + quote(f"Статус: {state}\nКому: {_audience(r)}\nПолучат алерт: <b>{recipients}</b>{alerted}\nСсылка: {h(_clip(r.url, URL_SHOWN))}")
        + (quote(notes_html(r.notes, ITEM_NOTES_SHOWN)) if r.notes else ""),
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


def post_builder(d: Draft, channel: str, chat_url: str | None = None, *, feedback: str | None = None) -> Screen:
    """`chat_url` — ссылка на «Sonar Chat» (`SONAR_CHAT_URL`): нет её — в подвале поста нет ссылки на чат."""
    if d.buttons:
        lines = "\n".join(f"{i}. <b>{h(t)}</b> → {h(u)}" for i, (t, u) in enumerate(d.buttons, 1))
    else:
        lines = "Кнопок пока нет — пост уйдёт без них."
    footer = "включён" if d.footer else "выключен"
    presets = [Btn("Шаблон Sonar", "logo_sonar", "post:template")]
    return Screen(
        html=f"{e('sent')} <b>Кнопки поста</b>\n" + (quote(h(feedback), "Результат") if feedback else "")
        + quote(lines, f"В ряд по {d.per_row}")
        + quote(f"Подвал со ссылками в тексте «бот · сайт · Sonar Chat · Баг или идея»: <b>{footer}</b>.\n"
                f"Канал: {h(channel)}. «Предпросмотр» пришлёт пост сюда — так он будет выглядеть."),
        kb=[[Btn("+ Своя кнопка", "success", "post:add")],
            [Btn("+ Windows", "logo_windows", "post:preset:windows"), Btn("+ Mac", "logo_apple", "post:preset:macos")],
            [Btn("+ Android", "logo_android", "post:preset:android"), Btn("+ iPhone", "logo_apple", "post:preset:ios")],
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
        + quote(f"<b>{h(r.version)}</b>" + (f"\n{notes_html(r.notes, ALERT_NOTES_SHOWN)}" if r.notes else "")),
        kb=[[Btn("Скачать", "download", url=r.url)]],
    )
