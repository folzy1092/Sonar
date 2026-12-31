"""Owner's private build inbox and staged release controls; legacy keyboards are read-only redirects."""
from __future__ import annotations

import asyncio
import hashlib
import secrets
import sqlite3
from time import monotonic

from aiogram import F, Router
from aiogram.filters import Command, CommandObject
from aiogram.types import CallbackQuery, Message

from .. import build_access, builds, builds_view, subscriber_beta
from ..db import tx
from ..admin import users as admin_users
from ..admin.web import MESSAGES
from . import people
from . import screens as S
from .emoji import e, h

router = Router()
PLATFORMS = ("windows", "ios", "android", "macos")   # платформы, у которых бот показывает сборки CI (теги windows-v…, ios-build-…, android-build-…)
BUILD_PLATFORMS = tuple(builds.FILES)        # платформы, у которых есть каналы сборок


def _notes(release: dict, tag: str) -> dict[str, str]:
    """Заметки сборки CI, как у `builds.ci_notes`: коммиты — разделами «Добавлено: / Исправлено: …» без инструкции ESign,
    описание из changelog (Windows) — как есть; пусто — «Сборка <тег>». Русский и английский — один текст."""
    release = {**release, "tag_name": release.get("tag_name") or tag}
    if not (release.get("body") or "").strip():
        release["body"] = ""
        release["name"] = f"Сборка {tag}"
    return builds.ci_notes(release)


def _latest(all_builds: list[builds.Build], platform: str, channel: str) -> builds.Build | None:
    """Самая свежая не отозванная сборка канала по дате выпуска."""
    return max((b for b in all_builds if b.platform == platform and b.channel == channel and not b.revoked),
               key=lambda b: (b.published_at, b.id), default=None)


def _managed(ctx):
    """Previous auto-imports belong in the inbox, not in owner-admitted builds."""
    return [b for b in builds.listing(ctx.accounts.con) if not (b.channel == "dev" and b.published_by == "ci")]


async def _inbox(ctx, platform: str, page: int, *, refresh: bool = False):
    con = ctx.accounts.con
    chosen = _summary_latest(ctx, _managed(ctx), platform, "dev")
    if ctx.github is None:
        return S.builds_inbox(platform, page, [], False, "GitHub недоступен.", chosen=chosen)
    release_error = None
    try:
        async with asyncio.timeout(10):
            if platform == "windows":
                releases, releases_more = await ctx.github.windows_inbox_page(page, refresh=refresh)
            else:
                releases, releases_more = await ctx.github.inbox_page(page)
    except (TimeoutError, builds.BuildError):
        releases, releases_more = [], False
        release_error = "Не удалось получить сборки с GitHub Releases. Попробуй обновить."
    selected = builds.selected_id(con, platform, "dev")
    rows = []
    for rel in releases:
        tag = rel.get("tag_name", "")
        if not builds.inbox_eligible(rel, tag):
            if platform == "windows":
                rows.append((tag, "недоступна"))
            continue
        if builds.platform_of(tag) != platform:
            continue
        b = builds.pinned(con, platform, "dev", tag, any_state=True)
        if b and (b.revoked or builds.is_paused(con, b.id)):
            label = "недоступна"
        elif b and selected == b.id and not b.removed and b.published_by != "ci":
            label = "выбрана"
        else:
            label = "готова к выбору"
        rows.append((tag, label))
    return S.builds_inbox(platform, page, rows, releases_more, release_error, chosen=chosen)


