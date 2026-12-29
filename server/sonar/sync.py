"""Синхронизация устройств одного аккаунта (API.md §6). Та же логика, что у хаба ПК (`store/hub.rs`) и
`MemoryServer` (`sync.rs`): глобальный `rev`, повтор `op_id` не применяется дважды, настройки — «побеждает
позднее» по `client_ts` (проигравшая подтверждается, а победитель получает новый `rev` и приходит в `pull`
заново), остальное — последняя запись.

Сервер значения не разбирает: строка — `(тип, ключ) → JSON`, `null` — удалено. Так новые типы клиентов не
требуют правок сервера. Исключение — прослушивания (`plays`, своя таблица).
"""
from __future__ import annotations

import hashlib
import json
import logging
import re
import sqlite3
from dataclasses import dataclass, field

from . import collab, player_order, profile_look
from .db import kv_get, kv_set, now_ms, tx
from .sessions import Session

log = logging.getLogger("sonar.sync")

TYPES = frozenset({"like", "playlist", "playlist_item", "setting", "player_state", "track_pref", "dislike", "wave_event"})
PUSH_MAX = 500
# Мобильный журнал соединяет ID устройства (64), тип (13), ключ (200) и ревизию (до 20).
OP_ID_MAX = 64 + 13 + 200 + 20 + 3
VALUE_MAX = 64 * 1024        # одна строка; карточка трека с артистами — ~1 КБ
PULL_BUDGET = 1024 * 1024    # байт изменений за один pull, дальше — `more`
CHANGE_OVERHEAD = 64
OPS_TTL_MS = 30 * 86400_000  # op_id помним месяц: повтор после сбоя сети приходит за секунды, не за недели
# Картинки профиля — data URL в настройке: base64 толще байтов на треть, плюс префикс `data:image/…;base64,`.
# Лимит строки для них — от лимита самой картинки (`profile_look.IMAGE_MAX`), иначе большой фон рвёт весь push.
IMAGE_VALUE_MAX = {key: profile_look.IMAGE_MAX[kind] * 4 // 3 + 256 for kind, key in profile_look.IMAGE_KEYS.items()}
# Защита от массового удаления лайков: клиент с неполной библиотекой присылал сотни удалений разом (2026-12).
# Больше MASS_DELETE_MIN удалений за окно И больше MASS_DELETE_SHARE от всех лайков — удаления не применяем.
# Менять в обоих местах: iPhone SyncJournal.massDelete* и окно разрешения в SyncEngine; ПК — окно в sync.rs.
MASS_DELETE_MIN = 50
MASS_DELETE_SHARE = 0.2
MASS_DELETE_WINDOW_MS = 10 * 60_000


def value_max(kind: str, key: str) -> int:
    return IMAGE_VALUE_MAX.get(key, VALUE_MAX) if kind == "setting" else VALUE_MAX


class SyncError(ValueError):
    def __init__(self, message: str, row: int | None = None):
        self.row = row
        super().__init__(f"Строка {row}. {message}" if row is not None else message)


@dataclass
class Op:
    op_id: str
    type: str
    key: str
    value: object
    client_ts: int
    move_only: bool = False


@dataclass
class Pull:
    rev: int
    changes: list[dict] = field(default_factory=list)
    more: bool = False


def parse_ops(raw) -> list[Op]:
    """Тело `POST /sync/push` → операции. SyncError — текст для 400."""
    ops = raw.get("ops") if isinstance(raw, dict) else None
    if not isinstance(ops, list):
        raise SyncError("Нужно поле ops — список")
    if len(ops) > PUSH_MAX:
        raise SyncError(f"Не больше {PUSH_MAX} операций за раз")
    out = []
    for row, o in enumerate(ops, start=1):
        if not isinstance(o, dict):
            raise SyncError("Операция — объект", row)
        op_id, kind, key, ts = o.get("op_id"), o.get("type"), o.get("key"), o.get("client_ts")
        if not isinstance(op_id, str) or not 1 <= len(op_id) <= OP_ID_MAX:
            raise SyncError(f"op_id — строка до {OP_ID_MAX} символов", row)
        if not isinstance(kind, str) or kind not in TYPES:
            raise SyncError("Неизвестный type", row)
        if not isinstance(key, str) or not 1 <= len(key) <= 200:
            raise SyncError("key — строка до 200 символов", row)
        if not isinstance(ts, int) or isinstance(ts, bool) or not -(2**63) <= ts < 2**63:
            raise SyncError("client_ts — целое число миллисекунд в диапазоне Int64", row)
        # Клиенты помечают удаление явным null. Неполная запись не должна удалить строку
        # или занять op_id до того, как пользователь исправит и повторит всю пачку.
        if "value" not in o:
            raise SyncError("Нет поля value", row)
        value = o["value"]
        limit = value_max(kind, key)
        try:
            op_id.encode("utf-8")
            key.encode("utf-8")
            raw_value = json.dumps(value, ensure_ascii=False, allow_nan=False)
            raw_value.encode("utf-8")
        except (TypeError, ValueError, RecursionError):
            raise SyncError("Проверь формат JSON и кодировку UTF-8", row) from None
        if len(raw_value) > limit:
            raise SyncError(f"Значение {kind} больше {limit // 1024} КБ", row)
        move_only = o.get("move_only", False)
        if not isinstance(move_only, bool) or (move_only and (kind != "playlist_item" or not isinstance(value, dict))):
            raise SyncError("Перенос требует строку плейлиста", row)
        out.append(Op(op_id, kind, key, value, ts, move_only))
    return out


def next_rev(con: sqlite3.Connection) -> int:
    """Новая ревизия = max(прошлая + 1, время в мс): после восстановления базы из копии она выше курсоров, которые
    устройства получили до сбоя, иначе `pull` не отдал бы им новые правки."""
    return con.execute("UPDATE sync_rev SET value = MAX(value + 1, ?) WHERE id = 1 RETURNING value",
                       (now_ms(),)).fetchone()[0]


def current_rev(con: sqlite3.Connection) -> int:
    return con.execute("SELECT value FROM sync_rev WHERE id = 1").fetchone()[0]


def put(con: sqlite3.Connection, user_id: str, kind: str, key: str, value, client_ts: int) -> int:
    """Записать строку с новым rev (без проверки op_id) — для серверных записей."""
    if kind == "setting" and key == "profile.avatar":
        # Внешние вызовы put не всегда уже в транзакции. Аватар и его адрес — единая запись.
        with tx(con):
            return _put(con, user_id, kind, key, value, client_ts)
    return _put(con, user_id, kind, key, value, client_ts)


def _put(con: sqlite3.Connection, user_id: str, kind: str, key: str, value, client_ts: int) -> int:
    rev = next_rev(con)
    raw = None if value is None else json.dumps(value, ensure_ascii=False)
    con.execute("INSERT INTO sync_rows (user_id, type, key, value_json, rev, client_ts) VALUES (?,?,?,?,?,?)"
                " ON CONFLICT(user_id, type, key) DO UPDATE SET value_json = excluded.value_json, rev = excluded.rev,"
                " client_ts = excluded.client_ts", (user_id, kind, key, raw, rev, client_ts))
    if kind == "setting" and key == "profile.avatar":
        from .profile_look import update_avatar_link
        update_avatar_link(con, user_id, rev, raw)
    return rev


def _recent_deletes(con: sqlite3.Connection, user_id: str, now: int) -> list[list[int]]:
    """Удаления лайков, применённые пользователем за окно: `[[ts_ms, count], …]` из kv `massdel:<user_id>`."""
    try:
        raw = json.loads(kv_get(con, f"massdel:{user_id}") or "[]")
    except ValueError:
        return []
    if not isinstance(raw, list):
        return []
    return [[p[0], p[1]] for p in raw
            if isinstance(p, list) and len(p) == 2 and all(isinstance(x, int) for x in p)
            and now - p[0] < MASS_DELETE_WINDOW_MS]


def _is_like_delete(o: Op, row) -> bool:
    return o.type == "like" and o.value is None and row is not None and row["value_json"] is not None


def _mass_delete_keys(con: sqlite3.Connection, user_id: str, ops: list[Op], recent: int) -> set[str]:
    """Ключи лайков, чьи удаления в этом push нужно не применять (пусто — всё как обычно)."""
    seen = {r["op_id"] for r in con.execute(
        f"SELECT op_id FROM sync_ops WHERE user_id = ? AND op_id IN ({','.join('?' for _ in ops)})",
        (user_id, *(o.op_id for o in ops)))} if ops else set()
    keys = set()
    for o in ops:
        if o.type != "like" or o.value is not None or o.op_id in seen:
            continue
        row = con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = 'like' AND key = ?",
                          (user_id, o.key)).fetchone()
        if _is_like_delete(o, row):
            keys.add(o.key)
    total = len(keys) + recent
    if len(keys) == 0 or total <= MASS_DELETE_MIN:
        return set()
    live = con.execute("SELECT COUNT(*) FROM sync_rows WHERE user_id = ? AND type = 'like' AND value_json IS NOT NULL",
                       (user_id,)).fetchone()[0]
    return keys if total > MASS_DELETE_SHARE * (live + recent) else set()


