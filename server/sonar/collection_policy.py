"""Эксперимент Q1–Q5, Q9. Только локальные проверки. HTTP и оплата его не включают."""
from __future__ import annotations

import json
import sqlite3
from collections import defaultdict
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Literal

if TYPE_CHECKING:
    from .sync import Op


@dataclass(frozen=True)
class CollectionPolicy:
    mode: Literal["free", "deep", "off"] = "off"
    version = 1

    @property
    def capacity(self) -> int | None:
        return {"off": None, "free": 500, "deep": 2000}[self.mode]

    def space(self, count: int) -> int | None:
        return None if self.capacity is None else max(0, self.capacity - count)

    def playable(self, ordered_ids: list[str]) -> set[str]:
        # Исходный список обязателен целиком. Старое наследие Deep пока доступно.
        return set(ordered_ids[:500] if self.mode == "free" else ordered_ids)


@dataclass
class Trial:
    policy: CollectionPolicy
    rejected: dict[str, str] = field(default_factory=dict)


def partition(con: sqlite3.Connection, uid: str, ops: list[Op], policy: CollectionPolicy,
              protected_likes: set[str]) -> tuple[list[Op], dict[str, str]]:
    """Расчёт внутри транзакции push. Замена откладывается вместе с удалением исходных записей.

    Поддержаны личные списки. Для совместных договор владельца ещё не определён.
    Возвращаем причину по op_id, чтобы отправитель сохранил исходные правки до решения.
    """
    if policy.capacity is None or not ops:
        return ops, {}
    shared = {row[0] for row in con.execute("SELECT playlist_id FROM playlist_collab WHERE user_id=?", (uid,))}
    seen = {row[0] for row in con.execute(
        f"SELECT op_id FROM sync_ops WHERE user_id=? AND op_id IN ({','.join('?' for _ in ops)})",
        (uid, *(o.op_id for o in ops)))}
    existing = defaultdict(set)
    parents = {}
    for row in con.execute("SELECT type, key, value_json FROM sync_rows WHERE user_id=? AND value_json IS NOT NULL"
                           " AND type IN ('playlist','playlist_item','like')", (uid,)):
        kind, key, raw = row
        value = json.loads(raw)
        if not isinstance(value, dict):
            continue
        if kind == "playlist_item":
            pid = value.get("playlist_id")
            if isinstance(pid, str):
                parents[key] = pid
                existing[kind, pid].add(key)
        elif ((kind == "playlist" and key not in shared)
              or (kind == "like" and value.get("kind", "track") == "track")):
            existing[kind, ""].add(key)

    # Считаем конечное состояние ключа, не количество операций. Повтор уже принятой
    # операции всё равно попадёт в applied, даже если мест больше нет.
    changes = defaultdict(dict)
    grouped = defaultdict(list)
    rejected = {}
    for op in ops:
        if op.op_id in seen:
            continue
        seen.add(op.op_id)
        kind, key, value = op.type, op.key, op.value
        if kind not in ("playlist_item", "playlist", "like"):
            continue
        if value is not None and not isinstance(value, dict):
            rejected[op.op_id] = "invalid_row"
            continue
        pid = ""
        if kind == "playlist_item":
            pid = parents.get(key) if value is None else value.get("playlist_id")
            if value is None and pid is None:
                continue
            if not isinstance(pid, str) or not pid or parents.setdefault(key, pid) != pid:
                rejected[op.op_id] = "playlist_conflict"
                continue
            if pid in shared:
                continue
        elif kind == "playlist" and key in shared:
            continue
        elif kind == "like":
            if key in protected_likes and value is None:
                continue
            if value and value.get("kind", "track") != "track":
                continue
        changes[kind, pid][key] = value is not None
        grouped[kind, pid].append(op)

    limits = {"playlist_item": policy.capacity}
    if policy.mode == "free":
        limits.update(playlist=5, like=500)
    for group, edits in changes.items():
        kind, pid = group
        if kind not in limits:
            continue
        before = existing[group]
        removed = {k for k, active in edits.items() if not active and k in before}
        added = {k for k, active in edits.items() if active and k not in before}
        # Старый сверхлимитный список разрешено сокращать и переупорядочивать.
        # Если замена не помещается, нельзя применить только её удаляющую часть.
        if not added or len(before) - len(removed) + len(added) <= limits[kind]:
            continue
        for op in grouped[group]:
            if op.key in added or op.key in removed:
                rejected[op.op_id] = kind + "_limit"
        if kind == "playlist":
            for key in added | removed:
                for child in grouped.get(("playlist_item", key), ()):
                    rejected[child.op_id] = "playlist_limit"
    return [o for o in ops if o.op_id not in rejected], rejected