async def _choose(ctx, q, tag: str):
    """Import only on this owner's tap. Never create a beta/stable row or notify users."""
    con, platform = ctx.accounts.con, builds.platform_of(tag)
    who = f"telegram:{q.from_user.id}"
    action = ctx.build_action
    selected = builds.selected_id(con, platform, "dev")

    def current():
        return (ctx.build_action is action and ctx.is_owner(q.from_user.id)
                and builds.selected_id(con, platform, "dev") == selected)

    try:
        if ctx.github is None:
            raise builds.BuildError("github")
        # A double tap, including one for a different build, cannot start another write on this platform.
        active = getattr(ctx, "self_build_imports", None)
        if active is None:
            ctx.self_build_imports = active = set()
        active.add(platform)
        try:
            async with asyncio.timeout(30):
                release = await ctx.github.release(tag)
                if not current():
                    return None
                if not await ctx.github.inbox_on_main(tag):
                    raise builds.BuildError("no_release")
            if not current():
                return None
            if not builds.inbox_eligible(release, tag):
                raise builds.BuildError("no_release")
            b = builds.pinned(con, platform, "dev", tag, any_state=True)
            if b and (b.revoked or builds.is_paused(con, b.id)):
                raise builds.BuildError("paused")
            if not b or b.removed:
                b = await builds.publish(con, ctx.settings.data_dir, ctx.github, tag, "dev",
                                         b.notes if b else _notes(release, tag), who,
                                         audience=list(b.audience) if b and b.audience else None,
                                         minimum=b.minimum if b else None, rollout=b.rollout if b else None,
                                         deep=b.deep if b else False, inbox_current=current)
            elif not await _package_matches(ctx, "dev", b.tag, b.sha256):
                raise builds.BuildError("no_file")
            with tx(con):
                if not current():
                    return None
                if (builds.pinned(con, platform, "dev", tag) != b
                        or not builds.file_path(ctx.settings.data_dir, b).is_file()):
                    raise builds.BuildError("no_file")
                builds.check_inbox_artifact(con, b)
                if b.published_by == "ci":
                    con.execute("UPDATE builds SET published_by=? WHERE id=? AND published_by='ci'", (who, b.id))
                builds.select_build(con, b.id, True)
                admin_users.audit(con, who, "select_build", b.tag, channel="dev", via="bot")
        finally:
            active.discard(platform)
    except TimeoutError:
        return S.build_failed("GitHub не ответил вовремя. Выбранная сборка не менялась.")
    except builds.BuildError as err:
        return S.build_failed(MESSAGES.get(err.code, err.code))
    return _personal(ctx, platform)


def _personal(ctx, platform):
    con = ctx.accounts.con
    b = _summary_latest(ctx, _managed(ctx), platform, "dev")
    if not b:
        return S.build_failed("Выбери сборку для себя во входящих GitHub.")
    beta = builds.pinned(con, platform, "beta", b.tag, any_state=True)
    public = builds.pinned(con, platform, "release", b.tag, any_state=True)
    return S.personal_build(b, beta, public, beta_paused=bool(beta and builds.is_paused(con, beta.id)))


def _summary_latest(ctx, rows, platform, channel):
    selected = builds.selected_id(ctx.accounts.con, platform, channel)
    active = next((b for b in rows if b.id == selected and b.platform == platform and b.channel == channel
                   and not b.revoked and not b.removed and not builds.is_paused(ctx.accounts.con, b.id)), None)
    return active if channel == "dev" else active or _latest(rows, platform, channel)


def _home(ctx) -> S.Screen:
    rows = _managed(ctx)
    return S.builds_home({p: {c: _summary_latest(ctx, rows, p, c) for c in builds.CHANNELS} for p in BUILD_PLATFORMS})


def _channels(ctx, platform: str) -> S.Screen:
    rows = _managed(ctx)
    counts = {c: sum(1 for b in rows if b.platform == platform and b.channel == c) for c in builds.CHANNELS}
    return S.builds_channels(platform, counts, {c: _summary_latest(ctx, rows, platform, c) for c in builds.CHANNELS})