def push(con: sqlite3.Connection, user_id: str, ops: list[Op], liked: list | None = None,
         allow_mass_delete: bool = False) -> tuple[int, list[str]]:
    """→ (rev, applied): подтверждаются все op_id — и новые, и повторы, и проигравшие настройки.
    `liked` — сюда складываются карточки треков, которые только что попали в Любимые (вебхук `track.liked`).
    Массовое удаление лайков (см. `MASS_DELETE_*`) не применяется: op подтверждается, а строка получает новый rev —
    клиент заберёт живой лайк обратно. `allow_mass_delete` — обход, для «Отправить на сервер» целиком."""
    applied = []
    now = now_ms()
    with tx(con):
        recent = _recent_deletes(con, user_id, now)
        blocked_keys = set() if allow_mass_delete else _mass_delete_keys(con, user_id, ops, sum(c for _, c in recent))
        blocked = done = 0
        for o in ops:
            fresh = con.execute("INSERT OR IGNORE INTO sync_ops (user_id, op_id, at) VALUES (?,?,?)",
                                (user_id, o.op_id, now)).rowcount == 1
            if fresh:
                row = con.execute("SELECT client_ts, value_json FROM sync_rows WHERE user_id = ? AND type = ? AND key = ?",
                                  (user_id, o.type, o.key)).fetchone()
                # Перестановка с другого устройства не отменяет удаление этого вхождения.
                # У явного добавления и восстановления версии move_only отсутствует.
                # Время не позже серверного: часы одного устройства впереди не должны навсегда закрывать настройку остальным.
                client_ts = min(o.client_ts, now)
                if row is not None and ((o.type == "setting" and client_ts < row["client_ts"] <= now)
                                        or (o.type == "playlist_item" and o.move_only and row["value_json"] is None)):
                    # проигравший мог уже забрать победителя раньше — поднимаем rev, чтобы пришёл заново
                    rev = next_rev(con)
                    con.execute("UPDATE sync_rows SET rev = ? WHERE user_id = ? AND type = ? AND key = ?",
                                (rev, user_id, o.type, o.key))
                    if o.type == "setting" and o.key == "profile.avatar":
                        from .profile_look import update_avatar_link
                        update_avatar_link(con, user_id, rev, row["value_json"])
                elif o.key in blocked_keys and _is_like_delete(o, row):
                    # массовое удаление: лайк остаётся, rev растёт — клиент получит его обратно следующим pull
                    con.execute("UPDATE sync_rows SET rev = ? WHERE user_id = ? AND type = 'like' AND key = ?",
                                (next_rev(con), user_id, o.key))
                    blocked += 1
                else:
                    done += _is_like_delete(o, row)
                    before = collab.item_playlist(con, user_id, o.key) if o.type == "playlist_item" else None
                    put(con, user_id, o.type, o.key, o.value, client_ts)
                    if liked is not None and len(liked) < LIKES_PER_PUSH and _new_like(o, row, now):
                        liked.append({**o.value["track"], "ref": o.key})
                    if o.type in ("playlist", "playlist_item"):
                        collab.fanout(con, user_id, o.type, o.key, o.value, before)
            applied.append(o.op_id)
        con.execute("DELETE FROM sync_ops WHERE user_id = ? AND at < ?", (user_id, now - OPS_TTL_MS))
        if not allow_mass_delete and (done or recent):
            kept = recent + ([[now, done]] if done else [])
            kv_set(con, f"massdel:{user_id}", json.dumps(kept))
        if blocked:
            log.warning("sync.push: заблокировано %d удалений лайков (массовое удаление), user=%s", blocked, user_id)
    return current_rev(con), applied


