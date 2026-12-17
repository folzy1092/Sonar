"""Сборки в боте (BOT.md §2.12е, WEB_ACCOUNT Э9): только владелец, без пароля админки. Тот же порядок, что в админке.

`/builds` (кнопка «Выпустить сборку» в /admin): платформа → канал «Для всех · Бета · Только мне» → свежая ветка `X.Y.x`
списком по Z, «Другие ветки» → список веток. У сборки — «Выдать в бету» / «Выпустить всем» (`builds.promote`), у ветки —
«Выпустить свежую». CI кладёт сборки только в dev, дальше — руками. Объявление «вышла версия» — только кнопкой
«Разослать …» после выпуска, само не уходит; у сборки для Deep — «Выпустить Deep» (видят подписчики Deep, пока их список
живой), потом «Открыть всем» (`builds.open_to_all`), рассылка — всем, только Deep или людям сборки. `/beta логин` выдаёт бету, «Бета-тестеры» — список и «Убрать».
«Сборки с GitHub» — прежний путь: сервер сам скачивает сборку CI и выпускает её в релиз (`builds.publish`); «Убрать с
сайта» удаляет сборку с сервера целиком (`builds.remove`, без «Вернуть»).
Роутер подключается раньше основного, как у `moderation.py`.
"""
from __future__ import annotations

import logging

from aiogram import F, Router
from aiogram.filters import Command, CommandObject
from aiogram.types import CallbackQuery, Message

from .. import build_access, builds, builds_view
from ..admin import users as admin_users
from ..admin.web import MESSAGES
from . import closed_releases, people
from . import screens as S
from .emoji import e, h

router = Router()
log = logging.getLogger("sonar.publishing")
SHOWN = 5        # последних сборок на платформу
PLATFORMS = ("windows", "ios", "android")   # платформы, у которых бот показывает сборки CI (теги windows-v…, ios-build-…, android-build-…)
BUILD_PLATFORMS = tuple(builds.FILES)        # платформы, у которых есть каналы сборок


def _state(published: dict[str, builds.Build], tag: str) -> str:
    b = published.get(tag)
    if b is None:
        return "new"
    if b.revoked:
        return "revoked"
    return "release" if builds.visible_to(b, None) else "part"


async def _rows(ctx) -> list[dict]:
    """Последние сборки CI по платформам с отметкой, какие уже выпущены в релиз."""
    published = {b.tag: b for b in builds.listing(ctx.accounts.con) if b.channel == "release"}
    rows, count = [], dict.fromkeys(PLATFORMS, 0)
    for rel in await ctx.github.releases():
        tag = rel.get("tag_name", "")
        platform = builds.platform_of(tag)
        if count.get(platform, SHOWN) >= SHOWN:
            continue
        count[platform] += 1
        rows.append({"tag": tag, "platform": platform, "version": rel.get("name", ""), "state": _state(published, tag)})
    return rows


async def _list(ctx, platform: str):
    """Сборки с GitHub: список одной платформы; без платформы — выбор платформы (сколько не выпущено у каждой)."""
    try:
        rows = await _rows(ctx)
    except builds.BuildError as err:
        msg = MESSAGES.get(err.code, err.code)
        return S.builds_list([], platform, msg) if platform else S.builds_platforms({}, msg)
    if not platform:
        return S.builds_platforms({p: sum(1 for r in rows if r["platform"] == p and r["state"] == "new") for p in PLATFORMS},
                                  fresh=_freshest(rows, PLATFORMS))
    return S.builds_list([r for r in rows if r["platform"] == platform], platform)


def _notes(release: dict, tag: str) -> dict[str, str]:
    """Заметки сборки CI, как у `builds.ci_notes`: коммиты — разделами «Добавлено: / Исправлено: …» без инструкции ESign,
    описание из changelog (Windows) — как есть; пусто — «Сборка <тег>». Русский и английский — один текст."""
    release = {**release, "tag_name": release.get("tag_name") or tag}
    if not (release.get("body") or "").strip():
        release["body"] = ""
        release["name"] = f"Сборка {tag}"
    return builds.ci_notes(release)


def _freshest(rows: list[dict], platforms) -> list[str]:
    """Самая свежая сборка CI каждой платформы, если она ещё не выпущена (ряды уже идут от новых к старым)."""
    out = []
    for p in platforms:
        top = next((r for r in rows if r["platform"] == p), None)
        if top and top["state"] == "new":
            out.append(top["tag"])
    return out


