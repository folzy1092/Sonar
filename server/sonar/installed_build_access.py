"""Доступ к уже установленному официальному клиенту, независимо от выбранной ленты обновлений.

Результат — текущий персональный ответ по HTTPS, не документ, разрешающий доступ к другим API.
Старые клиенты не используют этот маршрут. Неизвестный тег не считается публичным релизом.
"""
from __future__ import annotations

import re
import sqlite3

from . import builds, subs, subscriber_beta
from .accounts import User

PRIVATE_TTL_MS = 5 * 60_000
PRIVATE_OFFLINE_TTL_MS = 60 * 60_000
_NUMBER = re.compile(r"[1-9][0-9]{0,8}")


def is_owner(user: User | None, owner_tg_id: int | None) -> bool:
    return bool(owner_tg_id and user is not None and user.tg_id == owner_tg_id)


def identity(platform: str, build: str, tag: str | None) -> tuple[int, str] | None:
    if platform not in builds.FILES or not _NUMBER.fullmatch(build):
        return None
    if platform not in builds.DESKTOP:
        wanted = f"{platform}-build-{build}"
        return (int(build), wanted) if tag in (None, wanted) else None
    if not tag or not builds.TAG_RE.fullmatch(tag) or not tag.startswith(f"{platform}-v"):
        return None
    return (int(build), tag) if builds.windows_display_parts(tag.removeprefix(f"{platform}-v"))[1] == int(build) else None


def decide(con: sqlite3.Connection, platform: str, number: int, tag: str, user: User | None,
           *, owner_tg_id: int | None, now: int) -> dict:
    def verdict(reason: str, channel=None, until=None, offline_until=None) -> dict:
        return {"platform": platform, "build": number, "tag": tag, "allowed": channel is not None,
                "reason": reason, "channel": channel, "valid_until_ms": until,
                "offline_until_ms": offline_until, "fallback_channel": "release"}

    # История выдачи всем переживает удаление строки/файла. Пауза распространения не отзывает обычное приложение.
    history = {r[0] for r in con.execute("SELECT sha256 FROM public_build_history WHERE platform=? AND tag=?",
                                        (platform, tag))}
    rows = con.execute(f"SELECT {builds.COLUMNS} FROM builds WHERE platform=? AND tag=?",
                       (platform, tag)).fetchall()
    # Нельзя приравнивать другой файл к опубликованному только по одному и тому же тегу.
    if len(history | {r["sha256"] for r in rows}) > 1:
        return verdict("unavailable")
    if history:
        return verdict("public", "release")

    owner = is_owner(user, owner_tg_id)
    grants = []
    for row in rows:
        b = builds._row(row)
        if (b.channel not in builds.CHANNELS or b.display_build != number or b.revoked or not b.published_by
                or b.published_by == "ci" or builds.is_paused(con, b.id)):
            continue
        if b.channel == "release" and row["audience_json"] is None:  # Нет подтверждённой публичной записи выше.
            continue
        if row["audience_json"] is not None and not (b.audience or b.deep or b.rollout is not None):
            continue
        grants.append(b)
    if not grants:
        return verdict("unpublished" if not rows else "unavailable")
    if user is None:
        return verdict("sign_in_required")
    role = con.execute("SELECT beta, banned FROM users WHERE id=?", (user.id,)).fetchone()
    if not role or role["banned"]:
        return verdict("access_denied")
    deep = subs.effective(con, user.id, now)
    for b in sorted(grants, key=lambda x: builds.RANK[x.channel]):
        if b.channel == "dev" and not owner:
            continue
        needs_deep = False
        if b.channel == "beta":
            tester = (owner or role["beta"]) and builds.visible_to(b, user.id)
            if not tester:
                # Отдельная выдача подписчикам: только после проверки именно этого файла.
                # Для именной/Deep-аудитории частной беты сохраняем её исходное правило доступа.
                via_test_deep = bool((owner or role["beta"]) and b.deep)
                if deep is None or not (via_test_deep or subscriber_beta.is_published(con, b)):
                    continue
                needs_deep = True
        elif not builds.visible_to(b, user.id):
            if not b.deep or deep is None:
                continue
            needs_deep = True
        until = now + PRIVATE_TTL_MS
        offline_until = now + PRIVATE_OFFLINE_TTL_MS
        if needs_deep:
            until = min(until, deep.ends_at)
            offline_until = min(offline_until, deep.ends_at)
        return verdict("entitled", b.channel, until, offline_until)
    return verdict("access_denied")