def _branch(ctx, platform: str, channel: str, index: int) -> S.Screen:
    branches = builds_view.group(_managed(ctx), platform, channel)
    if not branches:
        screen = S.builds_branch(platform, channel, None, 0, None)
    else:
        branch = branches[min(index, len(branches) - 1)]
        paused = frozenset(b.id for b in branch["builds"] if builds.is_paused(ctx.accounts.con, b.id))
        reviewed = frozenset(b.id for b in branch["builds"][:S.BRANCH_BUILDS_SHOWN]
                             if channel == "beta" and subscriber_beta.is_published(ctx.accounts.con, b))
        screen = S.builds_branch(platform, channel, branch, len(branches) - 1, builds_view.fresh(branch), paused,
                                 builds.selected_id(ctx.accounts.con, platform, "dev"), reviewed)
    if channel == "beta":
        con = ctx.accounts.con
        chosen = builds.get(con, builds.selected_id(con, platform, "dev") or 0)
        if (chosen and chosen.channel == "dev" and chosen.platform == platform and chosen.published_by != "ci"
                and not (chosen.revoked or chosen.removed or builds.is_paused(con, chosen.id))
                and not builds.pinned(con, platform, "beta", chosen.tag, any_state=True)):
            screen.kb.insert(0, [S.Btn(f"Выдать тестерам · {chosen.display_label}", "versions", f"bld:b2:{chosen.tag}")])
    return screen


def _branches(ctx, platform: str, channel: str) -> S.Screen:
    return S.builds_branches(platform, channel, builds_view.group(_managed(ctx), platform, channel))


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


def _promote_checked(ctx, q, build_id, target, *, testers=None):
    """«Выдать в бету» / «Выпустить всем»: те же файлы выше по каналам, запись в журнал админки."""
    who = f"telegram:{q.from_user.id}"
    try:
        source = builds.get(ctx.accounts.con, build_id)
        if source and builds.is_paused(ctx.accounts.con, source.id):
            raise builds.BuildError("paused")
        if source and ((target == "release" and source.channel != "beta")
                       or (target == "beta" and (source.channel != "dev" or source.published_by == "ci"))):
            return S.build_failed("Сначала выбери сборку для себя, потом выдай в бету. Выпуск для всех доступен из беты.")
        if target == "beta" and not testers:
            return S.build_failed("Нужен подтверждённый непустой список тестеров.")
        existing = builds.pinned(ctx.accounts.con, source.platform, target, source.tag, any_state=True) if source else None
        if existing:
            # Stale confirm cannot reopen a revoked build or widen an existing audience.
            return S.build_failed("Эта сборка уже есть в этом канале. Открой её карточку.")
        b = builds.promote(ctx.accounts.con, ctx.settings.data_dir, build_id, who, target, tester_audience=testers)
    except builds.BuildError as err:
        return S.build_failed(MESSAGES.get(err.code, err.code))
    extra = {"tester_count": len(testers)} if testers else {}
    admin_users.audit(ctx.accounts.con, who, "promote_build", b.tag, channel=b.channel, to=target, version=b.version, via="bot", **extra)
    return S.build_published(b)


def _confirm_release(ctx, b: builds.Build) -> S.Screen:
    con = ctx.accounts.con
    if b.revoked or b.removed or builds.is_paused(con, b.id):
        return S.build_failed("Эта сборка недоступна в бете.")
    if builds.pinned(con, b.platform, "release", b.tag, any_state=True):
        return S.build_failed("Эта сборка уже есть в канале «Для всех». Открой её карточку.")
    token = secrets.token_urlsafe(12)
    ctx.public_release_preview = (token, monotonic() + 300, b.id, b.tag, b.sha256)
    return S.build_release_confirm(b, token)


def _file_matches(path, b):
    def identity(stat):
        return stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns

    try:
        before = path.stat()
        if before.st_size != b.size:
            return False
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if digest != b.sha256 or identity(before) != identity(path.stat()):
            return False
        if b.platform in builds.DESKTOP:
            # Tauri updater pairs the package with its exact signature.
            sidecar = path.with_name(path.name + ".sig")
            before = sidecar.stat()
            if not b.signature or not 0 < before.st_size <= builds.SIG_MAX_BYTES:
                return False
            with sidecar.open("rb") as stream:
                raw = stream.read(builds.SIG_MAX_BYTES + 1)
            if (len(raw) != before.st_size or identity(before) != identity(sidecar.stat())
                    or raw.decode("utf-8").strip() != b.signature):
                return False
        return True
    except (OSError, UnicodeError):
        return False