async def _publish(ctx, q, tag: str) -> builds.Build:
    who = f"telegram:{q.from_user.id}"
    release = await ctx.github.release(tag)
    # уже выпущенная (процентом, людям или Deep) — аудиторию не сбрасываем на «всем»
    was = builds.pinned(ctx.accounts.con, builds.platform_of(tag), "release", tag, any_state=True)
    b = await builds.publish(ctx.accounts.con, ctx.settings.data_dir, ctx.github, tag, "release", _notes(release, tag), who,
                             audience=list(was.audience) if was and was.audience else None,
                             minimum=was.minimum if was else None, rollout=was.rollout if was else None,
                             deep=was.deep if was else False)
    admin_users.audit(ctx.accounts.con, who, "publish_build", b.tag, channel=b.channel, version=b.version, size=b.size,
                      sha256=b.sha256, via="bot")
    return b


def _latest(all_builds: list[builds.Build], platform: str, channel: str) -> builds.Build | None:
    """Самая свежая не отозванная сборка канала по дате выпуска."""
    return max((b for b in all_builds if b.platform == platform and b.channel == channel and not b.revoked),
               key=lambda b: (b.published_at, b.id), default=None)


def _home(ctx) -> S.Screen:
    rows = builds.listing(ctx.accounts.con)
    return S.builds_home({p: {c: _latest(rows, p, c) for c in builds.CHANNELS} for p in BUILD_PLATFORMS},
                         closed=ctx.settings.bot_closed_candidates_enabled)


def _channels(ctx, platform: str) -> S.Screen:
    rows = builds.listing(ctx.accounts.con)
    counts = {c: sum(1 for b in rows if b.platform == platform and b.channel == c) for c in builds.CHANNELS}
    return S.builds_channels(platform, counts, {c: _latest(rows, platform, c) for c in builds.CHANNELS})


def _branch(ctx, platform: str, channel: str, index: int) -> S.Screen:
    branches = builds_view.group(builds.listing(ctx.accounts.con), platform, channel)
    if not branches:
        return S.builds_branch(platform, channel, None, 0, None)
    branch = branches[min(index, len(branches) - 1)]
    paused = frozenset(b.id for b in branch["builds"] if builds.is_paused(ctx.accounts.con, b.id))
    return S.builds_branch(platform, channel, branch, len(branches) - 1, builds_view.fresh(branch), paused)


def _branches(ctx, platform: str, channel: str) -> S.Screen:
    return S.builds_branches(platform, channel, builds_view.group(builds.listing(ctx.accounts.con), platform, channel))


def _testers(ctx, notice: str | None = None) -> S.Screen:
    return S.beta_testers([u.login for u in build_access.beta_holders(ctx.accounts.con)], notice)


def _db_screen(ctx, act: str, arg: str) -> S.Screen | None:
    """Экраны сборок из базы (каналы, ветки, тестеры); не наш `act` — None."""
    parts = arg.split(":")
    platform = parts[0] if parts and parts[0] in BUILD_PLATFORMS else ""
    channel = parts[1] if len(parts) > 1 and parts[1] in builds.CHANNELS else ""
    if act == "list":
        return _channels(ctx, platform) if platform else _home(ctx)
    if act == "br" and platform and channel:
        return _branch(ctx, platform, channel, int(parts[2]) if len(parts) > 2 and parts[2].isdigit() else 0)
    if act == "brs" and platform and channel:
        return _branches(ctx, platform, channel)
    if act == "tst":
        return _testers(ctx)
    return None


async def _promote(ctx, q, build_id: int, target: str, deep: bool = False) -> S.Screen:
    """«Выдать в бету» / «Выпустить всем» / «Выпустить Deep»: те же файлы выше по каналам, запись в журнал админки."""
    who = f"telegram:{q.from_user.id}"
    try:
        b = builds.promote(ctx.accounts.con, ctx.settings.data_dir, build_id, who, target, deep=deep)
    except builds.BuildError as err:
        return S.build_failed(MESSAGES.get(err.code, err.code))
    extra = {"audience": "deep"} if deep else {}
    admin_users.audit(ctx.accounts.con, who, "promote_build", b.tag, channel=b.channel, to=target, version=b.version, via="bot", **extra)
    return S.build_published(b)


