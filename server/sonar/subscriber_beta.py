"""Бета подписчикам — отдельное подтверждение конкретной сборки; не выдаёт пользователю право тестера."""
from __future__ import annotations

import sqlite3

from . import builds
from .db import now_ms, tx


def is_published(con: sqlite3.Connection, b: builds.Build) -> bool:
    return b.channel == "beta" and con.execute(
        "SELECT 1 FROM subscriber_beta_publications WHERE build_id=? AND platform=? AND tag=? AND sha256=?",
        (b.id, b.platform, b.tag, b.sha256)).fetchone() is not None


def publish_subscriber_beta(con: sqlite3.Connection, beta_build_id: int, admin: str, *,
                            expected_tag: str, expected_sha256: str) -> builds.Build:
    """Вызывается после решения владельца на защищённом входе; не выдаёт себя за одобрение другого человека."""
    from .admin import users
    with tx(con):
        b = builds.get(con, beta_build_id)
        if b is None or b.revoked or b.removed:
            raise builds.BuildError("no_build")
        if builds.is_paused(con, b.id):
            raise builds.BuildError("paused")
        if (b.channel != "beta" or b.published_by == "ci" or (b.tag, b.sha256) != (expected_tag, expected_sha256)):
            raise builds.BuildError("bad_target")
        if not is_published(con, b):
            con.execute("INSERT INTO subscriber_beta_publications(build_id,platform,tag,sha256,reviewed_at,reviewed_by)"
                        " VALUES(?,?,?,?,?,?) ON CONFLICT(build_id) DO UPDATE SET platform=excluded.platform,"
                        "tag=excluded.tag,sha256=excluded.sha256,reviewed_at=excluded.reviewed_at,reviewed_by=excluded.reviewed_by",
                        (b.id, b.platform, b.tag, b.sha256, now_ms(), admin))
            users.audit(con, admin, "publish_subscriber_beta", b.tag, platform=b.platform, sha256=b.sha256)
    return b


def newest(con: sqlite3.Connection, platform: str) -> builds.Build | None:
    """Не используем latest/candidate ленту тестеров. Возвращаем ровно проверенный и ещё не снятый файл."""
    row = con.execute(
        "SELECT b.id FROM subscriber_beta_publications p JOIN builds b ON b.id=p.build_id AND b.tag=p.tag"
        " AND b.platform=p.platform AND b.sha256=p.sha256 WHERE b.platform=? AND b.channel='beta' AND b.revoked=0"
        " AND b.file!='' AND NOT EXISTS (SELECT 1 FROM build_pauses z WHERE z.build_id=b.id AND z.resumed_at IS NULL)"
        " ORDER BY b.published_at DESC, b.id DESC LIMIT 1", (platform,)).fetchone()
    return builds.get(con, row[0]) if row else None
