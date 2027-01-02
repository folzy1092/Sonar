"""Экраны бота: выпуск сборок из бота (только владелец, bot/publishing.py; WEB_ACCOUNT Э9)."""
from __future__ import annotations

from ..builds import windows_display_parts
from ..builds_view import CHANNEL_LABELS as BUILD_CHANNELS   # одна копия подписей каналов с админкой
from .emoji import e, h
from .s_base import BUILD_PLATFORMS, Btn, Screen, quote

# ---- выпуск сборок из бота (только владелец, bot/publishing.py) ----

def _tag_label(tag: str) -> str:
    if tag.startswith(("windows-v", "macos-v")):
        version, number = windows_display_parts(tag.partition("-v")[2])
        if number is not None:
            return f"{version} ({number})"
    return tag


CHANNEL_NOTE = {
    "release": "Приложения увидят обновление при следующей проверке, файл — на try-sonar.ru.",
    "beta": "Закрытая бета: только назначенные тестеры. Для подписчиков нужна отдельная проверка.",
    "dev": "Видишь только ты.",
}


def personal_build(b, beta, public, *, beta_paused: bool) -> Screen:
    platform, _ = BUILD_PLATFORMS[b.platform]
    kb = []
    if public and not (public.revoked or public.removed):
        status = "Сборка уже в канале «Для всех»."
    elif public:
        status = "Сборка ранее была в канале «Для всех»."
    elif beta is None:
        status = "Сборка доступна тебе в канале «Только мне»."
        kb.append([Btn("Выдать бета-тестерам", "versions", f"bld:b2:{b.tag}")])
    elif beta.revoked or beta.removed or beta_paused:
        status = "Сборка сейчас недоступна в закрытой бете."
    else:
        status = "Сборка уже выдана бета-тестерам."
        kb.append([Btn("Выпустить всем", "download", f"bld:r2:{b.tag}")])
    kb += [[Btn("К бете", "versions", f"bld:br:{b.platform}:beta:0")],
           [Btn("Входящие", "back", f"bld:in:{b.platform}:1")]]
    return Screen(html=f"{e('ok')} <b>{platform} · Только мне</b>\n" + quote(f"<b>{_ver(b)}</b> · <code>{h(b.tag)}</code>\n{status}"), kb=kb)


def build_release_confirm(b, token: str) -> Screen:
    platform, _ = BUILD_PLATFORMS[b.platform]
    return Screen(html=f"{e('warning')} <b>Выпустить всем?</b>\n" + quote(
        f"{platform} <b>{_ver(b)}</b> · <code>{h(b.tag)}</code>\n"
        "После подтверждения сборка появится на сайте и в обновлениях для всех."),
        kb=[[Btn("Выпустить всем", "success", f"bld:publish2:{token}", style="success")],
            [Btn("Отмена", "back", f"bld:br:{b.platform}:beta:0")]])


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
            kb.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:o2:{b.tag}")])
        elif _only_part(b):
            note = "Её видит только часть людей; всем — кнопкой «Открыть всем» в карточке сборки."
            kb.append([Btn("Разослать людям", "sent", f"bld:cast:{b.id}")])
            kb.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:o2:{b.tag}")])
        else:
            kb += [[Btn("Разослать всем", "sent", f"bld:cast:{b.id}")], [Btn("Разослать только Deep", "sent", f"bld:castd:{b.id}")]]
        kb.append([Btn("Пост в канал", "sent", "post:new")])
    if b.channel == "beta":
        kb += [[Btn("Выпустить всем", "download", f"bld:r2:{b.tag}")],
               [Btn("К закрытой бете", "versions", f"bld:br:{b.platform}:beta:0")]]
    kb.append([Btn("К сборкам", "back", f"bld:list:{b.platform}")])
    title = "Выдано тестерам" if b.channel == "beta" else "Выпущено"
    return Screen(html=f"{e('success')} <b>{title}</b>\n" + quote(
        f"{name} <b>{_ver(b)}</b> · {size}\n"
        f"Канал: {channel}. {note}"), kb=kb)


CAST_WHO = {"all": "всем", "deep": "подписчикам Deep", "people": "людям сборки"}