def _open(ctx, q, build_id: int) -> S.Screen:
    """«Открыть всем»: релизная сборка с аудиторией (Deep, люди, процент) становится сборкой для всех."""
    who = f"telegram:{q.from_user.id}"
    try:
        b = builds.open_to_all(ctx.accounts.con, build_id)
    except builds.BuildError as err:
        if err.code == "not_release":
            return S.build_failed("Открыть всем можно только сборку из канала «Для всех».")
        return S.build_failed(MESSAGES.get(err.code, err.code))
    admin_users.audit(ctx.accounts.con, who, "configure_build", b.tag, channel=b.channel, audience="все", minimum=b.minimum, via="bot")
    return S.build_published(b)


NOT_CASTABLE = "Рассылать можно только сборку из канала «Для всех»: выпущенную всем или Deep."


def _cast_target(ctx, arg: str) -> builds.Build | None:
    """Сборка для рассылки: только выпущенная в релиз (всем, Deep или части людей) и не отозванная."""
    b = builds.get(ctx.accounts.con, int(arg)) if arg.isdigit() else None
    return b if b is not None and b.channel == "release" and not b.revoked else None


def _cast_plan(ctx, b: builds.Build, only_deep: bool) -> tuple[list[str] | None, str]:
    """Кому слать: (id людей или None — всем, вид получателей `all` / `deep` / `people`). Раньше о сборке для части людей
    рассылка шла всем — теперь только тем, кому она видна."""
    ids = builds.recipient_ids(ctx.accounts.con, b)
    if only_deep:
        deep = builds.deep_user_ids(ctx.accounts.con)
        return (deep if ids is None else [i for i in deep if i in set(ids)]), "deep"   # сборка не для всех — только те, кому она видна
    if ids is None:
        return None, "all"
    return ids, "deep" if b.deep and not b.audience and b.rollout is None else "people"


def _cast_confirm(ctx, arg: str, only_deep: bool = False) -> S.Screen:
    b = _cast_target(ctx, arg)
    if b is None:
        return S.build_failed(NOT_CASTABLE)
    ids, who = _cast_plan(ctx, b, only_deep)
    return S.build_cast_confirm(b, len(people.recipients(ctx.accounts.con, ids)), "deep" if only_deep else who)


def _cast(ctx, q, arg: str, only_deep: bool = False) -> S.Screen:
    b = _cast_target(ctx, arg)
    if b is None:
        return S.build_failed(NOT_CASTABLE)
    ids, who = _cast_plan(ctx, b, only_deep)
    count = people.broadcast(ctx, people.build_html(b), ids)
    admin_users.audit(ctx.accounts.con, f"telegram:{q.from_user.id}", "broadcast", b.tag, recipients=count,
                      audience={"all": "все", "deep": "deep", "people": "люди"}[who], via="bot")
    return S.build_cast_done(count)


def _revoke_beta(ctx, q, login: str) -> S.Screen:
    try:
        build_access.grant_beta(ctx.accounts.con, login, False, f"telegram:{q.from_user.id}")
    except builds.BuildError as err:
        return _testers(ctx, f"{e('warning')} {h(MESSAGES.get(err.code, err.code))}")
    return _testers(ctx, f"{e('ok')} Бета у @{h(login)} убрана.")


