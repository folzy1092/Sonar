"""Входящие от друзей (docs/PACK_2.md §12–§13): реакции на «сейчас играет» и предложения в очередь.

Реакция — только другу и только на трек, который у него играет сейчас или играл не дольше 10 минут назад (и только если
его «сейчас играет» видно мне — `privacy.now_playing`); от одного к одному не чаще раза в 30 с. Предложение — карточка
трека другу, 20 в сутки от одного, приватность получателя `privacy.queue_add` (друзья / никто). Ответ на предложение
(«Играть следом» · «В очередь» · «Не надо») ставит получатель один раз. Всё живёт 7 дней, потом стирается.

Доставка — `WS /api/live` (`inbox.item`) и опрос `GET /api/inbox?since=` по `updated_at`; заблокированных не показываем.
"""
from __future__ import annotations

import json
import secrets
import sqlite3
import time

from . import dm
from . import friends as F
from .db import now_ms, tx

EMOJI = ("🔥", "❤️", "😂", "😮", "😢", "👀")
_ALIASES = {"❤": "❤️"}            # сердце без VS16 — то же сердце
REACT_WINDOW_MS = 10 * 60_000     # трек играл не дольше 10 минут назад
REACT_GAP_MS = 30_000             # не чаще раза в 30 с от одного к одному
SUGGEST_DAILY = 20
DAY_MS = 86_400_000
RETENTION_MS = 7 * DAY_MS
ANSWERS = ("next", "queue", "no")
LIST_MAX = 200
PRUNE_EVERY_S = 3600

_last_prune = 0.0


class InboxError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def _friend(con: sqlite3.Connection, me: str, username) -> sqlite3.Row:
    """Получатель по нику: только друг и без блокировок в любую сторону."""
    if not isinstance(username, str) or not username.strip():
        raise InboxError(400, "bad_request", "Нужен ник друга")
    try:
        user = F.user_by_name(con, username)
    except F.FriendError as e:
        raise InboxError(e.status, e.code, e.message) from None
    if user["id"] == me or not F.are_friends(con, me, user["id"]) or F.either_blocked(con, me, user["id"]):
        raise InboxError(403, "not_friends", "Это можно только друзьям")
    return user


def _sender(con: sqlite3.Connection, user_id: str) -> dict:
    r = F.user_row(con, user_id)
    return {"username": r["username"], "display_name": r["display_name"]} if r else {"username": "", "display_name": ""}


def item(con: sqlite3.Connection, r: sqlite3.Row) -> dict:
    body = json.loads(r["body_json"])
    return {"id": r["id"], "kind": r["kind"], "from": _sender(con, r["from_id"]), "track": body.get("track"),
            "emoji": body.get("emoji"), "answer": r["answer"], "created_at": r["created_at"],
            "updated_at": r["updated_at"], "read_at": body.get("read_at")}


def _next_update(con: sqlite3.Connection, to_id: str, now: int) -> int:
    """Внутри транзакции: новое событие идёт после любого курсора, уже выданного этому получателю."""
    last = con.execute("SELECT MAX(updated_at) FROM inbox WHERE to_id = ?", (to_id,)).fetchone()[0]
    return max(now, (last or 0) + 1)


def _insert(con: sqlite3.Connection, kind: str, from_id: str, to_id: str, body: dict, now: int) -> dict:
    maybe_prune(con)
    iid = "i_" + secrets.token_urlsafe(12)
    with tx(con):
        con.execute("INSERT INTO inbox (id, kind, from_id, to_id, body_json, answer, created_at, updated_at)"
                    " VALUES (?,?,?,?,?,NULL,?,?)", (iid, kind, from_id, to_id, json.dumps(body, ensure_ascii=False),
                                                    now, _next_update(con, to_id, now)))
    return item(con, con.execute("SELECT * FROM inbox WHERE id = ?", (iid,)).fetchone())


