"""Экраны бота: выпуск сборок из бота (только владелец, bot/publishing.py; WEB_ACCOUNT Э9)."""
from __future__ import annotations

from ..builds import windows_display_parts
from ..builds_view import CHANNEL_LABELS as BUILD_CHANNELS   # одна копия подписей каналов с админкой
from .emoji import e, h
from .s_base import BUILD_PLATFORMS, Btn, Screen, quote

# ---- выпуск сборок из бота (только владелец, bot/publishing.py) ----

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


def _tag_label(tag: str) -> str:
    if tag.startswith("windows-v"):
        version, number = windows_display_parts(tag.removeprefix("windows-v"))
        if number is not None:
            return f"{version} ({number})"
    return tag


def builds_list(rows: list[dict], platform: str, error: str | None = None) -> Screen:
    """Сборки с GitHub, шаг 2: сборки одной платформы.
    rows: {tag, platform, version, state} — state: `release` (выпущена), `part` (людям / процентом), `revoked`, `new` (ещё нет на сайте)."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    lines = []
    for r in rows:
        mark = {"release": f"{e('ok')} на сайте", "part": f"{e('ok')} части людей", "revoked": f"{e('warning')} отозвана", "new": f"{e('new')} не выпущена"}[r["state"]]
        lines.append(f"<code>{h(_tag_label(r['tag']))}</code> · {mark}")
    body = "\n".join(lines) or "Сборок CI на GitHub не нашлось."
    if error:
        body = f"{e('warning')} {h(error)}\n" + body
    kb = []
    if rows and rows[0]["state"] == "new":
        kb.append([Btn(f"Выпустить свежую · {_tag_label(rows[0]['tag'])}", "download", f"bld:fresh:{platform}", style="success")])
    for r in rows:
        tag = r["tag"]
        if r["state"] == "new":
            kb.append([Btn(f"Выпустить {_tag_label(tag)}", "download", f"bld:pub:{tag}")])
        else:
            kb.append([Btn(f"Убрать с сайта {_tag_label(tag)}", "cancel", f"bld:del:{tag}")])
    kb += [[Btn("Обновить список", "refresh", f"bld:gh:{platform}")], [Btn("Назад", "back", "bld:gh")]]
    return Screen(html=f"{e('versions')} <b>Сборки с GitHub · {h(name)}</b>\n"
                       + quote(body, "Последние сборки CI") +
                  quote("«Выпустить» скачивает сборку с GitHub на сервер и делает её релизом: приложения обновятся с сайта, "
                        "кнопки «Скачать» отдадут файл с try-sonar.ru. Описание берётся из заметок сборки. "
                        "«Убрать с сайта» удаляет сборку с сервера совсем — приложения её больше не видят, место освобождается."), kb=kb)


def builds_fresh_done(done: list, failed: list[tuple[str, str]]) -> Screen:
    """Итог «Выпустить свежую / свежие везде»: что вышло, что нет."""
    lines = [f"{e('ok')} {BUILD_PLATFORMS.get(b.platform, (b.platform, ''))[0]} <b>{_ver(b)}</b>" for b in done]
    lines += [f"{e('cancel')} <code>{h(_tag_label(tag))}</code> — {h(why)}" for tag, why in failed]
    head = f"{e('success')} <b>Выпущено</b>" if done and not failed else f"{e('warning')} <b>Выпуск</b>"
    return Screen(html=head + "\n" + quote("\n".join(lines) or "Выпускать нечего — всё свежее уже на сайте."),
                  kb=[[Btn("К сборкам", "back", "bld:list")]])


def build_publishing(tag: str) -> Screen:
    return Screen(html=f"{e('wait')} Скачиваю <code>{h(_tag_label(tag))}</code> с GitHub и выпускаю…")


CHANNEL_NOTE = {
    "release": "Приложения увидят обновление при следующей проверке, файл — на try-sonar.ru.",
    "beta": "Её видят тестеры беты и ты; всем — кнопкой «Выпустить всем».",
    "dev": "Видишь только ты.",
}


def _only_part(b) -> bool:
    """Сборка в релизе, но не для всех: подписчики Deep, люди или процент."""
    return b.channel == "release" and bool(b.deep or b.audience or b.rollout is not None)


def build_published(b) -> Screen:
    size = f"{b.size / 1048576:.1f} МБ"
    name = BUILD_PLATFORMS.get(b.platform, (b.platform, ""))[0]
    kb = []
    channel = BUILD_CHANNELS.get(b.channel, b.channel)
    note = CHANNEL_NOTE.get(b.channel, "")
    if b.channel == "release":    # объявление — только по кнопке, само не уходит
        if b.deep and not b.audience and b.rollout is None:
            channel += " · только Deep"
            note = "Её видят подписчики Deep; всем — кнопкой «Открыть всем» в карточке сборки."
            kb.append([Btn("Разослать Deep", "sent", f"bld:castd:{b.id}")])
            kb.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:open:{b.id}")])
        elif _only_part(b):
            note = "Её видит только часть людей; всем — кнопкой «Открыть всем» в карточке сборки."
            kb.append([Btn("Разослать людям", "sent", f"bld:cast:{b.id}")])
            kb.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:open:{b.id}")])
        else:
            kb += [[Btn("Разослать всем", "sent", f"bld:cast:{b.id}")], [Btn("Разослать только Deep", "sent", f"bld:castd:{b.id}")]]
        kb.append([Btn("Пост в канал", "sent", "post:new")])
    kb.append([Btn("К сборкам", "back", f"bld:list:{b.platform}")])
    return Screen(html=f"{e('success')} <b>Выпущено</b>\n" + quote(
        f"{name} <b>{_ver(b)}</b> · {size}\n"
        f"Канал: {channel}. {note}"), kb=kb)


CAST_WHO = {"all": "всем", "deep": "подписчикам Deep", "people": "людям сборки"}


def build_cast_confirm(b, people: int, who: str = "all") -> Screen:
    """Подтверждение рассылки «вышла версия»: `who` — `all` / `deep` / `people`. Получатели — у кого привязан Telegram.
    Рассылка только Deep уходит по своей кнопке (`bld:castdok`), остальные — `bld:castok`."""
    name = BUILD_PLATFORMS.get(b.platform, (b.platform, ""))[0]
    ok = f"bld:castdok:{b.id}" if who == "deep" else f"bld:castok:{b.id}"
    return Screen(html=f"{e('warning')} <b>Разослать о выходе?</b>\n" + quote(
        f"{name} <b>{_ver(b)}</b> — кому: {CAST_WHO.get(who, who)}, получателей: {people}. "
        "Так же, как галочка «разослать» в админке."),
        kb=[[Btn("Разослать", "success", ok, style="success"), Btn("Отмена", None, f"bld:list:{b.platform}")]])


def build_cast_done(count: int | None) -> Screen:
    text = ("Такая же рассылка ушла пару минут назад — повторно не шлю." if count is None
            else f"Рассылка пошла. Получателей: {count}." if count else "Получателей нет: ни у кого не привязан Telegram.")
    return Screen(html=f"{e('success') if count else e('warning')} {text}", kb=[[Btn("К сборкам", "back", "bld:list")]])


def build_failed(text: str) -> Screen:
    return Screen(html=f"{e('cancel')} <b>Не выпустилось</b>\n" + quote(h(text)), kb=[[Btn("К сборкам", "back", "bld:list")]])


# ---- сборки по каналам и веткам (только владелец, bot/publishing.py; WEB_ACCOUNT Э9) ----

BRANCH_BUILDS_SHOWN = 8    # кнопок «выдать» в одном списке — Telegram держит до ~100 кнопок, но читать больше незачем


def _action_version(b) -> str:
    return b.display_label if b.platform == "windows" else b.display_version


def _ver(b) -> str:
    return h(b.display_label)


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
                  + quote("CI кладёт сборки только в «Только мне» (приложения 1.2.0+ берут их прямо с GitHub). Проверил — «Выдать в бету», потом «Выпустить всем»."), kb=kb)


def builds_channels(platform: str, counts: dict[str, int], latest: dict) -> Screen:
    """Платформа → выбор канала. `counts` — сколько сборок в канале, `latest` — {канал: Build | None}."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    lines = [f"{BUILD_CHANNELS[c]}: " + (f"<b>{_ver(latest[c])}</b> · всего {counts.get(c, 0)}" if latest.get(c) else "пусто")
             for c in BUILD_CHANNELS]
    return Screen(html=f"{e('versions')} <b>Сборки · {h(name)}</b>\n" + quote("\n".join(lines), "Выбери канал"),
                  kb=[[Btn(label, None, f"bld:br:{platform}:{c}:0") for c, label in BUILD_CHANNELS.items()],
                      [Btn("Назад", "back", "bld:list")]])