async def _package_matches(ctx, channel, tag, digest):
    """Сверяем выбранный файл без транзакции SQLite и без блокировки бота."""
    b = builds.pinned(ctx.accounts.con, builds.platform_of(tag), channel, tag)
    if not b or b.sha256 != digest:
        return False
    path = builds.file_path(ctx.settings.data_dir, b)

    def read_digest():
        with path.open("rb") as stream:
            return hashlib.file_digest(stream, "sha256").hexdigest()

    try:
        before = path.stat()
        if before.st_size != b.size or await asyncio.to_thread(read_digest) != digest:
            return False
        after = path.stat()
        return (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns) == (
            after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns)
    except OSError:
        return False


def _bulk_packages_now(ctx, rows):
    """Final no-await integrity fence after provenance I/O, before any public writes."""
    for b in rows:
        for channel in ("beta", "release"):
            current = builds.pinned(ctx.accounts.con, b.platform, channel, b.tag)
            if channel == "release" and current is None:
                continue
            if (not current or current.sha256 != b.sha256 or current.size != b.size
                    or not _file_matches(builds.file_path(ctx.settings.data_dir, current), current)):
                return False
    return True


async def _release_confirmed(ctx, q, token: str) -> S.Screen | None:
    preview = getattr(ctx, "public_release_preview", None)
    if not preview or preview[0] != token or preview[1] < monotonic():
        return S.build_failed("Подтверждение устарело. Открой карточку беты ещё раз.")
    _, _, build_id, tag, digest = preview
    matches = await _package_matches(ctx, "beta", tag, digest)
    if ctx.public_release_preview is not preview:
        return None  # Пока читали пакет, уже открыли другую карточку.
    if preview[1] < monotonic() or not ctx.is_owner(q.from_user.id):
        return S.build_failed("Подтверждение устарело. Открой карточку ещё раз.")
    ctx.public_release_preview = None
    if not matches:
        return S.build_failed("Файл сборки изменился или недоступен. Открой карточку ещё раз.")
    con = ctx.accounts.con
    with tx(con):
        b = builds.pinned(con, builds.platform_of(tag), "beta", tag)
        if not b or (b.id, b.sha256) != (build_id, digest):
            return S.build_failed("Сборка изменилась. Открой карточку беты ещё раз.")
        return _promote_checked(ctx, q, build_id, "release")


def _bulk_candidates(ctx) -> tuple[builds.Build, ...]:
    con = ctx.accounts.con
    candidates = []
    for platform in PLATFORMS:
        newest = con.execute("SELECT id FROM builds WHERE platform=? AND channel='beta' "
                             "ORDER BY published_at DESC, id DESC LIMIT 1", (platform,)).fetchone()
        b = builds.get(con, newest[0]) if newest else None
        if not b or b.revoked or b.removed or builds.is_paused(con, b.id):
            raise builds.BuildError("no_build")
        selected = builds.selected_id(con, platform, "beta")
        dev = builds.selected_id(con, platform, "dev")
        chosen = builds.get(con, dev) if dev is not None else None
        if (selected is not None and selected != b.id) or (dev is not None and
                (chosen is None or chosen.tag != b.tag or chosen.revoked or chosen.removed
                 or builds.is_paused(con, chosen.id))):
            raise builds.BuildError("bad_target")
        existing = builds.pinned(con, platform, "release", b.tag, any_state=True)
        if existing and (existing.revoked or existing.removed or builds.is_paused(con, existing.id)
                         or existing.sha256 != b.sha256 or not builds.visible_to(existing, None, con)):
            raise builds.BuildError("bad_target")
        pinned_id = builds.selected_id(con, platform, "release")
        if pinned_id is not None and (existing is None or pinned_id != existing.id):
            raise builds.BuildError("bad_target")
        public = builds.current(con, platform, "release")
        if public and public.tag != b.tag and public.published_at >= b.published_at:
            raise builds.BuildError("bad_target")
        builds.check_inbox_artifact(con, b, required=True)
        candidates.append(b)
    if len({b.display_version for b in candidates}) != 1:
        raise builds.BuildError("bad_target")
    return tuple(candidates)


