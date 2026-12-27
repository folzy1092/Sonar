"""Друзья (PACK_1 §8 п. 1, API.md «Друзья»): заявки, дружба, блокировка, отношение двух людей, аудитория разделов.

Правила:
- заявку можно отправить, если получатель не закрыл её настройкой `privacy.friend_requests`: `everyone` — все,
  `fof` — только у кого есть общий друг, `nobody` — никто; заблокировавший и заблокированный друг другу не пишут
  (ответ тот же «заявки закрыты» — блокировку не выдаём);
- встречная заявка (он уже просил меня) — сразу дружба;
- отклонённую заявку тот же человек может повторить через `RETRY_AFTER_MS` от отказа, отозванную — через
  `CANCEL_AFTER_MS` от отзыва (иначе «отправил → отозвал» по кругу засыпал бы получателя сообщениями), раньше — `429 too_soon`;
- антиспам: не больше `DAILY_MAX` заявок в сутки (отозванные тоже считаются — строка остаётся) и `PENDING_MAX` ждущих;
- дружба хранится одной строкой на пару (`a < b`), удалить может любой из двоих;
- блокировка снимает дружбу и заявки в обе стороны; заблокированный не видит профиль заблокировавшего (404).
Аудитория раздела профиля (`privacy.<раздел>` = everyone / friends / nobody): `visible()` — общая для профиля,
«Схожести» и всего, что придёт дальше (ЛС, комнаты).
"""
from __future__ import annotations

import asyncio
import json
import secrets
import sqlite3
from dataclasses import dataclass

from . import profile_look
from .db import now_ms, tx

DAY_MS = 86_400_000
DAILY_MAX = 20
PENDING_MAX = 100
RETRY_AFTER_MS = 7 * DAY_MS
CANCEL_AFTER_MS = DAY_MS
FRIENDS_MAX = 1000
EVERYONE, FRIENDS, NOBODY, FOF = "everyone", "friends", "nobody", "fof"


class FriendError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


@dataclass
class Sent:
    """Итог заявки: `request` — новая ждущая (id), `friends` — встречная, сразу дружба."""
    request_id: str | None
    friends: bool
    to_id: str


def pair(a: str, b: str) -> tuple[str, str]:
    return (a, b) if a < b else (b, a)


def setting(con: sqlite3.Connection, user_id: str, key: str, default):
    r = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'setting' AND key = ?",
                    (user_id, key)).fetchone()
    if r is None or r["value_json"] is None:
        return default
    try:
        return json.loads(r["value_json"])
    except ValueError:
        return default


def are_friends(con: sqlite3.Connection, a: str, b: str) -> bool:
    if a == b:
        return False
    x, y = pair(a, b)
    return con.execute("SELECT 1 FROM friends WHERE a = ? AND b = ?", (x, y)).fetchone() is not None


def blocked(con: sqlite3.Connection, by: str, who: str) -> bool:
    return con.execute("SELECT 1 FROM user_blocks WHERE user_id = ? AND blocked_id = ?", (by, who)).fetchone() is not None


def either_blocked(con: sqlite3.Connection, a: str, b: str) -> bool:
    return blocked(con, a, b) or blocked(con, b, a)


def friend_ids(con: sqlite3.Connection, user_id: str) -> list[str]:
    """Друзья без забаненных (забаненный не считается общим другом и не открывает «друзья друзей»)."""
    return [r[0] for r in con.execute(
        "SELECT f.id FROM (SELECT b AS id FROM friends WHERE a = ? UNION SELECT a FROM friends WHERE b = ?) f"
        " JOIN users u ON u.id = f.id WHERE u.banned = 0", (user_id, user_id))]


def friend_count(con: sqlite3.Connection, user_id: str) -> int:
    return con.execute("SELECT COUNT(*) FROM friends WHERE a = ? OR b = ?", (user_id, user_id)).fetchone()[0]


def mutual_count(con: sqlite3.Connection, a: str, b: str) -> int:
    if a == b:
        return 0
    return len(set(friend_ids(con, a)) & set(friend_ids(con, b)))


def audience(value) -> str:
    """Старые значения (bool, `visible`) — как на ПК `audienceOf`: true → все, false → никто."""
    if value is True or value == "visible":
        return EVERYONE
    if value is False:
        return NOBODY
    return value if value in (EVERYONE, FRIENDS, NOBODY) else EVERYONE


def visible(con: sqlite3.Connection, owner_id: str, viewer_id: str | None, value) -> bool:
    """Видит ли `viewer_id` (None — гость) раздел владельца с аудиторией `value`. Свой — всегда."""
    return _visible(owner_id, viewer_id, value, lambda: are_friends(con, owner_id, viewer_id))