def _build_line(b, also: list[str], paused: bool = False) -> str:
    line = f"<b>{_ver(b)}</b>"
    if _tag_label(b.tag) == b.tag:
        line = f"<code>{h(b.tag)}</code> · {line}"
    if paused:
        line += f" · {e('warning')} на паузе"
    if b.revoked:
        line += f" · {e('warning')} отозвана"
    elif b.channel == "release" and _only_part(b):
        line += " · Deep" if b.deep and not b.audience and b.rollout is None else " · часть людей"
    if also:
        line += " · уже: " + ", ".join(BUILD_CHANNELS[c] for c in also)
    return line


def _build_buttons(b, channel: str, also: list[str]) -> list[list[Btn]]:
    if b.revoked:
        return []
    rows = []
    if channel == "dev" and "beta" not in also:
        rows.append([Btn(f"Выдать в бету · {_action_version(b)}", "download", f"bld:tobeta:{b.id}")])
    if channel in ("dev", "beta") and "release" not in also:
        rows.append([Btn(f"Выпустить всем · {_action_version(b)}", "download", f"bld:prom:{b.id}")])
        rows.append([Btn(f"Выпустить Deep · {_action_version(b)}", "download", f"bld:deep:{b.id}")])
    if channel == "release" and _only_part(b):
        rows.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:open:{b.id}")])
    return rows


