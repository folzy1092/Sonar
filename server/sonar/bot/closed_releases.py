"""Закрытые кандидаты для owner-only кнопки. Сетевой адаптер в боевой Ctx не подключён."""
from __future__ import annotations

import hashlib
import logging
import secrets
import stat
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Protocol

from .. import builds
from ..admin import users as admin_users
from ..admin.web import MESSAGES
from ..release_candidates import MainRunProof, StagedCandidate, select_for_owner
from . import screens as S
from .emoji import h

log = logging.getLogger("sonar.closed_releases")
REVIEW_EXPIRED = "Этот список больше не действует. Открой сборки снова."
USE_CLOSED = "Для выпуска открой «Сборки» и выбери проверенные кандидаты с main."
DEEP_BLOCKED = "Выпуск только для Deep в закрытом режиме пока недоступен. Сборка не выпущена."
SOURCE_UNAVAILABLE = "Закрытый источник сборок недоступен. Публичные релизы не использованы."
NO_CANDIDATES = "Нет новых проверенных кандидатов для текущего main."
_TTL = 300
_MAX_REVIEWS = 24


@dataclass(frozen=True)
class Snapshot:
    main_sha: str | None
    candidates: tuple[StagedCandidate, ...]
    proofs: tuple[MainRunProof, ...]


class ClosedSource(Protocol):
    """Адаптер отдельно подтверждает ref, run и подписанное происхождение файлов."""

    async def snapshot(self) -> Snapshot: ...
    async def read(self, storage_id: str, name: str, dest: Path, *, limit: int) -> None: ...


@dataclass(frozen=True)
class _Review:
    binding: tuple[int, int, int]
    deadline: float
    platform: str
    candidates: tuple[StagedCandidate, ...]
    source: ClosedSource


class ClosedReleases:
    def __init__(self, source: ClosedSource, clock: Callable[[], float] = time.monotonic):
        self.source = source
        self.clock = clock
        self.reviews: dict[str, _Review] = {}
        self.active: dict[tuple[int, int, int], _Review] = {}

    async def current(self, ctx, platform: str, source: ClosedSource,
                      check: Callable[[], None]) -> tuple[StagedCandidate, ...]:
        check()
        try:
            snapshot = await source.snapshot()
        except Exception as error:
            check()
            log.warning("Закрытые кандидаты: источник не ответил (%s)", type(error).__name__)
            raise builds.BuildError("closed_source") from None
        check()
        try:
            # Строка без файла (например, после prune) всё ещё хранит факт выпуска и ограничения аудитории.
            seen = frozenset(tag for (tag,) in ctx.accounts.con.execute("SELECT tag FROM builds WHERE channel = 'release'"))
            selected = select_for_owner(snapshot.candidates, snapshot.proofs, approved_main_sha=snapshot.main_sha,
                                        published_tags=seen, enabled=True)
        except Exception as error:
            log.warning("Закрытые кандидаты: некорректный список (%s)", type(error).__name__)
            raise builds.BuildError("closed_source") from None
        return tuple(candidate for candidate in (selected or ()) if not platform or candidate.platform == platform)

    def invalidate(self, binding: tuple[int, int, int]) -> None:
        now = self.clock()
        self.reviews = {key: r for key, r in self.reviews.items() if r.deadline > now and r.binding != binding}
        self.active = {key: r for key, r in self.active.items() if r.deadline > now and key != binding}

    def offer(self, binding: tuple[int, int, int], platform: str, candidates: tuple[StagedCandidate, ...],
              source: ClosedSource) -> str:
        self.invalidate(binding)
        while len(self.reviews) >= _MAX_REVIEWS:
            self.reviews.pop(next(iter(self.reviews)))
        key = secrets.token_urlsafe(16)
        self.reviews[key] = _Review(binding, self.clock() + _TTL, platform, candidates, source)
        return key

    def consume(self, binding: tuple[int, int, int], key: str) -> _Review | None:
        review = self.reviews.get(key)
        if review is None or review.binding != binding:
            return None
        self.reviews.pop(key)
        if self.clock() >= review.deadline:
            return None
        self.active[binding] = review
        return review

    def finish(self, review: _Review) -> None:
        if self.active.get(review.binding) is review:
            self.active.pop(review.binding)


class _Assets:
    """Узкий source для существующего валидатора сборки: только имена из frozen fingerprint."""

    def __init__(self, source: ClosedSource, candidate: StagedCandidate, check: Callable[[], None]):
        self.source = source
        self.candidate = candidate
        self.check = check
        self.by_handle = {f"closed:{item.name}": item for item in candidate.fingerprints}

    async def release(self, tag: str) -> dict:
        self.check()
        c = self.candidate
        if tag != c.tag:
            raise builds.BuildError("closed_stale")
        number = c.run_number if c.platform == "windows" else int(c.tag.rsplit("-", 1)[1])
        title = f"Sonar {c.version} для Windows (сборка {number})" if c.platform == "windows" else f"Sonar {c.version} ({number})"
        created = datetime.fromtimestamp(c.published_at // 1000, tz=timezone.utc).replace(
            microsecond=c.published_at % 1000 * 1000
        ).isoformat()
        return {"tag_name": tag, "name": title, "published_at": created, "assets": [
            {"name": item.name, "size": item.size, "url": handle} for handle, item in self.by_handle.items()
        ]}

    async def download(self, url: str, dest: Path, limit: int = builds.MAX_BYTES) -> tuple[int, str]:
        self.check()
        item = self.by_handle.get(url)
        if item is None or item.size > limit:
            raise builds.BuildError("invalid_artifact_signature")
        try:
            await self.source.read(self.candidate.storage_id, item.name, dest, limit=item.size)
            self.check()
            info = dest.lstat()
            if not stat.S_ISREG(info.st_mode) or info.st_size != item.size:
                raise builds.BuildError("invalid_artifact_signature")
            with dest.open("rb") as binary:
                digest = hashlib.file_digest(binary, "sha256").hexdigest()
        except builds.BuildError:
            raise
        except Exception as error:
            self.check()
            log.warning("Закрытый файл сборки недоступен (%s)", type(error).__name__)
            raise builds.BuildError("closed_source") from None
        if digest != item.sha256:
            raise builds.BuildError("invalid_artifact_signature")
        return item.size, digest