def _visible(owner_id: str, viewer_id: str | None, value, is_friend) -> bool:
    if viewer_id == owner_id:
        return True
    return visible_to_other(value, lambda: viewer_id is not None and is_friend())


def visible_to_other(value, is_friend) -> bool:
    """Чужой профиль и предпросмотр используют одну политику без подмены id."""
    a = audience(value)
    return a == EVERYONE or (a == FRIENDS and is_friend())


def user_by_name(con: sqlite3.Connection, username: str, with_banned: bool = False) -> sqlite3.Row:
    """По нику; забаненного — только для снятия дружбы и блокировки (после разбана они иначе вернулись бы сами)."""
    r = con.execute("SELECT id, username, display_name, tg_id FROM users WHERE username = ?" + ("" if with_banned else " AND banned = 0"),
                    (username.strip().removeprefix("@").lower(),)).fetchone()
    if r is None:
        raise FriendError(404, "not_found", "Такого пользователя нет")
    return r


def user_row(con: sqlite3.Connection, user_id: str) -> sqlite3.Row | None:
    return con.execute("SELECT id, username, display_name, tg_id FROM users WHERE id = ?", (user_id,)).fetchone()


def accepts_from(con: sqlite3.Connection, to_id: str, from_id: str) -> bool:
    """Правило `privacy.friend_requests` получателя."""
    rule = setting(con, to_id, "privacy.friend_requests", EVERYONE)
    if rule == NOBODY:
        return False
    if rule == FOF:
        return mutual_count(con, to_id, from_id) > 0
    return True


def send(con: sqlite3.Connection, from_id: str, username: str, now: int | None = None) -> Sent:
    now = now or now_ms()
    to = user_by_name(con, username)
    to_id = to["id"]
    if to_id == from_id:
        raise FriendError(400, "self", "Себя в друзья не добавить")
    if are_friends(con, from_id, to_id):
        raise FriendError(409, "already_friends", "Вы уже друзья")
    if either_blocked(con, from_id, to_id):
        raise FriendError(403, "requests_closed", "Этот человек не принимает заявки")
    with tx(con):
        back = con.execute("SELECT id FROM friend_requests WHERE from_id = ? AND to_id = ? AND state = 'pending'",
                           (to_id, from_id)).fetchone()
        if back is not None:
            _befriend(con, from_id, to_id, now)
            return Sent(None, True, to_id)
        mine = con.execute("SELECT id, state, created_at, answered_at FROM friend_requests WHERE from_id = ? AND to_id = ?",
                           (from_id, to_id)).fetchone()
        if mine is not None and mine["state"] == "pending":
            raise FriendError(409, "already_sent", "Заявка уже отправлена")
        if mine is not None:
            wait = RETRY_AFTER_MS if mine["state"] == "declined" else CANCEL_AFTER_MS
            if now - (mine["answered_at"] or mine["created_at"]) < wait:
                raise FriendError(429, "too_soon", "Недавно уже была заявка — попробуй позже")
        if not accepts_from(con, to_id, from_id):
            raise FriendError(403, "requests_closed", "Этот человек не принимает заявки")
        day = con.execute("SELECT COUNT(*) FROM friend_requests WHERE from_id = ? AND created_at > ?",
                          (from_id, now - DAY_MS)).fetchone()[0]
        if day >= DAILY_MAX:
            raise FriendError(429, "too_many", "Слишком много заявок за сутки — продолжи завтра")
        pending = con.execute("SELECT COUNT(*) FROM friend_requests WHERE from_id = ? AND state = 'pending'",
                              (from_id,)).fetchone()[0]
        if pending >= PENDING_MAX:
            raise FriendError(429, "too_many", "Слишком много ждущих заявок")
        if friend_count(con, from_id) >= FRIENDS_MAX:
            raise FriendError(409, "too_many_friends", "Друзей уже слишком много")
        rid = "fr_" + secrets.token_urlsafe(9)
        con.execute("DELETE FROM friend_requests WHERE from_id = ? AND to_id = ?", (from_id, to_id))
        con.execute("INSERT INTO friend_requests (id, from_id, to_id, state, created_at) VALUES (?,?,?, 'pending', ?)",
                    (rid, from_id, to_id, now))
    return Sent(rid, False, to_id)


