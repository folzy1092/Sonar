"""Проверенные версии и пост в канал: только владелец (BOT.md §2.6д, §2.12)."""
from __future__ import annotations

import asyncio
import re
from html import escape

from aiogram import F
from aiogram.fsm.context import FSMContext
from aiogram.types import CallbackQuery, LinkPreviewOptions, Message

from .. import builds
from ..accounts import User
from ..posts import Draft
from ..releases import NOTES_MAX, PLATFORMS, ReleaseError, check_installer_url, parse_targets, version_from_url
from . import screens as S
from .emoji import e, h
from .h_base import Ctx, Post, RelAdd, router, say
from .ui import Btn, Screen

def versions_screen(ctx: Ctx, user: User, tg_id: int):
    """Актуальные версии — то, что выпущено на сайте (`builds`, канал релиз); раньше читалась старая таблица `releases`."""
    con = ctx.accounts.con
    return S.versions(ctx.settings, {p: (builds.public_macos_installer(con, ctx.settings.data_dir) if p == "macos" else builds.current(con, p, "release"))
                                          for p in S.VERSION_PLATFORMS},
                      owner=ctx.is_owner(tg_id))


def published(ctx: Ctx, platform: str):
    """Что у платформы выпущено: (закреплённый релиз | None, выпущенная на сайте сборка | None). Единственное место,
    где решается «есть ли что скачать»: им пользуются «Управление версиями», «Шаблон Sonar» и кнопки поста."""
    con = ctx.accounts.con
    if platform == "macos":
        # The public installer follows the current open release. Old manually
        # pinned URLs (including GitHub links) cannot redirect this selection.
        return None, builds.public_macos_installer(con, ctx.settings.data_dir)
    rel = ctx.releases.current_public(platform) if ctx.releases else None
    return rel, builds.current(con, platform, "release")


def published_url(ctx: Ctx, platform: str) -> str | None:
    """Только публичная ссылка поста: закрепленная для всех или файл публичной сборки; Mac требует DMG."""
    rel, build = published(ctx, platform)
    if rel:
        return rel.url
    return S.download_url(ctx.settings, platform) if build is not None else None


def rel_admin_screen(ctx: Ctx) -> Screen:
    """«Управление версиями»: закреплённые релизы + что реально выпущено на сайте (общая ссылка без сборки — «нет сборки»)."""
    found = {p: published(ctx, p) for p in PLATFORMS}
    return S.rel_admin({p: r for p, (r, _) in found.items()}, ctx.settings, {p: b for p, (_, b) in found.items()})