def builds_branch(platform: str, channel: str, branch: dict | None, others: int, fresh, paused: frozenset[int] = frozenset()) -> Screen:
    """Одна ветка канала: сборки по Z (свежая сверху) с пометкой, где уже выпущены. `others` — сколько есть ещё веток,
    `fresh` — её последняя не отозванная сборка (для «Выпустить свежую»), `paused` — id сборок на паузе."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    head = f"{e('versions')} <b>{h(name)} · {BUILD_CHANNELS[channel]}</b>\n"
    back_row = [Btn("Назад", "back", f"bld:list:{platform}")]
    if branch is None:
        return Screen(html=head + quote("В этом канале пока пусто." + (" Сборки CI сами попадают сюда." if channel == "dev" else "")),
                      kb=[back_row])
    from ..builds_view import branch_title
    shown = branch["builds"][:BRANCH_BUILDS_SHOWN]
    also = {b.tag: [c for c in branch["released_in"][b.tag] if c != channel] for b in shown}
    body = "\n".join(_build_line(b, also[b.tag], b.id in paused) for b in shown)
    kb: list[list[Btn]] = []
    if fresh is not None and channel in ("dev", "beta") and "release" not in branch["released_in"][fresh.tag]:
        kb.append([Btn(f"Выпустить свежую · {_action_version(fresh)}", "download", f"bld:prom:{fresh.id}", style="success")])
        kb.append([Btn(f"Выпустить Deep · {_action_version(fresh)}", "download", f"bld:deep:{fresh.id}")])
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