def _befriend(con: sqlite3.Connection, a: str, b: str, now: int) -> None:
    if friend_count(con, a) >= FRIENDS_MAX or friend_count(con, b) >= FRIENDS_MAX:
        raise FriendError(409, "too_many_friends", "Друзей уже слишком много")
    x, y = pair(a, b)
    con.execute("INSERT OR IGNORE INTO friends (a, b, since) VALUES (?,?,?)", (x, y, now))
    con.execute("DELETE FROM friend_requests WHERE (from_id = ? AND to_id = ?) OR (from_id = ? AND to_id = ?)", (a, b, b, a))


def _banned(con: sqlite3.Connection, user_id: str) -> bool:
    r = con.execute("SELECT banned FROM users WHERE id = ?", (user_id,)).fetchone()
    return r is None or bool(r["banned"])


def _request(con: sqlite3.Connection, request_id: str) -> sqlite3.Row:
    r = con.execute("SELECT * FROM friend_requests WHERE id = ?", (request_id,)).fetchone()
    if r is None or r["state"] != "pending":
        raise FriendError(404, "not_found", "Заявки нет")
    return r


def accept(con: sqlite3.Connection, user_id: str, request_id: str, now: int | None = None) -> str:
    """Принять входящую; → id того, кто просил."""
    r = _request(con, request_id)
    sender = user_row(con, r["from_id"])
    if r["to_id"] != user_id or sender is None or _banned(con, r["from_id"]):
        raise FriendError(404, "not_found", "Заявки нет")
    with tx(con):
        _befriend(con, r["from_id"], user_id, now or now_ms())
    return r["from_id"]


def decline(con: sqlite3.Connection, user_id: str, request_id: str) -> None:
    """Отклонить входящую (повторить её отправитель сможет через неделю) или отозвать свою исходящую."""
    r = _request(con, request_id)
    now = now_ms()
    if r["to_id"] == user_id:
        con.execute("UPDATE friend_requests SET state = 'declined', answered_at = ? WHERE id = ?", (now, request_id))
    elif r["from_id"] == user_id:
        # строка остаётся: её считает суточный лимит, а повтор тому же человеку — только через сутки
        con.execute("UPDATE friend_requests SET state = 'cancelled', answered_at = ? WHERE id = ?", (now, request_id))
    else:
        raise FriendError(404, "not_found", "Заявки нет")


def remove(con: sqlite3.Connection, user_id: str, username: str) -> None:
    other = user_by_name(con, username, with_banned=True)["id"]
    x, y = pair(user_id, other)
    if con.execute("DELETE FROM friends WHERE a = ? AND b = ?", (x, y)).rowcount == 0:
        raise FriendError(404, "not_friends", "Вы не друзья")


@dataclass
class BlockChange:
    user: str
    other: str
    notify_other: bool
    departures: list[tuple[dict, str]]

    async def publish(self, con: sqlite3.Connection, hub) -> None:
        from . import rooms
        if self.departures:
            await asyncio.gather(*(rooms.publish(hub, room, left=left) for room, left in self.departures))
        # Причину не раскрываем. Постороннему без контакта не отправляем даже имя.
        pairs = [(self.user, self.other)]
        if self.notify_other:
            pairs.append((self.other, self.user))
        events = []
        for target, peer in pairs:
            row = user_row(con, peer)
            if row:
                events.append(hub.to_users([target], {"type": "social.changed", "peer": row["username"]}))
        await asyncio.gather(*events)


def block(con: sqlite3.Connection, user_id: str, username: str, now: int | None = None) -> BlockChange:
    from . import collab, rooms
    with tx(con):
        other = user_by_name(con, username)["id"]
        if other == user_id:
            raise FriendError(400, "self", "Себя не заблокировать")
        x, y = pair(user_id, other)
        inserted = con.execute("INSERT OR IGNORE INTO user_blocks (user_id, blocked_id, created_at) VALUES (?,?,?)",
                               (user_id, other, now or now_ms())).rowcount
        pending = con.execute("SELECT 1 FROM friend_requests WHERE state='pending' AND"
                              " ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?))",
                              (user_id, other, other, user_id)).fetchone()
        was_friend = con.execute("DELETE FROM friends WHERE a = ? AND b = ?", (x, y)).rowcount
        con.execute("DELETE FROM friend_requests WHERE (from_id = ? AND to_id = ?) OR (from_id = ? AND to_id = ?)",
                    (user_id, other, other, user_id))
        had_thread = con.execute(
            "SELECT 1 FROM dm_members a JOIN dm_members b ON a.thread_id=b.thread_id"
            " JOIN dm_threads t ON t.id=a.thread_id WHERE a.user_id=? AND b.user_id=? AND t.room_id IS NULL",
            (user_id, other)).fetchone()
        collab.drop_shared(con, user_id, other)
        departures = rooms.separate_blocked(con, user_id, other)
        return BlockChange(user_id, other, bool(departures or was_friend or pending or (inserted and had_thread)), departures)