LIKE_FRESH_MS = 10 * 60_000   # лайк старше — перенос со старого устройства, не событие вебхука
LIKES_PER_PUSH = 5            # первый пуш нового устройства не превращается в лавину событий


def _new_like(o: Op, before, now: int) -> bool:
    """Трек только что лёг в Любимые: раньше строки не было или она была снята (повтор лайка — не событие), и
    `added_at` свежий."""
    if not (o.type == "like" and isinstance(o.value, dict) and o.value.get("kind") == "track"
            and isinstance(o.value.get("track"), dict) and (before is None or before["value_json"] is None)):
        return False
    at = o.value.get("added_at")
    return isinstance(at, (int, float)) and not isinstance(at, bool) and abs(now - at) <= LIKE_FRESH_MS


BLOB_MIN = 12 * 1024   # картинка профиля крупнее — с `blobs=1` уходит заглушкой, сама — через `/sync/blob/<sha>`
_IMAGE_SETTING_KEYS = frozenset(profile_look.IMAGE_KEYS.values())


def blob_sha(value_json: str) -> str:
    return hashlib.sha256(value_json.encode("utf-8")).hexdigest()


def _is_blob(r, blobs: bool) -> bool:
    return (blobs and r["type"] == "setting" and r["key"] in _IMAGE_SETTING_KEYS and r["value_json"] is not None
            and len(r["value_json"].encode("utf-8")) > BLOB_MIN)