def build_cast_confirm(b, people: int, who: str, token: str) -> Screen:
    """Подтверждение рассылки «вышла версия»: `who` — `all` / `deep` / `people`. Получатели — у кого привязан Telegram.
    Любой вариант подтверждается отдельной одноразовой кнопкой, привязанной к полному снимку получателей."""
    name = BUILD_PLATFORMS.get(b.platform, (b.platform, ""))[0]
    ok = f"bld:send2:{token}"
    return Screen(html=f"{e('warning')} <b>Разослать о выходе?</b>\n" + quote(
        f"{name} <b>{_ver(b)}</b> · <code>{h(b.tag)}</code> — кому: {CAST_WHO.get(who, who)}, получателей: {people}. "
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
    return b.display_label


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
          [Btn("Выпустить четыре сборки", "download", "bld:releaseall")],
          [Btn("Бета-тестеры", "key", "bld:tst")],
          [Btn("Назад", "back", "adm:menu")]]
    return Screen(html=f"{e('versions')} <b>Сборки</b>\n" + quote("\n".join(lines), "Последние в каналах")
                  + quote("Открой общий выпуск, чтобы проверить четыре подписанные сборки из GitHub и выпустить их всем. Бета-тестеров можно назначить отдельно."), kb=kb)


def bulk_release_confirm(rows, token: str) -> Screen:
    lines = [f"<b>{h(BUILD_PLATFORMS[b.platform][0])}</b>: {h(b.display_label)}" for b in rows]
    return Screen(html=f"{e('warning')} <b>Выпустить сборки всем?</b>\n" + quote("\n".join(lines))
                  + quote("Один выпуск для Windows, iPhone, Android и macOS. После подтверждения они появятся в канале «Для всех». "
                          "Рассылка запускается отдельно."),
                  kb=[[Btn("Выпустить всем", "success", f"bld:publishall:{token}", style="success")],
                      [Btn("Отмена", "back", "bld:list")]])


def bulk_release_result(results) -> Screen:
    lines = [f"<b>{h(BUILD_PLATFORMS[b.platform][0])}</b> {h(b.display_label)}: {h(status)}"
             for b, status in results]
    return Screen(html=f"{e('versions')} <b>Результат выпуска</b>\n" + quote("\n".join(lines)),
                  kb=[[Btn("К сборкам", "back", "bld:list")]])


def builds_channels(platform: str, counts: dict[str, int], latest: dict) -> Screen:
    """Платформа → выбор канала. `counts` — сколько сборок в канале, `latest` — {канал: Build | None}."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    lines = [f"{BUILD_CHANNELS[c]}: " + (f"<b>{_ver(latest[c])}</b> · всего {counts.get(c, 0)}" if latest.get(c) else "ещё не выбрана · входящие GitHub" if c == "dev" else "пусто")
             for c in BUILD_CHANNELS]
    return Screen(html=f"{e('versions')} <b>Сборки · {h(name)}</b>\n" + quote("\n".join(lines), "Выбери канал"),
                  kb=[[Btn(label, None, f"bld:in:{platform}:1" if c == "dev" else f"bld:br:{platform}:{c}:0") for c, label in BUILD_CHANNELS.items()],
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


def _build_buttons(b, channel: str, also: list[str], reviewed: bool = False) -> list[list[Btn]]:
    if b.revoked:
        return []
    rows = []
    if channel == "dev" and "beta" not in also:
        rows.append([Btn(f"Выдать тестерам · {_action_version(b)}", "download", f"bld:b2:{b.tag}")])
    if channel == "beta" and "release" not in also and not reviewed:
        rows.append([Btn(f"Одобрить для подписчиков · {_action_version(b)}", "versions", f"bld:review:{b.tag}")])
    if channel == "beta" and "release" not in also:
        rows.append([Btn(f"Выпустить всем · {_action_version(b)}", "download", f"bld:r2:{b.tag}")])
    if channel == "release" and _only_part(b):
        rows.append([Btn(f"Открыть всем · {_action_version(b)}", "download", f"bld:o2:{b.tag}")])
    return rows


def builds_branch(platform: str, channel: str, branch: dict | None, others: int, fresh, paused: frozenset[int] = frozenset(),
                  chosen_id: int | None = None, reviewed_ids: frozenset[int] = frozenset()) -> Screen:
    """Одна ветка канала: сборки по Z (свежая сверху) с пометкой, где уже выпущены. `others` — сколько есть ещё веток,
    `fresh` — её последняя не отозванная сборка (для «Выпустить свежую»), `paused` — id сборок на паузе."""
    name, _ = BUILD_PLATFORMS.get(platform, (platform, ""))
    head = f"{e('versions')} <b>{h(name)} · {BUILD_CHANNELS[channel]}</b>\n"
    back_row = [Btn("Назад", "back", f"bld:list:{platform}")]
    if branch is None:
        return Screen(html=head + quote("В этом канале пока пусто." + (" Выбери сборку во входящих." if channel == "dev" else "")),
                      kb=([[Btn("Выбрать для тестеров", "versions", f"bld:br:{platform}:dev:0")]] if channel == "beta" else []) + [back_row])
    from ..builds_view import branch_title
    shown = branch["builds"][:BRANCH_BUILDS_SHOWN]
    also = {b.tag: [c for c in branch["released_in"][b.tag] if c != channel] for b in shown}
    body = "\n".join(_build_line(b, also[b.tag], b.id in paused) +
                     ((" · бета для подписчиков" if b.id in reviewed_ids else " · только назначенные тестеры")
                      if channel == "beta" else "") for b in shown)
    kb: list[list[Btn]] = []
    for b in shown:
        if channel == "dev" and b.id != chosen_id and not b.revoked and b.id not in paused:
            kb.append([Btn(f"Показать мне · {_action_version(b)}", "download", f"bld:self:{b.tag}")])
        elif b.id not in paused:
            kb += _build_buttons(b, channel, also[b.tag], b.id in reviewed_ids)
    if others:
        kb.append([Btn("Другие ветки", "versions", f"bld:brs:{platform}:{channel}")])
    if channel == "beta":
        kb.append([Btn("Выбрать для тестеров", "versions", f"bld:br:{platform}:dev:0")])
    if channel == "dev":
        kb.append([Btn("Входящие GitHub", "download", f"bld:in:{platform}:1")])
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


def builds_inbox(platform: str, page: int, rows, more: bool, error: str | None = None, *, chosen=None) -> Screen:
    name = BUILD_PLATFORMS[platform][0]
    lines, kb = [], []
    if chosen:
        kb.append([Btn(f"Моя сборка · {_ver(chosen)}", "versions", f"bld:mine:{platform}")])
    for tag, state in rows:
        lines.append(f"<code>{h(_tag_label(tag))}</code> · {h(state)}")
        if state not in ("выбрана", "недоступна"):
            kb.append([Btn(f"Показать мне · {_tag_label(tag)}", "download", f"bld:self:{tag}")])
    body = h(error) if error else "\n".join(lines) or "На этой странице сборок этой платформы нет."
    nav = []
    if page > 1:
        nav.append(Btn("Новее", "back", f"bld:in:{platform}:{page - 1}"))
    if more:
        nav.append(Btn("Старее", "versions", f"bld:in:{platform}:{page + 1}"))
    if nav:
        kb.append(nav)
    refresh_action = "ir" if platform == "windows" else "in"
    kb.extend([[Btn("Обновить", "refresh", f"bld:{refresh_action}:{platform}:{page}")],
               [Btn("Ранее выбранные", "versions", f"bld:br:{platform}:dev:0")],
               [Btn("Назад", "back", f"bld:list:{platform}")]])
    return Screen(html=f"{e('versions')} <b>{name} · Только мне</b>\n" + quote(body, f"Входящие GitHub Releases · {page}")
                  + quote("Просмотр ничего не публикует. «Показать мне» выбирает готовый пакет Releases "
                          "только для личного канала."), kb=kb)


def subscriber_beta_confirm(b, token: str) -> Screen:
    """Owner attests to external joint review; this is not a second developer login."""
    return Screen(html=f"{e('warning')} <b>Открыть бету подписчикам?</b>\n" + quote(
        f"<code>{h(b.tag)}</code> · {_ver(b)}\n"
        "Подтверди, что эту сборку вы уже проверили со вторым разработчиком. "
        "Кроме назначенных тестеров, доступ получат пользователи с действующим Deep (личным или по месту), "
        "которые включили бету. В список тестеров они не добавятся. На сайте и в публичном релизе ничего не изменится."),
        kb=[[Btn("Проверили · открыть подписчикам", "versions", f"bld:accept:{token}")],
            [Btn("Отмена", "back", f"bld:br:{b.platform}:beta:0")]])