def emoji_of(value) -> str | None:
    if not isinstance(value, str):
        return None
    e = _ALIASES.get(value, value)
    return e if e in EMOJI else None


def reactable(con: sqlite3.Connection, me: str, owner_id: str, ref, now: int) -> dict | None:
    """Трек, на который можно отреагировать: он играет у друга сейчас или играл ≤ 10 мин назад, и это мне видно."""
    if not isinstance(ref, str) or not ref:
        return None
    if not F.visible(con, owner_id, me, F.setting(con, owner_id, "privacy.now_playing", F.EVERYONE)):
        return None
    from .public_profile import player   # здесь: public_profile тянет sonar.api, а тот — этот модуль
    playing, last = player(con, owner_id, now)
    if playing is not None and playing.get("ref") == ref:
        return playing
    if last is not None and last["track"].get("ref") == ref and now - last["at"] <= REACT_WINDOW_MS:
        return last["track"]
    return None


def _recent_play(con: sqlite3.Connection, owner_id: str, ref: str, now: int) -> bool:
    """Друг успел переключить трек: прошлый всё ещё в его прослушиваниях за 10 минут."""
    return con.execute("SELECT 1 FROM plays WHERE user_id = ? AND ref = ? AND played_at > ? LIMIT 1",
                       (owner_id, ref, now - REACT_WINDOW_MS)).fetchone() is not None


def _card(track: dict) -> dict:
    return {"ref": track.get("ref"), "title": track.get("title") or "", "artist": track.get("artist") or "",
            "cover_url": track.get("cover_url") or None}


def react(con: sqlite3.Connection, me: str, body: dict, now: int | None = None) -> tuple[dict, str]:
    """Реакция → (элемент входящих, id получателя)."""
    now = now or now_ms()
    emoji = emoji_of(body.get("emoji"))
    if emoji is None:
        raise InboxError(400, "bad_emoji", "Такой реакции нет")
    to = _friend(con, me, body.get("to"))
    ref = body.get("ref")
    track = reactable(con, me, to["id"], ref, now)
    if track is None and isinstance(ref, str) and ref and _recent_play(con, to["id"], ref, now) \
            and F.visible(con, to["id"], me, F.setting(con, to["id"], "privacy.now_playing", F.EVERYONE)):
        raw = body.get("track")      # в прослушиваниях названия нет — карточку присылает реагирующий
        card = dm.clean_attachment({**raw, "kind": "track"}) if isinstance(raw, dict) else None
        track = card if card is not None and card.get("ref") == ref else {"ref": ref}
    if track is None:
        raise InboxError(409, "not_playing", "Этот трек у друга уже не играет")
    last = con.execute("SELECT MAX(created_at) FROM inbox WHERE kind = 'reaction' AND from_id = ? AND to_id = ?",
                       (me, to["id"])).fetchone()[0]
    if last is not None and now - last < REACT_GAP_MS:
        raise InboxError(429, "too_often", "Не чаще раза в 30 секунд")
    return _insert(con, "reaction", me, to["id"], {"track": _card(track), "emoji": emoji}, now), to["id"]


def suggest(con: sqlite3.Connection, me: str, body: dict, now: int | None = None) -> tuple[dict, str]:
    """Предложение трека в очередь → (элемент входящих, id получателя)."""
    now = now or now_ms()
    raw = body.get("track")
    track = dm.clean_attachment({**raw, "kind": "track"}) if isinstance(raw, dict) else None
    if track is None:
        raise InboxError(400, "bad_track", "Нужна карточка трека")
    to = _friend(con, me, body.get("to"))
    if F.audience(F.setting(con, to["id"], "privacy.queue_add", F.FRIENDS)) == F.NOBODY:
        raise InboxError(403, "closed", "Друг не принимает предложения")
    sent = con.execute("SELECT COUNT(*) FROM inbox WHERE kind = 'suggestion' AND from_id = ? AND created_at > ?",
                       (me, now - DAY_MS)).fetchone()[0]
    if sent >= SUGGEST_DAILY:
        raise InboxError(429, "daily_limit", f"Не больше {SUGGEST_DAILY} предложений в сутки")
    card = {k: v for k, v in track.items() if k != "kind"}
    return _insert(con, "suggestion", me, to["id"], {"track": card}, now), to["id"]