@router.message(Command("builds"), F.chat.type == "private")
async def cmd_builds(msg: Message, ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    await ctx.shower.send(msg.chat.id, _home(ctx))


@router.message(Command("beta"), F.chat.type == "private")
async def cmd_beta(msg: Message, command: CommandObject, ctx):
    """`/beta логин` — выдать бету; без логина — список тестеров."""
    if not ctx.is_owner(msg.from_user.id):
        return
    login = (command.args or "").strip().split()[0] if (command.args or "").strip() else ""
    if not login:
        return await ctx.shower.send(msg.chat.id, _testers(ctx))
    try:
        user = build_access.grant_beta(ctx.accounts.con, login, True, f"telegram:{msg.from_user.id}")
    except builds.BuildError as err:
        notice = f"{e('warning')} {h(MESSAGES.get(err.code, err.code))}: <code>{h(login[:64])}</code>"
    else:
        notice = f"{e('ok')} Бета выдана: @{h(user.login)}."
    await ctx.shower.send(msg.chat.id, _testers(ctx, notice))


async def _github(ctx, q, edit, act: str, arg: str):
    """Прежний путь: сборка CI с GitHub → релиз. Нужен клиент GitHub."""
    if ctx.github is None:
        return await edit(S.build_failed("Выпуск недоступен: нет связи с GitHub у этого сервера."))
    if act == "gh":
        return await edit(await _list(ctx, arg if arg in PLATFORMS else ""))
    if act == "fresh":
        # самая свежая сборка: одной платформы (`fresh:<платформа>`) или всех сразу (`fresh:all`)
        try:
            rows = await _rows(ctx)
        except builds.BuildError as err:
            return await edit(S.build_failed(MESSAGES.get(err.code, err.code)))
        targets = _freshest(rows, PLATFORMS if arg == "all" else (arg,) if arg in PLATFORMS else ())
        if not targets:
            return await edit(await _list(ctx, arg if arg in PLATFORMS else ""))
        done, failed = [], []
        for tag in targets:
            await edit(S.build_publishing(tag))
            try:
                done.append(await _publish(ctx, q, tag))
            except builds.BuildError as err:
                log.warning("выпуск %s из бота не вышел: %s", tag, err.code)
                failed.append((tag, MESSAGES.get(err.code, err.code)))
        return await edit(S.builds_fresh_done(done, failed))
    await edit(S.build_publishing(arg))
    try:
        b = await _publish(ctx, q, arg)
    except builds.BuildError as err:
        log.warning("выпуск %s из бота не вышел: %s", arg, err.code)
        return await edit(S.build_failed(MESSAGES.get(err.code, err.code)))
    return await edit(S.build_published(b))


@router.callback_query(F.data.startswith("bld:"))
async def bld_button(q: CallbackQuery, ctx):
    owner = q.from_user.id
    if not ctx.is_owner(owner):
        return await q.answer("Только для владельца", show_alert=True)
    closed_at_entry = ctx.settings.bot_closed_candidates_enabled
    controller = getattr(ctx, "closed_releases", None) if closed_at_entry else None
    adapter = getattr(controller, "source", None)
    await q.answer()
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    act, _, arg = (q.data or "")[4:].partition(":")
    closed_now = ctx.settings.bot_closed_candidates_enabled
    if closed_at_entry or closed_now:
        if act in ("gh", "fresh", "pub", "closed"):
            if (not closed_at_entry or not closed_now or q.from_user.id != owner or not ctx.is_owner(owner)
                    or getattr(ctx, "closed_releases", None) is not controller
                    or getattr(controller, "source", None) is not adapter):
                return await edit(S.build_failed(closed_releases.REVIEW_EXPIRED))
            return await closed_releases.button(ctx, q, edit, act, arg)
        if act == "deep":
            return await edit(S.build_failed(closed_releases.DEEP_BLOCKED))
        if act == "prom":
            return await edit(S.build_failed(closed_releases.USE_CLOSED))
    elif act == "closed":
        return await edit(S.build_failed(closed_releases.REVIEW_EXPIRED))
    if (screen := _db_screen(ctx, act, arg)) is not None:
        return await edit(screen)
    if act in ("rev", "del") and builds.TAG_RE.match(arg):
        # «Убрать с сайта» — сразу удалить сборку с сервера (без «Вернуть»); старый `rev` из открытых экранов — то же
        found = builds.pinned(ctx.accounts.con, builds.platform_of(arg), "release", arg, any_state=True)
        if found is None:
            return await edit(S.build_failed("Такой сборки нет в релизе на сайте."))
        who = f"telegram:{q.from_user.id}"
        builds.remove(ctx.accounts.con, ctx.settings.data_dir, found.id)
        admin_users.audit(ctx.accounts.con, who, "delete_build", found.tag, channel=found.channel, via="bot")
        return await edit(await _list(ctx, found.platform) if ctx.github else _home(ctx))
    if act in ("prom", "tobeta", "deep") and arg.isdigit():
        # «Выпустить всем» (и «В релиз» под сообщением CI) / «Выпустить Deep» / «Выдать в бету»: те же файлы выше по каналам
        return await edit(await _promote(ctx, q, int(arg), "beta" if act == "tobeta" else "release", deep=act == "deep"))
    if act == "open" and arg.isdigit():
        return await edit(_open(ctx, q, int(arg)))
    if act in ("cast", "castd"):
        return await edit(_cast_confirm(ctx, arg, only_deep=act == "castd"))
    if act in ("castok", "castdok"):
        return await edit(_cast(ctx, q, arg, only_deep=act == "castdok"))
    if act == "tstx":
        return await edit(_revoke_beta(ctx, q, arg))
    if act == "gh" or act == "fresh" or (act == "pub" and builds.TAG_RE.match(arg)):
        return await _github(ctx, q, edit, act, arg)
    return None
