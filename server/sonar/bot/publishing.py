"""Выпуск сборок из бота (BOT.md §2.12е): владелец без пароля админки выбирает сборку CI на GitHub и делает её релизом.

То же, что «Сборки» в админке (`builds.publish`): сервер скачивает файлы к себе, клиенты обновляются с сайта, а кнопки
«Скачать» отдают файл с try-sonar.ru. Описание берётся из заметок сборки (русское и английское — один текст; тонкая правка —
в админке). Кнопка «Убрать с сайта» удаляет сборку с сервера целиком (`builds.remove`, без «Вернуть»). Зелёные кнопки — выпустить самую свежую
сборку платформы или сразу всех платформ. Только канал «релиз»: бета идёт с GitHub напрямую и только владельцу (`api/updates.py`).
Роутер подключается раньше основного, как у `moderation.py`.
"""
from __future__ import annotations

import logging

from aiogram import F, Router
from aiogram.types import CallbackQuery

from .. import builds
from ..admin import users as admin_users
from ..admin.web import MESSAGES
from . import screens as S

router = Router()
log = logging.getLogger("sonar.publishing")
SHOWN = 5        # последних сборок на платформу
PLATFORMS = ("windows", "ios", "android")   # Android — в разработке (docs/ANDROID.md): сборок CI пока нет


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
    """Список сборок одной платформы; без платформы — выбор платформы (сколько не выпущено у каждой)."""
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
    """Заметки сборки CI (для Windows — из changelog, для iPhone — список коммитов); русский и английский — один текст."""
    body = (release.get("body") or "").strip() or f"Сборка {tag}"
    return {"ru": body[:builds.NOTES_MAX], "en": body[:builds.NOTES_MAX]}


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
    # уже выпущенная (процентом или людям из админки) — аудиторию не сбрасываем на «всем»
    was = builds.pinned(ctx.accounts.con, builds.platform_of(tag), "release", tag, any_state=True)
    b = await builds.publish(ctx.accounts.con, ctx.settings.data_dir, ctx.github, tag, "release", _notes(release, tag), who,
                             audience=list(was.audience) if was and was.audience else None,
                             minimum=was.minimum if was else None, rollout=was.rollout if was else None)
    admin_users.audit(ctx.accounts.con, who, "publish_build", b.tag, channel=b.channel, version=b.version, size=b.size,
                      sha256=b.sha256, via="bot")
    return b


@router.callback_query(F.data.startswith("bld:"))
async def bld_button(q: CallbackQuery, ctx):
    if not ctx.is_owner(q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    await q.answer()
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    if ctx.github is None:
        return await edit(S.build_failed("Выпуск недоступен: нет связи с GitHub у этого сервера."))
    act, _, arg = (q.data or "")[4:].partition(":")
    if act == "list":
        return await edit(await _list(ctx, arg if arg in PLATFORMS else ""))
    if act in ("rev", "del") and builds.TAG_RE.match(arg):
        # «Убрать с сайта» — сразу удалить сборку с сервера (без «Вернуть»); старый `rev` из открытых экранов — то же
        found = builds.pinned(ctx.accounts.con, builds.platform_of(arg), "release", arg, any_state=True)
        if found is None:
            return await edit(S.build_failed("Такой сборки нет в релизе на сайте."))
        who = f"telegram:{q.from_user.id}"
        builds.remove(ctx.accounts.con, ctx.settings.data_dir, found.id)
        admin_users.audit(ctx.accounts.con, who, "delete_build", found.tag, channel=found.channel, via="bot")
        return await edit(await _list(ctx, found.platform))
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
                b = await _publish(ctx, q, tag)
                done.append(b)
            except builds.BuildError as err:
                log.warning("выпуск %s из бота не вышел: %s", tag, err.code)
                failed.append((tag, MESSAGES.get(err.code, err.code)))
        return await edit(S.builds_fresh_done(done, failed))
    if act == "prom" and arg.isdigit():
        # «В релиз» под сообщением «CI выложил бету» (bot/people.py): те же файлы — в релиз всем
        who = f"telegram:{q.from_user.id}"
        try:
            b = builds.promote(ctx.accounts.con, ctx.settings.data_dir, int(arg), who)
        except builds.BuildError as err:
            return await edit(S.build_failed(MESSAGES.get(err.code, err.code)))
        admin_users.audit(ctx.accounts.con, who, "promote_build", b.tag, channel=b.channel, version=b.version, via="bot")
        return await edit(S.build_published(b))
    if act == "pub" and builds.TAG_RE.match(arg):
        await edit(S.build_publishing(arg))
        try:
            b = await _publish(ctx, q, arg)
        except builds.BuildError as err:
            log.warning("выпуск %s из бота не вышел: %s", arg, err.code)
            return await edit(S.build_failed(MESSAGES.get(err.code, err.code)))
        return await edit(S.build_published(b))
    return None