def _change(r, blobs: bool) -> tuple[dict, int]:
    """Строка → (изменение для ответа, размер для бюджета страницы). Крупная картинка при `blobs` — заглушка."""
    if _is_blob(r, blobs):
        raw = r["value_json"]
        value = {"$blob": blob_sha(raw), "bytes": len(raw.encode("utf-8"))}
        size = len(json.dumps(value))
    else:
        value = None if r["value_json"] is None else json.loads(r["value_json"])
        size = len((r["value_json"] or "null").encode("utf-8"))
    return {"type": r["type"], "key": r["key"], "value": value, "rev": r["rev"]}, size + CHANGE_OVERHEAD


def find_blob(con: sqlite3.Connection, user_id: str, sha: str) -> str | None:
    """`value_json` картинки профиля пользователя с таким sha256 (их максимум три — считаем на лету)."""
    marks = ",".join("?" for _ in _IMAGE_SETTING_KEYS)
    for r in con.execute(f"SELECT key, rev, value_json FROM sync_rows WHERE user_id = ? AND type = 'setting'"
                         f" AND key IN ({marks}) AND value_json IS NOT NULL", (user_id, *_IMAGE_SETTING_KEYS)):
        # sha по (пользователь, ключ, rev): картинка до 0,9 МБ качается кусками, не считать хэш на каждый кусок
        mark = (user_id, r["key"], r["rev"])
        known = _SHA_CACHE.get(mark)
        if known is None:
            known = blob_sha(r["value_json"])
            if len(_SHA_CACHE) >= 256:
                _SHA_CACHE.clear()
            _SHA_CACHE[mark] = known
        if known == sha:
            return r["value_json"]
    return None


_SHA_CACHE: dict[tuple[str, str, int], str] = {}