async def _bulk_verify(ctx, rows):
    if ctx.github is None:
        raise builds.BuildError("github")
    async with asyncio.timeout(90):
        for b in rows:
            if not await _package_matches(ctx, "beta", b.tag, b.sha256):
                raise builds.BuildError("no_file")
            if builds.pinned(ctx.accounts.con, b.platform, "release", b.tag):
                if not await _package_matches(ctx, "release", b.tag, b.sha256):
                    raise builds.BuildError("no_file")
        main = await ctx.github.candidate_train(rows)
    return main


def _bulk_error(err):
    return S.build_failed("Нужны четыре актуальные подписанные сборки одной версии в бете. "
                          + MESSAGES.get(getattr(err, "code", "github"), "Проверка не прошла."))


async def _confirm_bulk_release(ctx, q):
    action = ctx.build_action
    try:
        rows = _bulk_candidates(ctx)
        main = await _bulk_verify(ctx, rows)
        if ctx.build_action is not action or not ctx.is_owner(q.from_user.id):
            return None
        if _bulk_candidates(ctx) != rows:
            raise builds.BuildError("bad_target")
        if not _bulk_packages_now(ctx, rows):
            raise builds.BuildError("no_file")
    except (TimeoutError, builds.BuildError, OSError, UnicodeError, KeyError, TypeError, ValueError) as err:
        return _bulk_error(err)
    token = secrets.token_urlsafe(12)
    ctx.bulk_release_preview = (token, monotonic() + 300, rows, main)
    return S.bulk_release_confirm(rows, token)


async def _bulk_release_confirmed(ctx, q, token):
    preview = getattr(ctx, "bulk_release_preview", None)
    if not preview or preview[0] != token or preview[1] < monotonic():
        return S.build_failed("Подтверждение устарело. Открой выпуск сборок ещё раз.")
    action = ctx.build_action
    _, expiry, rows, main = preview
    try:
        if _bulk_candidates(ctx) != rows or await _bulk_verify(ctx, rows) != main:
            raise builds.BuildError("bad_target")
    except (TimeoutError, builds.BuildError, OSError, UnicodeError, KeyError, TypeError, ValueError) as err:
        if ctx.bulk_release_preview is preview:
            ctx.bulk_release_preview = None
        return _bulk_error(err)
    if ctx.bulk_release_preview is not preview or ctx.build_action is not action:
        return None
    ctx.bulk_release_preview = None  # one-shot even after a partial failure
    if expiry < monotonic() or not ctx.is_owner(q.from_user.id):
        return S.build_failed("Подтверждение устарело. Открой выпуск сборок ещё раз.")
    if not _bulk_packages_now(ctx, rows):
        return _bulk_error(builds.BuildError("no_file"))
    con, who = ctx.accounts.con, f"telegram:{q.from_user.id}"
    results = []
    for b in rows:
        try:
            with tx(con):
                if _bulk_candidates(ctx) != rows:
                    raise builds.BuildError("bad_target")
                if not _bulk_packages_now(ctx, (b,)):
                    raise builds.BuildError("no_file")
                existing = builds.pinned(con, b.platform, "release", b.tag)
                if existing:
                    results.append((b, "Уже выпущена"))
                    continue
                builds.promote(con, ctx.settings.data_dir, b.id, who, "release", prune_after=False)
                admin_users.audit(con, who, "promote_build", b.tag, channel="release", to="release",
                                  version=b.version, via="bot", bulk=True)
            # Cleanup is after the public row and its audit commit. Never roll back
            # a successful promotion because old-package retention failed.
            try:
                builds.prune(con, ctx.settings.data_dir, b.platform, "release", published_tag=b.tag)
            except (OSError, sqlite3.Error):
                results.append((b, "Выпущена (очистка старых файлов не завершена)"))
            else:
                results.append((b, "Выпущена"))
        except (builds.BuildError, OSError, sqlite3.Error) as err:
            results.append((b, "Не выпущена: " + MESSAGES.get(getattr(err, "code", "no_file"), "Ошибка файла.")))
    return S.bulk_release_result(results)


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
    return b if (b is not None and b.channel == "release" and not b.revoked and not b.removed
                 and not builds.is_paused(ctx.accounts.con, b.id)) else None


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