def answer(con: sqlite3.Connection, me: str, item_id: str, action, now: int | None = None) -> tuple[dict, str]:
    """Ответ получателя на предложение → (элемент, id отправителя). Тот же ответ ещё раз (второе устройство,
    повтор запроса) — элемент с `repeat: true`: клиент не ставит трек в очередь второй раз."""
    now = now or now_ms()
    if action not in ANSWERS:
        raise InboxError(400, "bad_action", "Ответ — next, queue или no")
    with tx(con):
        r = con.execute("SELECT * FROM inbox WHERE id = ? AND to_id = ? AND kind = 'suggestion' AND created_at > ?",
                        (item_id, me, now - RETENTION_MS)).fetchone()
        if r is None or F.either_blocked(con, me, r["from_id"]):
            raise InboxError(404, "not_found", "Предложения нет")
        if r["answer"] == action:
            return {**item(con, r), "repeat": True}, r["from_id"]
        if r["answer"] is not None:
            raise InboxError(409, "answered", "На предложение уже ответили")
        con.execute("UPDATE inbox SET answer = ?, updated_at = ? WHERE id = ?", (action, _next_update(con, me, now),
                                                                                 item_id))
    return item(con, con.execute("SELECT * FROM inbox WHERE id = ?", (item_id,)).fetchone()), r["from_id"]


def mark_read(con: sqlite3.Connection, me: str, item_id: str, now: int | None = None) -> dict:
    """Отдельная отметка получателя. Чтение предложения не отвечает на него."""
    now = now or now_ms()
    with tx(con):
        row = con.execute("SELECT * FROM inbox WHERE id = ? AND to_id = ? AND created_at > ?",
                          (item_id, me, now - RETENTION_MS)).fetchone()
        if not row or F.either_blocked(con, me, row["from_id"]):
            raise InboxError(404, "not_found", "Объект больше недоступен")
        body = json.loads(row["body_json"])
        if body.get("read_at") is not None:
            return item(con, row)
        body["read_at"] = now
        con.execute("UPDATE inbox SET body_json = ?, updated_at = ? WHERE id = ?",
                    (json.dumps(body, ensure_ascii=False), _next_update(con, me, now), item_id))
        return item(con, con.execute("SELECT * FROM inbox WHERE id = ?", (item_id,)).fetchone())


def listing(con: sqlite3.Connection, me: str, since: int = 0, now: int | None = None,
            *, since_id: str | None = None) -> list[dict]:
    """Входящие за 7 дней, изменённые после `since`, по возрастанию `updated_at`; от заблокированных — нет."""
    now = now or now_ms()
    rows = con.execute(
        "SELECT * FROM inbox WHERE to_id = ? AND (updated_at > ? OR (updated_at = ? AND id > ?)) AND created_at > ?"
        " AND from_id NOT IN (SELECT blocked_id FROM user_blocks WHERE user_id = ?)"
        " AND from_id NOT IN (SELECT user_id FROM user_blocks WHERE blocked_id = ?)"
        " ORDER BY updated_at, id LIMIT ?", (me, since, since, since_id, now - RETENTION_MS, me, me, LIST_MAX)).fetchall()
    return [item(con, r) for r in rows]


def prune(con: sqlite3.Connection, now: int | None = None) -> int:
    cutoff = (now or now_ms()) - RETENTION_MS
    with tx(con):
        return con.execute("DELETE FROM inbox WHERE created_at < ?", (cutoff,)).rowcount


def maybe_prune(con: sqlite3.Connection) -> None:
    global _last_prune
    if time.monotonic() - _last_prune >= PRUNE_EVERY_S:
        _last_prune = time.monotonic()
        prune(con)