def pull(con: sqlite3.Connection, user_id: str, since: int, budget: int = PULL_BUDGET, blobs: bool = False) -> Pull:
    """Изменения после since по возрастанию rev, пока влезают в budget (хотя бы одно). `more` — просить ещё."""
    # Строки и курсор читаем в одном снимке SQLite, чтобы курсор не пропустил параллельную запись.
    with tx(con, immediate=False):
        out = Pull(rev=since)
        used = 0
        for r in con.execute("SELECT type, key, value_json, rev FROM sync_rows WHERE user_id = ? AND rev > ?"
                             " ORDER BY rev", (user_id, since)):
            change, size = _change(r, blobs)
            if out.changes and used + size > budget:
                out.more = True
                break
            used += size
            out.changes.append(change)
            out.rev = r["rev"]
        if not out.more:
            out.rev = max(out.rev, current_rev(con))
    return out


def snapshot_page(con: sqlite3.Connection, user_id: str, after: int, budget: int, blobs: bool = False) -> dict:
    """Страница снимка: живые строки с rev > after по возрастанию, пока влезают в budget (хотя бы одна).
    `next` — rev последней строки (следующий `after`), `more` — есть ли ещё, `rev` — текущий счётчик сервера."""
    with tx(con, immediate=False):
        changes, used, more, nxt = [], 0, False, after
        for r in con.execute("SELECT type, key, value_json, rev FROM sync_rows WHERE user_id = ? AND rev > ?"
                             " AND value_json IS NOT NULL ORDER BY rev", (user_id, after)):
            change, size = _change(r, blobs)
            if changes and used + size > budget:
                more = True
                break
            used += size
            changes.append(change)
            nxt = r["rev"]
        return {"rev": current_rev(con), "changes": changes, "next": nxt, "more": more}


def snapshot(con: sqlite3.Connection, user_id: str) -> dict:
    """Всё живое (без удалённых) — для нового устройства одним ответом."""
    with tx(con, immediate=False):
        rows = con.execute("SELECT type, key, value_json, rev FROM sync_rows WHERE user_id = ?"
                           " AND value_json IS NOT NULL ORDER BY rev", (user_id,)).fetchall()
        rev = current_rev(con)
    return {"rev": rev,
            "changes": [{"type": r["type"], "key": r["key"], "value": json.loads(r["value_json"]), "rev": r["rev"]}
                        for r in rows]}


def replace(con: sqlite3.Connection, user_id: str, items: list[Op]) -> int:
    """Полный снимок с клиента: чего в нём нет — удалено (tombstone), остальное — как прислано.
    Раздачу совместных плейлистов (`collab.fanout`) не делает — клиенты этот путь пока не зовут."""
    keep = {(o.type, o.key) for o in items}
    with tx(con):
        for r in con.execute("SELECT type, key FROM sync_rows WHERE user_id = ? AND value_json IS NOT NULL",
                             (user_id,)).fetchall():
            if (r["type"], r["key"]) not in keep:
                put(con, user_id, r["type"], r["key"], None, now_ms())
        for o in items:
            put(con, user_id, o.type, o.key, o.value, o.client_ts)
    return current_rev(con)


def restore_likes(con: sqlite3.Connection, user_id: str, src: sqlite3.Connection, *, apply: bool) -> dict:
    """Вернуть лайки из копии базы `src` (открыта на чтение). Живые лайки в `con` не трогает; чего нет или что снято —
    записывает заново с новым rev (клиенты получат обычным pull). `apply=False` — только посчитать.
    → `{backup, live_now, restore, keep}`. Ничего не удаляет, другие типы не трогает."""
    if src.execute("SELECT COUNT(*) FROM sync_rows WHERE user_id = ? AND type = 'like'", (user_id,)).fetchone()[0] == 0:
        raise ValueError("в бэкапе нет лайков этого пользователя")
    old = src.execute("SELECT key, value_json FROM sync_rows WHERE user_id = ? AND type = 'like'"
                      " AND value_json IS NOT NULL ORDER BY rev", (user_id,)).fetchall()
    with tx(con):
        live = {r[0] for r in con.execute("SELECT key FROM sync_rows WHERE user_id = ? AND type = 'like'"
                                          " AND value_json IS NOT NULL", (user_id,))}
        out = {"backup": len(old), "live_now": len(live), "restore": 0, "keep": 0}
        for key, value_json in old:
            if key in live:
                out["keep"] += 1
                continue
            out["restore"] += 1
            if apply:
                put(con, user_id, "like", key, json.loads(value_json), now_ms())
    return out