def _cast_snapshot(ctx, b, only_deep):
    ids, who = _cast_plan(ctx, b, only_deep)
    recipients = tuple(people.recipients(ctx.accounts.con, ids))
    return ids, who, (b.tag, b.sha256, b.audience, b.rollout, b.deep, who, people.build_html(b), recipients)


def _cast_confirm(ctx, arg: str, only_deep: bool = False) -> S.Screen:
    b = _cast_target(ctx, arg)
    if b is None:
        return S.build_failed(NOT_CASTABLE)
    _, who, state = _cast_snapshot(ctx, b, only_deep)
    token = secrets.token_urlsafe(12)
    ctx.build_cast_preview = (token, monotonic() + 300, b.id, only_deep, state)
    return S.build_cast_confirm(b, len(state[-1]), "deep" if only_deep else who, token)


def _cast(ctx, q, token: str) -> S.Screen:
    preview = getattr(ctx, "build_cast_preview", None)
    if not preview or preview[0] != token or preview[1] < monotonic():
        return S.build_failed("Подтверждение устарело. Открой карточку сборки ещё раз.")
    ctx.build_cast_preview = None
    with tx(ctx.accounts.con):
        b = _cast_target(ctx, str(preview[2]))
        if b is None:
            return S.build_failed(NOT_CASTABLE)
        ids, who, state = _cast_snapshot(ctx, b, preview[3])
        if state != preview[4]:
            return S.build_failed("Сборка или получатели изменились. Проверь новый список перед отправкой.")
        count = people.broadcast(ctx, people.build_html(b), ids)
        admin_users.audit(ctx.accounts.con, f"telegram:{q.from_user.id}", "broadcast", b.tag, recipients=count,
                          audience={"all": "все", "deep": "deep", "people": "люди"}[who], via="bot")
    return S.build_cast_done(count)


def _tester_ids(con):
    return [(r["id"], r["login"]) for r in con.execute(
        "SELECT id, login FROM users WHERE beta=1 AND banned=0 ORDER BY lower(login),id")]


def _confirm_testers(ctx, b):
    con = ctx.accounts.con
    if b.published_by == "ci" or builds.selected_id(con, b.platform, "dev") != b.id:
        return S.build_failed("Личный выбор уже изменился. Открой «Только мне» и выбери сборку заново.")
    testers = _tester_ids(con)
    if not testers:
        return S.build_failed("Список тестеров пуст. Добавь аккаунт командой /beta логин. Никому не выдано.")
    token = secrets.token_urlsafe(12)
    ctx.private_beta_preview = (token, monotonic() + 300, b.tag, b.sha256, testers)
    names = ", ".join("@" + h(login) for _, login in testers[:20])
    if len(testers) > 20:
        names += f" и ещё {len(testers) - 20}"
    return S.Screen(html=f"{e('versions')} <b>Выдать закрытую бету?</b>\n" + S.quote(
        f"<code>{h(b.tag)}</code>. Назначенные тестеры ({len(testers)}): {names}. "
        "Подписчики вне этого списка и обычные пользователи эту сборку не получат."),
        kb=[[S.Btn("Выдать этим тестерам", "versions", f"bld:private:{token}")],
            [S.Btn("Отмена", "back", f"bld:br:{b.platform}:beta:0")]])