def _binding(q) -> tuple[int, int, int] | None:
    message = q.message
    chat = getattr(message, "chat", None)
    if getattr(chat, "type", None) != "private" or chat.id != q.from_user.id:
        return None
    if not getattr(message, "message_id", None):
        return None
    return q.from_user.id, chat.id, message.message_id


def _message(error: builds.BuildError) -> str:
    return {"closed_source": SOURCE_UNAVAILABLE, "closed_stale": REVIEW_EXPIRED}.get(
        error.code, MESSAGES.get(error.code, "Не удалось выпустить сборку.")
    )


def _require(ctx, q, controller: ClosedReleases, source: ClosedSource, binding: tuple[int, int, int],
             review: _Review | None = None) -> None:
    if (not ctx.settings.bot_closed_candidates_enabled or _binding(q) != binding or not ctx.is_owner(binding[0])
            or ctx.closed_releases is not controller or controller.source is not source):
        raise builds.BuildError("closed_stale")
    if review is not None and (review.source is not source or controller.active.get(binding) is not review
                               or controller.clock() >= review.deadline):
        raise builds.BuildError("closed_stale")


async def _publish(controller: ClosedReleases, ctx, q, candidate: StagedCandidate, review: _Review) -> builds.Build:
    con = ctx.accounts.con
    source = review.source

    def check() -> None:
        _require(ctx, q, controller, source, review.binding, review)

    async def still_current() -> None:
        # current проверяет полномочия заново после await; между последним check и коммитом нет await.
        if candidate not in await controller.current(ctx, candidate.platform, source, check):
            raise builds.BuildError("closed_stale")
        for channel in builds.CHANNELS:
            existing = builds.pinned(con, candidate.platform, channel, candidate.tag, any_state=True)
            if existing is not None and builds.is_paused(con, existing.id):
                raise builds.BuildError("paused")
        check()

    who = f"telegram:{review.binding[0]}"
    await still_current()
    check()
    assets = _Assets(source, candidate, check)
    b = await builds.publish(con, ctx.settings.data_dir, assets, candidate.tag, "release",
                             builds.ci_notes(await assets.release(candidate.tag)), who,
                             require_signed=True, before_commit=still_current)
    admin_users.audit(con, who, "publish_build", b.tag, channel=b.channel, version=b.version, size=b.size,
                      sha256=b.sha256, via="bot", source="closed", head_sha=candidate.head_sha,
                      run_id=candidate.run_id, run_attempt=candidate.run_attempt)
    return b


def _preview(candidates: tuple[StagedCandidate, ...], key: str) -> S.Screen:
    lines = [f"<code>{h(c.tag)}</code> · {h(c.head_sha[:10])}" for c in candidates]
    return S.Screen(
        html="<b>Закрытые сборки с main</b>\n" + "\n".join(lines) + "\nДля всех. Выпуск только для Deep пока недоступен.",
        kb=[[S.Btn(f"Опубликовать последние сборки ({len(candidates)})", "download", f"bld:closed:{key}", style="success")],
            [S.Btn("К сборкам", "back", "bld:list")]],
    )


async def button(ctx, q, edit, act: str, arg: str):
    binding = _binding(q)
    if binding is None:
        return await edit(S.build_failed("Открой сборки в личном чате с ботом."))
    controller = getattr(ctx, "closed_releases", None)
    if controller is None:
        return await edit(S.build_failed(SOURCE_UNAVAILABLE))
    source = controller.source
    if act == "gh":
        platform = arg if arg in builds.FILES else ""

        def check() -> None:
            _require(ctx, q, controller, source, binding)

        try:
            check()
            controller.invalidate(binding)
            candidates = await controller.current(ctx, platform, source, check)
            check()
        except builds.BuildError as error:
            return await edit(S.build_failed(_message(error)))
        if not candidates:
            return await edit(S.build_failed(NO_CANDIDATES))
        return await edit(_preview(candidates, controller.offer(binding, platform, candidates, source)))
    if act != "closed":
        return await edit(S.build_failed(REVIEW_EXPIRED))  # старые fresh/pub callback не являются подтверждением
    review = controller.consume(binding, arg)
    if review is None:
        return await edit(S.build_failed(REVIEW_EXPIRED))

    def check() -> None:
        _require(ctx, q, controller, source, binding, review)

    try:
        try:
            if await controller.current(ctx, review.platform, source, check) != review.candidates:
                raise builds.BuildError("closed_stale")
            check()
        except builds.BuildError as error:
            return await edit(S.build_failed(_message(error)))
        done, failed = [], []
        for candidate in review.candidates:
            try:
                check()
                await edit(S.build_publishing(candidate.tag))
                check()
                done.append(await _publish(controller, ctx, q, candidate, review))
            except builds.BuildError as error:
                failed.append((candidate.tag, _message(error)))
                if error.code == "closed_stale":
                    break
        return await edit(S.builds_fresh_done(done, failed))
    finally:
        controller.finish(review)
