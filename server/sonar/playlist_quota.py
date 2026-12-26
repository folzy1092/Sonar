"""Q1, Q3, Q9. Вместимость личного списка и доступ к его записям, без изменения медиатеки."""
from __future__ import annotations

import json
import sqlite3
from collections import Counter, deque
from dataclasses import dataclass

from . import subs, sync
from .db import tx

# Только для изолированной приёмки. Включение требует поддержки отказов со стороны всех клиентов.
ENABLED = False
FREE_CAPACITY = 500
DEEP_CAPACITY = 2000


def _limit(con: sqlite3.Connection, user_id: str, now: int | None) -> int | None:
    if not ENABLED:
        return None
    row = con.execute("SELECT dev FROM users WHERE id=?", (user_id,)).fetchone()
    if not row or row["dev"]:
        return None
    return DEEP_CAPACITY if subs.effective(con, user_id, now) else FREE_CAPACITY


def _ordinary(value) -> bool:
    # source_ref сохраняется и у обычной личной копии после импорта.
    return (isinstance(value, dict) and isinstance(value.get("name"), str)
            and value.get("kind") in (None, "playlist", "ordinary") and not value.get("smart")
            and not value.get("owner") and not value.get("collaborators"))


def _personal(con: sqlite3.Connection, user_id: str, metadata: dict) -> set[str]:
    """Только известные личные списки. Состав совместных хранит сервер, включая владельца."""
    personal = {key for key, raw in con.execute(
        "SELECT key,value_json FROM sync_rows WHERE user_id=? AND type='playlist' AND value_json IS NOT NULL",
        (user_id,)) if _ordinary(json.loads(raw))}
    for key, value in metadata.items():
        if _ordinary(value):
            personal.add(key)
        else:
            personal.discard(key)
    return personal.difference(r[0] for r in con.execute(
        "SELECT playlist_id FROM playlist_collab WHERE user_id=?", (user_id,)))


@dataclass(frozen=True)
class Access:
    revision: int
    ordered_ids: tuple[str, ...]
    limit: int | None

    @property
    def playable_ids(self) -> tuple[str, ...]:
        # Правило доступа Deep для старых списков свыше 2 000 остаётся за владельцем.
        if self.limit == DEEP_CAPACITY and len(self.ordered_ids) > DEEP_CAPACITY:
            return self.ordered_ids
        return self.ordered_ids[:self.limit]

    @property
    def remaining(self) -> int | None:
        return None if self.limit is None else max(0, self.limit - len(self.ordered_ids))


def access(con: sqlite3.Connection, user_id: str, playlist_id: str, *, now: int | None = None) -> Access:
    """Порядок до сортировки/фильтра как в PlaylistSync.swift. Два одинаковых ref не склеиваются."""
    with tx(con, immediate=False):
        limit = _limit(con, user_id, now) if playlist_id in _personal(con, user_id, {}) else None
        ordered = tuple(r[0] for r in con.execute(
            "SELECT key FROM sync_rows WHERE user_id=? AND type='playlist_item' AND value_json IS NOT NULL"
            " AND json_extract(value_json, '$.playlist_id')=?"
            " ORDER BY coalesce(json_extract(value_json, '$.position'), 0),"
            " coalesce(json_extract(value_json, '$.added_at'), 0), key", (user_id, playlist_id)))
        return Access(sync.current_rev(con), ordered, limit)


def _restore_exchanges(rejected: dict[str, str], before: dict[str, str], counts: Counter, limit: int) -> None:
    """Вернуть отклонённые замкнутые обмены. Каждый список отдаёт и получает ровно одну запись."""
    outgoing = {}
    for key in reversed(rejected):
        if key in before and counts[rejected[key]] <= limit:
            outgoing.setdefault(before[key], []).append(key)

    # Для переноса A → B ищем среди ещё отклонённых путь B → … → A.
    # Сначала короткие обмены. Пачка ограничена sync.PUSH_MAX, обход без рекурсии.
    for first in reversed(tuple(rejected)):
        if first not in rejected or first not in before:
            continue
        source, target = before[first], rejected[first]
        if counts[target] > limit:
            continue
        queue = deque([target])
        via = {target: first}
        while queue and source not in via:
            for key in outgoing.get(queue.popleft(), ()):
                if key in rejected and rejected[key] not in via:
                    via[rejected[key]] = key
                    queue.append(rejected[key])
        if source in via:
            while source != target:
                key = via[source]
                del rejected[key]
                source = before[key]
            del rejected[first]


def partition(con: sqlite3.Connection, user_id: str, ops: list[sync.Op]) -> tuple[list[sync.Op], list[dict]]:
    """Отложенные команды остаются у клиента с прежним op_id. Подтверждаются только принятые."""
    if not ENABLED or not any(o.type == "playlist_item" for o in ops):
        return ops, []
    if not con.in_transaction:
        raise RuntimeError("Проверка вместимости требует транзакции записи")
    limit = _limit(con, user_id, None)
    if limit is None:
        return ops, []

    # Повтор уже принятого op_id не меняет состав. Внутри пачки, как в sync.push,
    # действует первая операция с каждым op_id и последнее значение каждого item_id.
    marks = ",".join("?" for _ in ops)
    seen = {r[0] for r in con.execute(
        f"SELECT op_id FROM sync_ops WHERE user_id=? AND op_id IN ({marks})", (user_id, *(o.op_id for o in ops)))}
    metadata = {}
    changes = {}
    pending = {}
    for op in ops:
        if op.op_id in seen:
            continue
        seen.add(op.op_id)
        if op.type == "playlist":
            metadata[op.key] = op.value
        elif op.type == "playlist_item":
            pid = op.value.get("playlist_id") if isinstance(op.value, dict) else None
            changes[op.key] = pid if isinstance(pid, str) else None
            pending[op.op_id] = op.key
    if not changes:
        return ops, []

    personal = _personal(con, user_id, metadata)
    before = {}
    counts = Counter()
    for key, pid in con.execute(
        "SELECT key, json_extract(value_json, '$.playlist_id') FROM sync_rows"
        " WHERE user_id=? AND type='playlist_item' AND value_json IS NOT NULL", (user_id,)):
        if isinstance(pid, str):
            counts[pid] += 1
            if key in changes:
                before[key] = pid

    additions = {}
    for key, target in changes.items():
        source = before.get(key)
        if source == target:
            continue
        if source:
            counts[source] -= 1
        if target in personal:
            counts[target] += 1
            additions[key] = target

    # Сначала учитываем все удаления, независимо от их места в пачке. Если перенос
    # отклонён, строка останется в исходном списке и там снова займёт одно место.
    # Лишние новые записи отклоняем раньше переносов. Иначе добавление перед
    # обменом двух полных списков отменит и обмен, хотя он не требует места.
    # В каждой группе приоритет остаётся у первых операций пачки.
    candidates = sorted(reversed(additions), key=lambda key: key in before)
    rejected = {}
    while True:
        for key in candidates:
            target = additions[key]
            if key not in rejected and counts[target] > limit:
                rejected[key] = target
                counts[target] -= 1
                if key in before:
                    counts[before[key]] += 1
                    if counts[before[key]] > limit:
                        # В исходном списке снова сначала проверяем новые записи.
                        break
        else:
            break
    _restore_exchanges(rejected, before, counts, limit)
    errors = [{"op_id": oid, "code": "playlist_capacity", "playlist_id": rejected[key],
               "key": key, "limit": limit} for oid, key in pending.items() if key in rejected]
    return [o for o in ops if pending.get(o.op_id) not in rejected], errors