async def _grant_testers(ctx, q, token):
    preview = getattr(ctx, "private_beta_preview", None)
    if not preview or preview[0] != token or preview[1] < monotonic():
        return S.build_failed("Подтверждение устарело. Открой карточку сборки ещё раз.")
    _, _, tag, digest, snapshot = preview
    matches = await _package_matches(ctx, "dev", tag, digest)
    if ctx.private_beta_preview is not preview:
        return None  # Пока читали пакет, уже открыли другую карточку.
    if preview[1] < monotonic() or not ctx.is_owner(q.from_user.id):
        return S.build_failed("Подтверждение устарело. Открой карточку ещё раз.")
    ctx.private_beta_preview = None
    if not matches:
        return S.build_failed("Файл сборки изменился или недоступен. Открой карточку ещё раз.")
    con = ctx.accounts.con
    with tx(con):
        b = builds.pinned(con, builds.platform_of(tag), "dev", tag)
        if (not b or b.sha256 != digest or b.published_by == "ci"
                or builds.selected_id(con, b.platform, "dev") != b.id or _tester_ids(con) != snapshot):
            return S.build_failed("Сборка или список тестеров изменились. Проверь новый состав перед выдачей.")
        return _promote_checked(ctx, q, b.id, "beta", testers=[uid for uid, _ in snapshot])


def _review_beta(ctx, tag):
    b = builds.pinned(ctx.accounts.con, builds.platform_of(tag), "beta", tag)
    if not b:
        return S.build_failed("Эта сборка недоступна в закрытой бете.")
    if subscriber_beta.is_published(ctx.accounts.con, b):
        return _branch(ctx, b.platform, "beta", 0)
    token = secrets.token_urlsafe(12)
    ctx.subscriber_beta_preview = (token, monotonic() + 300, b.id, b.tag, b.sha256)
    return S.subscriber_beta_confirm(b, token)


def _accept_review(ctx, q, token):
    preview = getattr(ctx, "subscriber_beta_preview", None)
    if not preview or preview[0] != token or preview[1] < monotonic():
        return S.build_failed("Подтверждение устарело. Открой карточку беты ещё раз.")
    ctx.subscriber_beta_preview = None
    try:
        b = subscriber_beta.publish_subscriber_beta(ctx.accounts.con, preview[2], f"telegram:{q.from_user.id}",
                                                    expected_tag=preview[3], expected_sha256=preview[4])
    except builds.BuildError as err:
        return S.build_failed(MESSAGES.get(err.code, err.code))
    return S.Screen(html=f"{e('ok')} <b>Бета для подписчиков открыта</b>\n" + S.quote(
        f"<code>{h(b.tag)}</code>. Стабильный релиз и сайт не изменились."),
        kb=[[S.Btn("К бете", "versions", f"bld:br:{b.platform}:beta:0")]])


def _revoke_beta(ctx, q, login: str) -> S.Screen:
    try:
        build_access.grant_beta(ctx.accounts.con, login, False, f"telegram:{q.from_user.id}")
    except builds.BuildError as err:
        return _testers(ctx, f"{e('warning')} {h(MESSAGES.get(err.code, err.code))}")
    return _testers(ctx, f"{e('ok')} Бета у @{h(login)} убрана.")


def _begin_build_action(ctx, act=""):
    """Новый экран владельца отменяет незавершённый выбор и старые подтверждения."""
    ctx.build_action = object()
    if act != "send2":
        ctx.build_cast_preview = None
    if act != "private":
        ctx.private_beta_preview = None
    if act != "accept":
        ctx.subscriber_beta_preview = None
    if act != "publish2":
        ctx.public_release_preview = None
    if act != "publishall":
        ctx.bulk_release_preview = None
    return ctx.build_action


@router.message(Command("builds"), F.chat.type == "private")
async def cmd_builds(msg: Message, ctx):
    if not ctx.is_owner(msg.from_user.id):
        return
    _begin_build_action(ctx)
    await ctx.shower.send(msg.chat.id, _home(ctx))


@router.message(Command("beta"), F.chat.type == "private")
async def cmd_beta(msg: Message, command: CommandObject, ctx):
    """`/beta логин` — выдать бету; без логина — список тестеров."""
    if not ctx.is_owner(msg.from_user.id):
        return
    _begin_build_action(ctx)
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


