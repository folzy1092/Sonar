"""One free opt-in entry per linked Telegram account and Sonar user; no billing or automatic grants."""
from __future__ import annotations

import secrets

from .admin.users import audit
from .db import now_ms, tx


class DrawError(ValueError):
    """Safe, actionable message for the bot."""


def one(con, gid):
    row = con.execute("SELECT * FROM giveaways WHERE id=?", (gid,)).fetchone()
    if not row:
        raise DrawError("Розыгрыш не найден.")
    return row


def create(con, prize, places, days, hours):
    if (not 1 <= places <= 25 or not 1 <= days <= 366 or not 1 <= hours <= 24 * 90
            or not 1 <= len(prize) <= 64 or not prize.isprintable()):
        raise DrawError("Проверь параметры: 1–25 победителей, 1–366 дней, 1–2160 часов, название до 64 знаков.")
    return con.execute("INSERT INTO giveaways(prize,places,days,ends_at) VALUES (?,?,?,?)",
                       (prize, places, days, now_ms() + hours * 3600000)).lastrowid


def open_draw(con, gid, channel_id, handle):
    if not con.execute("UPDATE giveaways SET state='open',channel_id=?,channel_handle=? WHERE id=? "
                       "AND state='draft' AND ends_at>?", (channel_id, handle, gid, now_ms())).rowcount:
        raise DrawError("Уже открыт или срок истек. Открой актуальную карточку.")


def linked(con, uid, tg):
    return con.execute("SELECT 1 FROM users WHERE id=? AND tg_id=? AND banned=0", (uid, tg)).fetchone() is not None


def accepting(row):
    if row["state"] != "open" or row["ends_at"] <= now_ms():
        raise DrawError("Прием участников закрыт.")


def enter(con, gid, uid, tg):
    with tx(con):
        accepting(one(con, gid))
        if not linked(con, uid, tg):
            raise DrawError("Сначала привяжи свой Telegram к доступному аккаунту Sonar.")
        if con.execute("SELECT 1 FROM giveaway_entries WHERE draw_id=? AND user_id=? AND tg_id=?",
                       (gid, uid, tg)).fetchone():
            return False
        if not con.execute("INSERT OR IGNORE INTO giveaway_entries VALUES (?,?,?)", (gid, uid, tg)).rowcount:
            raise DrawError("Эта привязка уже участвовала с другим аккаунтом.")
        return True


def close(con, gid):
    # No early finish: the deadline shown to entrants is binding. Closed survives a failed check/restart.
    with tx(con):
        row = one(con, gid)
        if row["state"] == "open" and row["ends_at"] <= now_ms():
            con.execute("UPDATE giveaways SET state='closed' WHERE id=?", (gid,))
        elif row["state"] not in ("closed", "drawn"):
            raise DrawError("Подведение итогов доступно после окончания приема заявок.")


def entrants(con, gid):
    return [(r[0], r[1]) for r in con.execute(
        "SELECT e.user_id,e.tg_id FROM giveaway_entries e JOIN users u ON u.id=e.user_id AND u.tg_id=e.tg_id "
        "WHERE e.draw_id=? AND u.banned=0 ORDER BY e.user_id", (gid,))]


def finalize(con, gid, verified, checked):
    # Never await within an SQLite transaction. Parallel callbacks share exactly one committed result.
    with tx(con):
        row = one(con, gid)
        if row["state"] == "drawn":
            return False
        if row["state"] != "closed":
            raise DrawError("Прием участников еще не закрыт.")
        current = entrants(con, gid)
        if not set(current).issubset(checked):
            # A previously unlinked/banned entrant reappeared during the asynchronous Telegram scan.
            # Do not silently drop them or award a place without their membership check.
            raise DrawError("Привязки изменились во время проверки. Повтори подведение итогов.")
        users = [uid for uid, tg in current if (uid, tg) in verified]
        picked = secrets.SystemRandom().sample(users, min(row["places"], len(users)))
        con.executemany("INSERT INTO giveaway_winners VALUES (?,?,?)",
                        ((gid, i, uid) for i, uid in enumerate(picked, 1)))
        con.execute("UPDATE giveaways SET state='drawn',drawn_at=?,eligible=? WHERE id=?",
                    (now_ms(), len(users), gid))
        audit(con, "owner:telegram", "giveaway_draw", str(gid), eligible=len(users), winners=len(picked),
              method="SystemRandom.sample")
        return True


def winners(con, gid):
    # Match the public /@username lookup: deleted or banned accounts never yield a stale/reassigned profile link.
    return con.execute("SELECT w.place,u.username FROM giveaway_winners w LEFT JOIN users u ON "
                       "w.user_id=u.id AND u.banned=0 WHERE w.draw_id=? ORDER BY w.place", (gid,)).fetchall()


def claim_publication(con, gid):
    return bool(con.execute("UPDATE giveaways SET publication='sending' WHERE id=? AND state='drawn' "
                            "AND publication='none'", (gid,)).rowcount)