def unblock(con: sqlite3.Connection, user_id: str, username: str) -> None:
    other = user_by_name(con, username, with_banned=True)["id"]
    con.execute("DELETE FROM user_blocks WHERE user_id = ? AND blocked_id = ?", (user_id, other))


def relation(con: sqlite3.Connection, viewer_id: str, username: str) -> dict:
    """`none | pending_out | pending_in | friend | self | blocked` (+ `request_id` у заявок, `mutual` — общих друзей)."""
    other = user_by_name(con, username)["id"]
    if other == viewer_id:
        return {"relation": "self", "request_id": None, "mutual": None}
    if blocked(con, viewer_id, other):
        return {"relation": "blocked", "request_id": None, "mutual": None}
    if blocked(con, other, viewer_id):
        # меня заблокировали — для меня его будто нет
        raise FriendError(404, "not_found", "Такого пользователя нет")
    # общих друзей — только если хозяин открыл смотрящему список друзей: иначе по ним вычисляется его круг
    mutual = (mutual_count(con, viewer_id, other)
              if visible(con, other, viewer_id, setting(con, other, "privacy.friends", EVERYONE)) else None)
    if are_friends(con, viewer_id, other):
        return {"relation": "friend", "request_id": None, "mutual": mutual}
    for kind, a, b in (("pending_out", viewer_id, other), ("pending_in", other, viewer_id)):
        r = con.execute("SELECT id FROM friend_requests WHERE from_id = ? AND to_id = ? AND state = 'pending'",
                        (a, b)).fetchone()
        if r is not None:
            return {"relation": kind, "request_id": r["id"], "mutual": mutual}
    return {"relation": "none", "request_id": None, "mutual": mutual,
            "can_request": accepts_from(con, other, viewer_id)}


def member(con: sqlite3.Connection, row: sqlite3.Row) -> dict:
    """`Member` = {username, display_name, avatar_url} — как у совместных плейлистов."""
    from .public_profile import avatar, avatar_url
    return _member_card(row, avatar_url(row["username"], avatar(con, row["id"])))


def _member_card(row: sqlite3.Row, url: str | None) -> dict:
    return {"username": row["username"], "display_name": row["display_name"] or row["username"], "avatar_url": url}


def members(con: sqlite3.Connection, rows: list[sqlite3.Row]) -> list[dict]:
    """Та же карточка Member в том же порядке, по заранее разрешённым строкам."""
    urls = profile_look.avatar_urls(con, {r["id"]: r["username"] for r in rows})
    return [_member_card(r, urls.get(r["id"])) for r in rows]


_LISTING = ("FROM friends f JOIN users u ON u.id = CASE WHEN f.a = ? THEN f.b ELSE f.a END"
            " WHERE (f.a = ? OR f.b = ?) AND u.banned = 0"
            " AND u.id NOT IN (SELECT user_id FROM user_blocks WHERE blocked_id = ?)")


def listing(con: sqlite3.Connection, user_id: str, viewer_id: str | None = None, limit: int = -1) -> list[dict]:
    """Друзья `user_id` (свежие сверху). `viewer_id` — кто смотрит: заблокировавших его не показываем, как и в поиске.
    `limit` — сколько собрать с аватарами (разбор аватара — на каждого, поэтому профилю — только 8)."""
    rows = con.execute(f"SELECT u.id, u.username, u.display_name, f.since {_LISTING} ORDER BY f.since DESC LIMIT ?",
                       (user_id, user_id, user_id, viewer_id or "", limit)).fetchall()
    return [{**card, "since": r["since"]} for r, card in zip(rows, members(con, rows))]


def listing_count(con: sqlite3.Connection, user_id: str, viewer_id: str | None = None) -> int:
    return con.execute(f"SELECT COUNT(*) {_LISTING}", (user_id, user_id, user_id, viewer_id or "")).fetchone()[0]


