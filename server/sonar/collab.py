"""Совместные плейлисты (API.md «Совместные плейлисты»): состав ведёт сервер, правки раздаются через синк.

Плейлист живёт строками синка у каждого участника (`sync_rows` `playlist` / `playlist_item` с тем же ключом). Сервер:
- приглашение: только владелец и только друга (`not_owner` / `not_friends`), до `MEMBERS_MAX` участников; новому
  участнику копируются строка плейлиста и все треки, у всех обновляется состав (`owner`, `collaborators`);
- правка трека любым участником (`push` → `fanout`): у трека ставится `added_by` (ник того, кто добавил; уже стоящий
  не меняется) и строка уходит остальным участникам;
- переименовать, скрыть, удалить — только владелец: его правка уходит всем, правку участника сервер откатывает
  (возвращает ему каноническую строку с новым `rev`); удаление участником = выход;
- выход / удаление участника: у него плейлист и треки — удалены (tombstone), треки, что он добавил, у остальных остаются.
"""
from __future__ import annotations

import json
import sqlite3

from . import friends as F
from .db import now_ms, tx

MEMBERS_MAX = 20


class CollabError(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message


def _row(con: sqlite3.Connection, user_id: str, kind: str, key: str) -> dict | None:
    r = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = ? AND key = ?", (user_id, kind, key)).fetchone()
    if r is None or r["value_json"] is None:
        return None
    try:
        v = json.loads(r["value_json"])
    except ValueError:
        return None
    return v if isinstance(v, dict) else None


def owner_of(con: sqlite3.Connection, pid: str) -> str | None:
    r = con.execute("SELECT user_id FROM playlist_collab WHERE playlist_id = ? AND role = 'owner'", (pid,)).fetchone()
    return r["user_id"] if r else None


def participants(con: sqlite3.Connection, pid: str) -> list[str]:
    """Все участники (владелец первым); не совместный — пусто."""
    return [r["user_id"] for r in con.execute(
        "SELECT user_id FROM playlist_collab WHERE playlist_id = ? ORDER BY role = 'owner' DESC, added_at", (pid,))]


def decorate(con: sqlite3.Connection, pid: str, value: dict) -> dict:
    """Строка плейлиста + состав: `owner`, `collaborators` (у обычного — `null` и `[]`)."""
    ids = participants(con, pid)
    if not ids:
        return {**value, "owner": None, "collaborators": []}
    marks = ",".join("?" * len(ids))
    rows = con.execute(f"SELECT id, username, display_name FROM users WHERE id IN ({marks})", ids).fetchall()
    cards = {r["id"]: card for r, card in zip(rows, F.members(con, rows))}
    return {**value, "owner": cards.get(ids[0]), "collaborators": [cards[u] for u in ids[1:] if u in cards]}


def _put(con: sqlite3.Connection, user_id: str, kind: str, key: str, value) -> None:
    from .sync import put
    put(con, user_id, kind, key, value, now_ms())


def _items(con: sqlite3.Connection, user_id: str, pid: str) -> list[tuple[str, dict]]:
    out = []
    # фильтр по плейлисту — в SQL: у пользователя могут быть тысячи строк других плейлистов
    for r in con.execute("SELECT key, value_json FROM sync_rows WHERE user_id = ? AND type = 'playlist_item'"
                         " AND value_json IS NOT NULL AND json_extract(value_json, '$.playlist_id') = ?", (user_id, pid)):
        try:
            v = json.loads(r["value_json"])
        except ValueError:
            continue
        if isinstance(v, dict) and v.get("playlist_id") == pid:
            out.append((r["key"], v))
    return out


def _refresh_all(con: sqlite3.Connection, pid: str, base: dict) -> None:
    """Каноническая строка плейлиста (из строки владельца) с составом — каждому участнику."""
    value = decorate(con, pid, base)
    for uid in participants(con, pid):
        _put(con, uid, "playlist", pid, value)


def _canonical(con: sqlite3.Connection, pid: str) -> dict | None:
    owner = owner_of(con, pid)
    return _row(con, owner, "playlist", pid) if owner else None


def playlist_json(con: sqlite3.Connection, pid: str, user_id: str) -> dict:
    v = _row(con, user_id, "playlist", pid) or {}
    return {"id": pid, **decorate(con, pid, {k: v.get(k) for k in ("name", "hidden", "source_ref", "created_at", "updated_at")})}


def invite(con: sqlite3.Connection, actor_id: str, pid: str, username: str) -> dict:
    base = _row(con, actor_id, "playlist", pid)
    if base is None:
        raise CollabError(404, "not_found", "Такого плейлиста нет")
    owner = owner_of(con, pid)
    if owner is not None and owner != actor_id:
        raise CollabError(403, "not_owner", "Звать может только владелец плейлиста")
    try:
        target = F.user_by_name(con, username)
    except F.FriendError:
        raise CollabError(404, "not_found", "Такого пользователя нет") from None
    tid = target["id"]
    if tid == actor_id:
        raise CollabError(400, "self", "Ты и так владелец")
    # id плейлиста виден в публичном профиле и во вложениях ЛС: строку с чужим id можно «создать» у себя. Поэтому
    # владельцем становится только тот, у кого строка есть, а у других — нет (и у приглашённого её быть не должно)
    if owner is None:
        others = con.execute("SELECT 1 FROM sync_rows WHERE type = 'playlist' AND key = ? AND user_id != ?"
                             " AND value_json IS NOT NULL LIMIT 1", (pid, actor_id)).fetchone()
        if others is not None:
            raise CollabError(409, "conflict", "Такой плейлист уже есть у другого пользователя")
    elif tid not in participants(con, pid) and _row(con, tid, "playlist", pid) is not None:
        raise CollabError(409, "conflict", "Такой плейлист уже есть у другого пользователя")
    if not F.are_friends(con, actor_id, tid):
        raise CollabError(403, "not_friends", "Позвать можно только друга")
    ids = participants(con, pid)
    if tid in ids:
        raise CollabError(409, "already", "Уже участник")
    if len(ids) >= MEMBERS_MAX + 1:
        raise CollabError(409, "too_many", f"Участников больше {MEMBERS_MAX}")
    now = now_ms()
    me = F.user_row(con, actor_id)
    with tx(con):
        con.execute("INSERT OR IGNORE INTO playlist_collab (playlist_id, user_id, role, added_at) VALUES (?,?, 'owner', ?)",
                    (pid, actor_id, now))
        con.execute("INSERT INTO playlist_collab (playlist_id, user_id, role, added_at) VALUES (?,?, 'member', ?)",
                    (pid, tid, now))
        # треки — новому участнику; у старых без `added_by` проставляем владельца (их добавил он)
        for key, v in _items(con, actor_id, pid):
            if not v.get("added_by") and me is not None:
                v = {**v, "added_by": me["username"]}
                _put(con, actor_id, "playlist_item", key, v)
            _put(con, tid, "playlist_item", key, v)
        _refresh_all(con, pid, {k: v for k, v in base.items() if k not in ("owner", "collaborators")})
    return playlist_json(con, pid, actor_id)


def remove(con: sqlite3.Connection, actor_id: str, pid: str, username: str) -> dict:
    owner = owner_of(con, pid)
    if owner is None:
        raise CollabError(404, "not_found", "Плейлист не совместный")
    try:
        target = F.user_by_name(con, username, with_banned=True)
    except F.FriendError:
        raise CollabError(404, "not_found", "Такого пользователя нет") from None
    tid = target["id"]
    if tid == owner:
        raise CollabError(400, "owner", "Владелец не может выйти — удали плейлист или убери участников")
    if actor_id != owner and actor_id != tid:
        raise CollabError(403, "not_owner", "Убирать других может только владелец")
    if tid not in participants(con, pid):
        raise CollabError(404, "not_member", "Не участник")
    with tx(con):
        _drop_member(con, pid, tid)
    return playlist_json(con, pid, actor_id)


def _tombstone(con: sqlite3.Connection, pid: str, uid: str) -> None:
    """У участника плейлиста больше нет: строки удалены (его клиент получит tombstone), состав — без него."""
    for key, _ in _items(con, uid, pid):
        _put(con, uid, "playlist_item", key, None)
    _put(con, uid, "playlist", pid, None)
    con.execute("DELETE FROM playlist_collab WHERE playlist_id = ? AND user_id = ?", (pid, uid))


def _drop_member(con: sqlite3.Connection, pid: str, uid: str) -> None:
    _tombstone(con, pid, uid)
    left = participants(con, pid)
    base = _canonical(con, pid)
    if len(left) <= 1:
        # один владелец — плейлист снова обычный
        con.execute("DELETE FROM playlist_collab WHERE playlist_id = ?", (pid,))
        if left and base is not None:
            _put(con, left[0], "playlist", pid, {**{k: v for k, v in base.items() if k not in ("owner", "collaborators")},
                                                 "owner": None, "collaborators": []})
        return
    if base is not None:
        _refresh_all(con, pid, {k: v for k, v in base.items() if k not in ("owner", "collaborators")})


def item_playlist(con: sqlite3.Connection, user_id: str, key: str) -> str | None:
    """К какому плейлисту относился трек до правки (у удаления в значении `playlist_id` нет)."""
    v = _row(con, user_id, "playlist_item", key)
    return v.get("playlist_id") if v else None


def fanout(con: sqlite3.Connection, user_id: str, kind: str, key: str, value, before_pid: str | None) -> None:
    """После записи правки `user_id` (внутри транзакции `sync.push`): совместный плейлист — раздать остальным."""
    if kind == "playlist_item":
        pid = value.get("playlist_id") if isinstance(value, dict) else before_pid
        if not pid:
            return
        ids = participants(con, pid)
        if user_id not in ids:
            return
        if isinstance(value, dict):
            # прежняя строка — у кого-нибудь из остальных (своя уже перезаписана этой правкой)
            old = next((r for r in (_row(con, uid, "playlist_item", key) for uid in ids if uid != user_id) if r), None)
            me = F.user_row(con, user_id)
            same = old is not None and old.get("ref") == value.get("ref")
            # добавивший не меняется при перестановке; сменили трек — теперь его добавил тот, кто правит
            added_by = (old.get("added_by") if same else None) or (me["username"] if me else None)
            value = {**value, "added_by": added_by}
            _put(con, user_id, "playlist_item", key, value)
        for uid in ids:
            if uid != user_id:
                _put(con, uid, "playlist_item", key, value)
    elif kind == "playlist":
        ids = participants(con, key)
        if user_id not in ids:
            return
        owner = ids[0]
        if user_id != owner:
            if value is None:
                _drop_member(con, key, user_id)   # участник удалил у себя — это выход
                return
            base = _canonical(con, key)
            if base is not None:
                _put(con, user_id, "playlist", key, decorate(con, key, {k: v for k, v in base.items()
                                                                        if k not in ("owner", "collaborators")}))
            return
        if value is not None and not isinstance(value, dict):
            return
        if value is None:
            # владелец удалил плейлист — у всех участников он пропадает; строку владельца не трогаем (он её и удалил)
            for uid in ids[1:]:
                _tombstone(con, key, uid)
            con.execute("DELETE FROM playlist_collab WHERE playlist_id = ?", (key,))
            return
        _refresh_all(con, key, {k: v for k, v in value.items() if k not in ("owner", "collaborators")})


def drop_shared(con: sqlite3.Connection, a: str, b: str) -> None:
    """Блокировка: из совместных плейлистов, где один владелец, а другой участник, участник выходит."""
    for owner, member in ((a, b), (b, a)):
        for r in con.execute("SELECT m.playlist_id FROM playlist_collab o JOIN playlist_collab m ON m.playlist_id = o.playlist_id"
                             " WHERE o.user_id = ? AND o.role = 'owner' AND m.user_id = ? AND m.role = 'member'",
                             (owner, member)).fetchall():
            _drop_member(con, r["playlist_id"], member)


def member_playlists(con: sqlite3.Connection, user_id: str) -> set[str]:
    """Плейлисты, где пользователь — участник, а не владелец (их строки у него — копия чужого)."""
    return {r[0] for r in con.execute("SELECT playlist_id FROM playlist_collab WHERE user_id = ? AND role = 'member'", (user_id,))}