async def rel_button(q: CallbackQuery, rest: str, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(q.from_user.id) or ctx.releases is None:
        return None
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    action, _, arg = rest.partition(":")
    rels = ctx.releases
    if action == "admin":
        await state.clear()
        return await edit(rel_admin_screen(ctx))
    if action == "new" and arg in PLATFORMS:
        await state.clear()
        await state.set_state(RelAdd.url)
        await state.update_data(platform=arg)
        return await edit(S.rel_ask_url(arg))
    if action == "ver":
        d = await state.get_data()
        if "url" not in d:
            return None
        await state.update_data(version=version_from_url(d["url"]) or "")
        await state.set_state(RelAdd.notes)
        return await edit(S.rel_ask_notes())
    if action == "nonotes":
        await state.update_data(notes="")
        await state.set_state(None)
        return await edit(S.rel_ask_audience())
    if action == "aud" and arg in ("all", "only", "except"):
        await state.update_data(audience=arg, targets=[])
        if arg == "all":
            return await edit(S.rel_confirm(await state.get_data()))
        await state.set_state(RelAdd.targets)
        return await edit(S.rel_ask_targets(arg))
    if action == "save":
        d = await state.get_data()
        await state.clear()
        try:
            rel = rels.add(d["platform"], d.get("version", ""), d["url"], d.get("notes", ""), d.get("audience", "all"),
                           d.get("targets") or [])
        except (ReleaseError, KeyError) as err:
            await q.answer(getattr(err, "text", "Не хватает данных — начни заново"), show_alert=True)
            return await edit(rel_admin_screen(ctx))
        await ctx.logs.event("📦", f"Версия {rel.platform_name} {rel.version}", q.from_user, [rel.url])
        if arg == "1":
            await send_alert(ctx, q, rel)
        return await edit(S.rel_item(rel, len(rels.recipients(rel))))
    if action == "list" and arg in PLATFORMS:
        return await edit(S.rel_list(arg, rels.history(arg)))
    if action == "item" and arg.isdigit() and (rel := rels.get(int(arg))):
        return await edit(S.rel_item(rel, len(rels.recipients(rel))))
    if action == "toggle" and arg.isdigit() and (rel := rels.get(int(arg))):
        rel = rels.set_active(rel.id, not rel.active)
        return await edit(S.rel_item(rel, len(rels.recipients(rel))))
    if action == "alert" and arg.isdigit() and (rel := rels.get(int(arg))):
        await send_alert(ctx, q, rel)
        return await edit(S.rel_item(rels.get(rel.id), len(rels.recipients(rel))))
    return None


# ---- пост в канал: только владелец ----

def preset_url(ctx: Ctx, platform: str) -> str | None:
    """Windows/iPhone сохраняют общие ссылки; Android/Mac только при публичной выдаче."""
    url = published_url(ctx, platform)
    if url or platform in ("android", "macos"):
        return url
    return S.download_url(ctx.settings, platform)


def post_markup(d: Draft):
    return Screen(html="", kb=[[Btn(t, url=u) for t, u in row] for row in d.rows()]).markup()


def report_url(ctx: Ctx) -> str:
    return f"https://t.me/{ctx.bot_username}?start=report"


def _tg_handle(url: str) -> str | None:
    """`https://t.me/sonarchat` → `@sonarchat`; ссылка-приглашение (`t.me/+…`, `joinchat`) — None."""
    m = re.fullmatch(r"https?://(?:t\.me|telegram\.me)/([A-Za-z][A-Za-z0-9_]{3,31})/?", url.strip())
    return f"@{m.group(1)}" if m and m.group(1).lower() != "joinchat" else None


def post_footer(ctx: Ctx) -> str:
    """Подвал поста строками в тексте (HTML), без значков, как у соседних каналов (решение владельца 2026-12-06):
    chat · bot · site · «Отправить баг или идею». Чата нет в настройках (`SONAR_CHAT_URL`) — без строки chat;
    закрытая ссылка-приглашение — `chat: click` ссылкой."""
    lines = []
    if ctx.settings.chat_url:
        handle = _tg_handle(ctx.settings.chat_url)
        lines.append(f"chat: {handle}" if handle
                     else f'chat: <a href="{escape(ctx.settings.chat_url, quote=True)}">click</a>')
    site = ctx.settings.site_url
    lines.append(f"bot: @{h(ctx.bot_username)}")
    lines.append(f'site: <a href="{escape(site, quote=True)}">{h(site.split("://", 1)[-1])}</a>')
    lines.append(f'<a href="{escape(report_url(ctx), quote=True)}">Отправить баг или идею</a>')
    return "\n".join(lines)


async def send_post(ctx: Ctx, to: int | str, d: Draft) -> Message:
    """Копия поста с кнопками — и в предпросмотр, и в канал, чтобы они не расходились. С подвалом текстовый пост
    отправляется заново (у копии текст не поменять), у фото и видео меняется подпись."""
    markup = post_markup(d)
    if not d.footer:
        return await ctx.bot.copy_message(to, d.chat_id, d.message_id, reply_markup=markup)
    html = (d.html + "\n\n" if d.html else "") + post_footer(ctx)
    if d.is_text:
        # Без настройки превью Telegram показал бы карточку первой ссылки — то есть ссылки на чат из подвала.
        preview = LinkPreviewOptions(**d.link_preview) if d.link_preview else LinkPreviewOptions(is_disabled=True)
        return await ctx.bot.send_message(to, html, parse_mode="HTML", reply_markup=markup, link_preview_options=preview)
    return await ctx.bot.copy_message(to, d.chat_id, d.message_id, caption=html, parse_mode="HTML", reply_markup=markup)


async def post_button(q: CallbackQuery, rest: str, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(q.from_user.id):
        return None
    edit = lambda s: ctx.shower.edit(q.message, s)  # noqa: E731
    action, _, arg = rest.partition(":")
    channel = ctx.settings.channel
    if action == "new":
        await state.clear()
        await state.set_state(Post.message)
        return await edit(S.post_ask(channel))
    d = Draft.of((await state.get_data()).get("post"))
    if not d.ready:
        await q.answer("Начни заново: пришли пост", show_alert=True)
        await state.set_state(Post.message)
        return await edit(S.post_ask(channel))
    chat_url = ctx.settings.chat_url

    async def save_and_show(feedback: str | None = None):
        await state.update_data(post=d.dump())
        await state.set_state(None)
        return await edit(S.post_builder(d, channel, chat_url, feedback=feedback))

    if action == "add":
        await state.set_state(Post.button_text)
        return await edit(S.post_ask_button_text())
    if action == "preset" and arg in PLATFORMS:
        url = preset_url(ctx, arg)
        if url is None:
            hint = " Для Mac нужна выпущенная для всех сборка с проверенным DMG." if arg == "macos" else ""
            return await save_and_show(f"Нет публичной ссылки: {PLATFORMS[arg]}.{hint} Черновик сохранен.")
        try:
            d.add(PLATFORMS[arg], url)
        except ReleaseError as err:
            return await save_and_show(f"{err.text}. Черновик сохранен.")
        return await save_and_show(f"Кнопка {PLATFORMS[arg]} добавлена.")
    if action == "template":
        ordered = ("windows", "macos", "android", "ios")
        urls = {p: published_url(ctx, p) for p in ordered}
        missing = [PLATFORMS[p] for p in ordered if not urls[p]]
        if missing:
            hint = " Для Mac выпусти сборку с проверенным DMG для всех." if "Mac" in missing else ""
            return await save_and_show("Нет публичной ссылки: " + ", ".join(missing)
                                       + ". Черновик сохранен." + hint)
        try:
            d.set_template(*(urls[p] for p in ordered))
        except ReleaseError as err:
            return await save_and_show(f"{err.text}. Черновик сохранен.")
        return await save_and_show("Шаблон применён: Windows | Mac, Android | iPhone.")
    if action == "footer":
        d.footer = not d.footer
        return await save_and_show()
    if action == "row":
        d.cycle_row()
        return await save_and_show()
    if action == "pop":
        d.pop()
        return await save_and_show()
    if action == "back":
        return await save_and_show()
    if action == "preview":
        try:
            await send_post(ctx, q.message.chat.id, d)
        except Exception as err:  # noqa: BLE001 — подпись с подвалом длиннее 1024 знаков, пост удалён
            await q.answer("Предпросмотр не отправился, причина в чате", show_alert=True)
            # плашка быстро пропадает, а причину надо видеть целиком
            await ctx.bot.send_message(q.message.chat.id, f"Предпросмотр не отправился:\n{err}"[:3500])
        return await ctx.shower.send(q.message.chat.id, S.post_builder(d, channel, chat_url))
    if action == "ask":
        return await edit(S.post_confirm(channel, len(d.buttons)))
    if action == "publish":
        try:
            sent = await send_post(ctx, channel, d)
        except Exception as err:  # noqa: BLE001 — бот не админ канала, канал не найден
            await q.answer(f"Не вышло: {err}"[:190], show_alert=True)
            return await edit(S.post_builder(d, channel, chat_url))
        await state.clear()
        await ctx.logs.event("📢", f"Пост в {channel}", q.from_user, [f"Кнопок: {len(d.buttons)} · id {sent.message_id}"])
        await q.answer("Опубликовано")
        return await edit(rel_admin_screen(ctx))
    return None


def preview_options_of(msg: Message) -> dict | None:
    """Настройка превью ссылки исходного поста — обычным словарём для хранения в состоянии. Поля aiogram без значения
    (у них стоит `Default(...)`, а не bool / str) отбрасываем."""
    opts = msg.link_preview_options
    if not opts:
        return None
    out = {}
    for k in ("is_disabled", "prefer_small_media", "prefer_large_media", "show_above_text"):
        v = getattr(opts, k, None)
        if isinstance(v, bool):
            out[k] = v
    if isinstance(opts.url, str) and opts.url:
        out["url"] = opts.url
    return out or None


@router.message(Post.message)
async def post_message(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    lp = preview_options_of(msg)
    d = Draft(chat_id=msg.chat.id, message_id=msg.message_id, html=msg.html_text or "", is_text=bool(msg.text),
              link_preview=lp or None)
    await state.update_data(post=d.dump())
    await state.set_state(None)
    await ctx.shower.send(msg.chat.id, S.post_builder(d, ctx.settings.channel, ctx.settings.chat_url))


@router.message(Post.button_text, F.text)
async def post_button_text(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    await state.update_data(button_text=msg.text.strip()[:40])
    await state.set_state(Post.button_url)
    await ctx.shower.send(msg.chat.id, S.post_ask_button_url(msg.text.strip()[:40]))


@router.message(Post.button_url, F.text)
async def post_button_url(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    data = await state.get_data()
    d = Draft.of(data.get("post"))
    try:
        d.add(data.get("button_text", "Ссылка"), msg.text)
    except ReleaseError as err:
        return await say(ctx, msg.chat.id, f"{e('cancel')} {err.text}")
    await state.update_data(post=d.dump())
    await state.set_state(None)
    await ctx.shower.send(msg.chat.id, S.post_builder(d, ctx.settings.channel, ctx.settings.chat_url))


async def send_alert(ctx: Ctx, q: CallbackQuery, rel) -> None:
    """Сообщение о версии всем, кому она видна; 20 в секунду — в лимитах Telegram."""
    if not rel.active:
        await q.answer("Версия снята — алерт не отправлен", show_alert=True)
        return
    users = ctx.releases.recipients(rel)
    sent = failed = 0
    for u in users:
        try:
            await ctx.shower.send(u.tg_id, S.rel_alert(rel))
            sent += 1
        except Exception:  # noqa: BLE001 — заблокировал бота, удалил чат: просто не дошло
            failed += 1
        await asyncio.sleep(0.05)
    ctx.releases.mark_alerted(rel.id)
    await ctx.logs.event("📣", f"Алерт {rel.platform_name} {rel.version}", q.from_user, [f"Доставлено: {sent} · не дошло: {failed}"])
    await say(ctx, q.message.chat.id, f"{e('sent')} Алерт: доставлено <b>{sent}</b>" + (f", не дошло {failed}" if failed else ""))


@router.message(RelAdd.url, F.text)
async def rel_url(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    d = await state.get_data()
    try:
        url = check_installer_url(d["platform"], msg.text)
    except ReleaseError as err:
        return await say(ctx, msg.chat.id, f"{e('cancel')} {err.text}")
    await state.update_data(url=url)
    await state.set_state(RelAdd.version)
    await ctx.shower.send(msg.chat.id, S.rel_ask_version(d["platform"], version_from_url(url)))


@router.message(RelAdd.version, F.text)
async def rel_version(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    await state.update_data(version=msg.text.strip()[:60])
    await state.set_state(RelAdd.notes)
    await ctx.shower.send(msg.chat.id, S.rel_ask_notes())


@router.message(RelAdd.notes, F.text)
async def rel_notes(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    await state.update_data(notes=msg.text.strip()[:NOTES_MAX])
    await state.set_state(None)
    await ctx.shower.send(msg.chat.id, S.rel_ask_audience())


@router.message(RelAdd.targets, F.text)
async def rel_targets(msg: Message, state: FSMContext, ctx: Ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    targets = parse_targets(msg.text)
    if not targets:
        return await say(ctx, msg.chat.id, f"{e('cancel')} Не нашёл ни одного аккаунта — пришли ещё раз")
    await state.update_data(targets=targets)
    await state.set_state(None)
    await ctx.shower.send(msg.chat.id, S.rel_confirm(await state.get_data()))


async def staff_button(q: CallbackQuery, ctx: Ctx):
    if not ctx.is_owner(q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    _, action, tid = (q.data.split(":") + ["", ""])[:3]
    if action == "cls":
        await ctx.support.close(tid, notify_user=True)
        await q.answer("Закрыто")
    else:
        result = await ctx.support.verdict(tid, accepted=action == "acc")
        decision = "Принято" if action == "acc" else "Отклонено"
        message = {
            "missing": "Обращение не найдено",
            "already": "Решение уже записано",
            "site_only": f"{decision}. Решение видно в кабинете.",
            "failed": f"{decision}. Записано в обращении, Telegram не доставил уведомление.",
            "sent": f"{decision}. Автор получил уведомление.",
        }
        await q.answer(message[result])