def requests(con: sqlite3.Connection, user_id: str) -> dict:
    def side(sql: str) -> list[dict]:
        out = []
        for r in con.execute(sql, (user_id,)):
            out.append({"id": r["rid"], "user": member(con, r), "created_at": r["created_at"]})
        return out
    return {
        "incoming": side("SELECT q.id AS rid, q.created_at, u.id, u.username, u.display_name FROM friend_requests q"
                         " JOIN users u ON u.id = q.from_id WHERE q.to_id = ? AND q.state = 'pending' AND u.banned = 0"
                         " ORDER BY q.created_at DESC"),
        "outgoing": side("SELECT q.id AS rid, q.created_at, u.id, u.username, u.display_name FROM friend_requests q"
                         " JOIN users u ON u.id = q.to_id WHERE q.from_id = ? AND q.state = 'pending' AND u.banned = 0"
                         " ORDER BY q.created_at DESC"),
    }


def blocks(con: sqlite3.Connection, user_id: str) -> list[dict]:
    rows = con.execute("SELECT u.id, u.username, u.display_name FROM user_blocks b JOIN users u ON u.id = b.blocked_id"
                       " WHERE b.user_id = ? ORDER BY b.created_at DESC", (user_id,)).fetchall()
    return [member(con, r) for r in rows]


SEARCH_MAX = 10


def search(con: sqlite3.Connection, viewer_id: str, query: str) -> list[dict]:
    """Поиск по @username: точное совпадение первым, дальше — по началу ника. Кто заблокировал смотрящего — не видно."""
    q = query.strip().removeprefix("@").lower()
    if len(q) < 2:
        return []
    like = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    rows = con.execute(
        "SELECT id, username, display_name, EXISTS(SELECT 1 FROM user_blocks"
        " WHERE user_id=? AND blocked_id=users.id) AS blocked FROM users WHERE banned = 0 AND id != ? AND username LIKE ? ESCAPE '\\'"
        " AND id NOT IN (SELECT user_id FROM user_blocks WHERE blocked_id = ?)"
        " ORDER BY username = ? DESC, length(username), username LIMIT ?",
        (viewer_id, viewer_id, like, viewer_id, q, SEARCH_MAX)).fetchall()
    return [{**member(con, r), "blocked": bool(r["blocked"])} for r in rows]


# ---- «Сейчас слушают друзья» (полоска на Главной, API.md «Друзья» `GET /friends/now`) ----

ONLINE_MS = 5 * 60_000   # слышали от устройства за 5 минут — «в сети»


def now_listening(con: sqlite3.Connection, viewer_id: str, now: int | None = None) -> list[dict]:
    """Друзья и что у них играет — каждое поле по приватности друга: `privacy.now_playing` (трек), `privacy.online`
    (в сети / когда был), `privacy.device` (ПК или телефон). Играющие — первыми."""
    from .public_profile import player_card
    now = now or now_ms()
    # Проверка дружбы, блокировок и приватности относится к одному снимку.
    with tx(con, immediate=False):
        rows = con.execute(f"SELECT u.id, u.username, u.display_name, f.a, f.b {_LISTING} ORDER BY f.since DESC",
                           (viewer_id, viewer_id, viewer_id, viewer_id)).fetchall()
        # Тот же порядок пары, что у are_friends, даже для старых строк с обратным порядком.
        confirmed = {r["id"] for r in rows if r["id"] != viewer_id and (r["a"], r["b"]) == pair(r["id"], viewer_id)}
        items = {row["id"]: {"user": card, "now_playing": None, "presence": None, "device": None}
                 for row, card in zip(rows, members(con, rows))}
        ids = list(items)
        for i in range(0, len(ids), 250):
            part = ids[i:i + 250]
            settings = profile_look.read_settings(con, part, ("privacy.now_playing", "privacy.online", "privacy.device"))
            marks = ",".join("?" * len(part))
            for ps in con.execute(
                "SELECT p.user_id, p.heartbeat_at, p.state_json, p.device_id, s.platform FROM player_state p"
                " LEFT JOIN sessions s ON s.user_id = p.user_id AND s.device_id = p.device_id"
                f" WHERE p.user_id IN ({marks})", part,
            ):
                uid = ps["user_id"]
                item = items[uid]

                def allowed(key, default):
                    return _visible(uid, viewer_id, settings[uid].get(key, default), lambda: uid in confirmed)

                if allowed("privacy.now_playing", EVERYONE):
                    item["now_playing"], _ = player_card(ps, now)
                seen = ps["heartbeat_at"]
                if seen and allowed("privacy.online", FRIENDS):
                    item["presence"] = {"online": now - seen < ONLINE_MS, "seen_at": seen}
                if ps["device_id"] and allowed("privacy.device", FRIENDS):
                    item["device"] = ps["platform"]
        out = [items[row["id"]] for row in rows]
    out.sort(key=lambda x: (x["now_playing"] is None, -(x["presence"] or {}).get("seen_at", 0)))
    return out