# ---- прослушивания ----

PLAYS_MAX = 500


# ref внутри сохранённого JSON: быстрый отбор строк, которые стоит разбирать
_REF_IN_JSON = re.compile(r'"ref": ?"([^"]+)"')


def _library_artists(con: sqlite3.Connection, user_id: str, refs: set[str]) -> dict[str, str]:
    """Исполнители из лайков и плейлистов человека. Библиотека читается один раз на пачку, а не на каждый ref."""
    found: dict[str, str] = {}
    for kind in ("like", "playlist_item"):
        left = refs - found.keys()
        if not left:
            break
        for row in con.execute("SELECT value_json FROM sync_rows WHERE user_id = ? AND type = ?"
                               " AND value_json IS NOT NULL", (user_id, kind)):
            if left.isdisjoint(_REF_IN_JSON.findall(row["value_json"])):
                continue
            value = json.loads(row["value_json"])
            track = value.get("track") if isinstance(value, dict) else None
            if not isinstance(track, dict):
                continue
            ref, artist = track.get("ref"), track.get("artist")
            if isinstance(ref, str) and ref in left and ref not in found and artist:
                found[ref] = str(artist)[:300]
    return found


def _artists(con: sqlite3.Connection, user_id: str, refs: set[str]) -> dict[str, str]:
    """Исполнители для статистики бота: клиенты шлют только ref — берём из карточек треков, потом из библиотеки."""
    found: dict[str, str] = {}
    for ref in refs:
        r = con.execute("SELECT artist FROM tracks WHERE ref = ?", (ref,)).fetchone()
        if r and r["artist"]:
            found[ref] = r["artist"]
    return found | _library_artists(con, user_id, refs - found.keys())


@dataclass
class PlaysAck:
    """Позиции только в текущей пачке. Новая структура на каждый запрос версии 2."""
    inserted: list[int] = field(default_factory=list)
    duplicates: list[int] = field(default_factory=list)
    rejected: list[int] = field(default_factory=list)


def _play(item, now: int, *, strict: bool) -> tuple[str, str, str | None, int, int] | None:
    """Прослушивание из пачки → (ref, исполнитель, откуда, начало, мс) или None, если запись негодная."""
    p = item if isinstance(item, dict) else {}
    ref, at, ms = p.get("ref"), p.get("played_at"), p.get("listened_ms")
    # Старые клиенты сохраняют прежнее поведение. Для v2 JSON boolean не означает 0 или 1 мс.
    if not (isinstance(ref, str) and 1 <= len(ref) <= 200
            and isinstance(at, int) and 1_577_836_800_000 <= at <= now + 86_400_000
            and isinstance(ms, int) and 0 <= ms <= 6 * 3_600_000
            and not (strict and isinstance(ms, bool))):
        return None
    ctx = p.get("context") if isinstance(p.get("context"), str) else ""
    artist = p.get("artist") if isinstance(p.get("artist"), str) else ""
    # JSON с непарным суррогатом читается, но SQLite не сможет записать такую строку.
    try:
        for text in (ref, artist[:300], ctx[:200]):
            text.encode("utf-8")
    except UnicodeEncodeError:
        return None
    return ref, artist[:300], ctx[:200] or None, at, ms


def add_plays(con: sqlite3.Connection, user_id: str, plays, *, ack: PlaysAck | None = None) -> int:
    """Число новых записей. Повтор совпадает по пользователю, ref и времени начала."""
    if not isinstance(plays, list):
        raise SyncError("Нужно поле plays — список")
    if len(plays) > PLAYS_MAX:
        raise SyncError(f"Не больше {PLAYS_MAX} прослушиваний за раз")
    now = now_ms()
    parsed = [_play(item, now, strict=ack is not None) for item in plays]
    n = 0
    with tx(con):
        artists = _artists(con, user_id, {play[0] for play in parsed if play and not play[1]})
        for index, play in enumerate(parsed):
            if play is None:
                if ack is not None:
                    ack.rejected.append(index)
                continue
            ref, artist, ctx, at, ms = play
            inserted = con.execute(
                "INSERT INTO plays (user_id, ref, artist, context, played_at, listened_ms) VALUES (?,?,?,?,?,?)"
                " ON CONFLICT(user_id, ref, played_at) DO NOTHING",
                (user_id, ref, (artist or artists.get(ref, ""))[:300], ctx, at, ms),
            ).rowcount
            n += inserted
            if ack is not None:
                (ack.inserted if inserted else ack.duplicates).append(index)
    return n