@router.callback_query(F.data.startswith("bld:"))
async def bld_button(q: CallbackQuery, ctx):
    if (not ctx.is_owner(q.from_user.id) or q.message is None
            or q.message.chat.id != q.from_user.id):
        return await q.answer("Только для владельца", show_alert=True)
    act, _, arg = (q.data or "")[4:].partition(":")
    if (act == "self" and builds.TAG_RE.fullmatch(arg)
            and builds.platform_of(arg) in getattr(ctx, "self_build_imports", ())):
        return await q.answer("Уже выбираю сборку этой платформы. Дождись результата.", show_alert=True)
    # Последний переход владельца заменяет прежнюю карточку даже при задержке ответа Telegram.
    action = _begin_build_action(ctx, act)
    await q.answer()
    if ctx.build_action is not action or not ctx.is_owner(q.from_user.id):
        return

    async def edit(screen):
        if screen is not None and ctx.build_action is action and ctx.is_owner(q.from_user.id):
            return await ctx.shower.edit(q.message, screen)

    if act == "publish2":
        return await edit(await _release_confirmed(ctx, q, arg))
    if act == "releaseall":
        return await edit(await _confirm_bulk_release(ctx, q))
    if act == "publishall":
        return await edit(await _bulk_release_confirmed(ctx, q, arg))
    if act == "mine" and arg in PLATFORMS:
        return await edit(_personal(ctx, arg))
    if act == "private":
        return await edit(await _grant_testers(ctx, q, arg))
    if act == "review" and builds.TAG_RE.fullmatch(arg):
        return await edit(_review_beta(ctx, arg))
    if act == "accept":
        return await edit(_accept_review(ctx, q, arg))
    if act in ("in", "ir"):
        platform, _, page = arg.partition(":")
        if platform in PLATFORMS and page.isascii() and page.isdigit() and len(page) <= 7 and int(page) > 0:
            return await edit(await _inbox(ctx, platform, int(page), refresh=act == "ir"))
        return
    if act == "self" and builds.TAG_RE.fullmatch(arg):
        return await edit(await _choose(ctx, q, arg))
    if (screen := _db_screen(ctx, act, arg)) is not None:
        return await edit(screen)
    if act in ("gh", "fresh", "pub", "del", "rev", "tobeta", "prom", "deep", "open"):
        # Old Telegram keyboards may outlive both the release and its numeric SQLite id.
        # Never publish, widen an audience, or delete from these buttons.
        if arg in PLATFORMS:
            return await edit(await _inbox(ctx, arg, 1))
        if builds.TAG_RE.fullmatch(arg):
            return await edit(await _inbox(ctx, builds.platform_of(arg), 1))
        return await edit(_home(ctx))
    if act == "d2" and builds.TAG_RE.fullmatch(arg):
        return await edit(_branch(ctx, builds.platform_of(arg), "beta", 0))
    if act in ("b2", "r2", "o2") and builds.TAG_RE.fullmatch(arg):
        channel = "dev" if act == "b2" else "release" if act == "o2" else "beta"
        source = builds.pinned(ctx.accounts.con, builds.platform_of(arg), channel, arg)
        if not source:
            return await edit(S.build_failed("Сборка не найдена в исходном канале или недоступна."))
        if act == "o2":
            return await edit(_open(ctx, q, source.id))
        if act == "b2":
            return await edit(_confirm_testers(ctx, source))
        return await edit(_confirm_release(ctx, source))
    if act in ("cast", "castd"):
        return await edit(_cast_confirm(ctx, arg, only_deep=act == "castd"))
    if act in ("castok", "castdok"):
        return await edit(_cast_confirm(ctx, arg, only_deep=act == "castdok"))
    if act == "send2":
        return await edit(_cast(ctx, q, arg))
    if act == "tstx":
        return await edit(_revoke_beta(ctx, q, arg))
    return None