# ---- состояние плеера ----

STATE_MAX = 64 * 1024


def put_player_state(con: sqlite3.Connection, user_id: str, device_id: str, state, *,
                     ordering: tuple[Session, int, int] | None = None) -> dict | None:
    """→ карточка трека, если он только что начал играть (сменился и играет) — для вебхука `track.started`."""
    if not isinstance(state, dict):
        raise SyncError("PlayerState — объект")
    raw = json.dumps(state, ensure_ascii=False)
    if len(raw) > STATE_MAX:
        raise SyncError("PlayerState больше 64 КБ")
    if ordering is not None:
        s, generation, seq = ordering
        if (s.user_id, s.device_id) != (user_id, device_id):
            raise player_order.StreamConflict()
        with tx(con):
            if not player_order.advance(con, s, generation, seq):
                return None  # подтверждаем повтор без пульса, смены трека или события
            return _write_player_state(con, user_id, device_id, state, raw)
    return _write_player_state(con, user_id, device_id, state, raw)


def _write_player_state(con: sqlite3.Connection, user_id: str, device_id: str, state: dict, raw: str) -> dict | None:
    now = now_ms()
    playing = bool(state.get("is_playing"))
    con.execute("INSERT INTO player_state (user_id, is_playing, heartbeat_at, device_id, state_json) VALUES (?,?,?,?,?)"
                " ON CONFLICT(user_id) DO UPDATE SET is_playing = excluded.is_playing, heartbeat_at = excluded.heartbeat_at,"
                " device_id = excluded.device_id, state_json = excluded.state_json",
                (user_id, int(playing), now, device_id, raw))
    # «где играло» для «Продолжить с …»: играет — это устройство; пауза — только если играло это же устройство
    # (иначе запуск ПК с восстановленным треком на паузе перебивал бы то, что только что играло на iPhone)
    con.execute("UPDATE player_state SET play_device = ?, play_at = ?, play_json = ? WHERE user_id = ?"
                " AND (? OR play_device IS NULL OR play_device = ?)",
                (device_id, now, raw, user_id, int(playing), device_id))
    ref, card = state.get("ref"), state.get("track")
    _remember_track(con, card, ref, now)
    if not playing or not isinstance(card, dict) or not isinstance(ref, str) or not ref:
        return None
    return {**card, "ref": ref} if _started(con, user_id, device_id, ref) else None


STARTED_DEVICES = 5


def _started(con: sqlite3.Connection, user_id: str, device_id: str, ref: str) -> bool:
    """«Начался» = на этом устройстве заиграл трек, отличный от его прошлого начавшегося. Память — по устройствам
    (`player_state.started_json`): два устройства с разными треками, перебивающие друг друга сигналами «жив», событий
    не плодят. Код синхронный — между чтением и записью другой запрос не вклинится."""
    r = con.execute("SELECT started_json FROM player_state WHERE user_id = ?", (user_id,)).fetchone()
    try:
        seen = json.loads(r["started_json"]) if r and r["started_json"] else {}
    except ValueError:
        seen = {}
    if not isinstance(seen, dict):
        seen = {}
    if seen.get(device_id) == ref:
        return False
    rest = [(d, v) for d, v in seen.items() if d != device_id][-(STARTED_DEVICES - 1):]
    con.execute("UPDATE player_state SET started_json = ? WHERE user_id = ?",
                (json.dumps(dict(rest + [(device_id, ref)])), user_id))
    return True


TRACK_REFRESH_MS = 86_400_000


QUEUE_CARDS_MAX = 200


def queue_cards(con: sqlite3.Connection, refs) -> list[dict]:
    """Карточки треков очереди из общего кэша `tracks` — для «Продолжить с …» (API.md §5): другое устройство
    получает очередь ссылками, а названия и обложки дотягивает отсюда; чего нет — дотянет само у сервиса."""
    if not isinstance(refs, list):
        return []
    wanted = list(dict.fromkeys(r for r in refs[:QUEUE_CARDS_MAX] if isinstance(r, str) and 0 < len(r) <= 200))
    if not wanted:
        return []
    marks = ",".join("?" for _ in wanted)
    rows = con.execute(f"SELECT ref, title, artist, duration_ms, artwork_url, album_ref, album_title FROM tracks"
                       f" WHERE ref IN ({marks})", wanted).fetchall()
    out = []
    for r in rows:
        card = {"ref": r["ref"], "title": r["title"], "artist": r["artist"] or "",
                "duration_ms": r["duration_ms"], "cover_url": r["artwork_url"]}
        if r["album_ref"]:
            card["album"] = {"ref": r["album_ref"], "title": r["album_title"] or ""}
        out.append(card)
    return out


def _remember_track(con: sqlite3.Connection, card, ref, now: int) -> None:
    """Карточка играющего трека — в общий кэш `tracks` (чарты, дашборд): клиенты шлют её с каждым состоянием.
    Обновляем не чаще раза в сутки, чтобы каждый PUT не писал."""
    if not isinstance(card, dict) or not isinstance(ref, str) or card.get("ref", ref) != ref or ref.startswith(("local:", "ext:")):
        return
    title, artist = card.get("title"), card.get("artist")
    if not isinstance(title, str) or not title.strip() or len(ref) > 200:
        return
    cover = card.get("cover_url") if isinstance(card.get("cover_url"), str) else None
    dur = card.get("duration_ms") if isinstance(card.get("duration_ms"), int) and not isinstance(card.get("duration_ms"), bool) else None
    album_ref, album_title = _album(card.get("album"))
    con.execute("INSERT INTO tracks (ref, title, artist, duration_ms, artwork_url, album_ref, album_title, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?)"
                " ON CONFLICT(ref) DO UPDATE SET title = excluded.title, artist = excluded.artist,"
                " duration_ms = COALESCE(excluded.duration_ms, tracks.duration_ms),"
                " artwork_url = COALESCE(excluded.artwork_url, tracks.artwork_url),"
                " album_ref = COALESCE(excluded.album_ref, tracks.album_ref),"
                " album_title = COALESCE(excluded.album_title, tracks.album_title), updated_at = excluded.updated_at"
                " WHERE tracks.updated_at < excluded.updated_at - ?",
                (ref, title.strip()[:300], (artist if isinstance(artist, str) else "")[:300], dur,
                 cover[:1000] if cover else None, album_ref, album_title, now, TRACK_REFRESH_MS))
    if album_ref:
        # карточка свежая, а альбом пришёл впервые — дописать только альбом, не дожидаясь суток (название и артист
        # остаются под суточным пределом: иначе любой PUT с альбомом переписал бы чужую карточку в чартах)
        con.execute("UPDATE tracks SET album_ref = ?, album_title = ? WHERE ref = ? AND album_ref IS NULL",
                    (album_ref, album_title, ref))


ALBUM_PREFIXES = ("scalb:", "ymalb:", "ytalb:", "spalb:", "amalb:")


def _album(value) -> tuple[str | None, str | None]:
    """`album: {ref, title}` из карточки трека → (ref, название) или (None, None): чужие префиксы и мусор не берём."""
    if not isinstance(value, dict):
        return None, None
    ref, title = value.get("ref"), value.get("title")
    if not isinstance(ref, str) or not ref.startswith(ALBUM_PREFIXES) or len(ref) > 200:
        return None, None
    if not isinstance(title, str) or not title.strip():
        return None, None
    return ref, title.strip()[:300]


def get_player_state(con: sqlite3.Connection, user_id: str) -> dict | None:
    r = con.execute("SELECT state_json FROM player_state WHERE user_id = ?", (user_id,)).fetchone()
    return json.loads(r["state_json"]) if r and r["state_json"] else None
