"""Сборки для людей: платформа → канал → ветки версий `X.Y.x` → сборки по Z (WEB_ACCOUNT Э9).

Чистая группировка без базы: её читают админка (`admin/web.py`) и бот (`bot/publishing.py`).
Версия `X.Y.Z` — из `Build.version`. Номер сборки CI в ветку и в порядок версий не идёт; он нужен только чтобы
отличить две сборки одной версии: у Windows это `+N` / `-bN` в версии, у iPhone — `Build.build`.
"""
from __future__ import annotations

import re
from collections.abc import Iterable

from .builds import CHANNELS, Build

# X.Y.Z в начале; дальше — `+45`, `-b45` или что угодно, это номер сборки, а не версия
_VERSION = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)(.*)$")
_BUILD_TAIL = re.compile(r"(?:\+|-b|-build)(\d+)")
OTHER = "прочее"   # ветка для версий, которые не разобрались как X.Y.Z; в списке — в самом низу

CHANNEL_LABELS = {"release": "Для всех", "beta": "Бета", "dev": "Только мне"}


def parse_version(b: Build) -> tuple[int, int, int] | None:
    """(X, Y, Z) из версии сборки; не разобралась — None."""
    m = _VERSION.match((b.version or "").strip())
    return (int(m[1]), int(m[2]), int(m[3])) if m else None


def build_number(b: Build) -> int:
    """Номер сборки CI: iPhone — `Build.build`, Windows — число после `+` / `-b` в версии; нет — 0."""
    if b.build is not None:
        return b.build
    m = _BUILD_TAIL.search(_VERSION.sub(r"\4", (b.version or "").strip()))
    return int(m[1]) if m else 0


def branch_of(b: Build) -> str:
    v = parse_version(b)
    return f"{v[0]}.{v[1]}.x" if v else OTHER


def _order(b: Build) -> tuple[int, int, int]:
    """Свежая сверху: сначала Z, потом номер сборки, потом время выпуска."""
    v = parse_version(b)
    return (v[2] if v else 0, build_number(b), b.published_at)


def _branch_key(name: str) -> tuple[int, int, int]:
    """Ветки свежая сверху (`1.10.x` выше `1.9.x`); «прочее» — последнее."""
    if name == OTHER:
        return (0, 0, 0)
    x, y, _ = name.split(".")
    return (1, int(x), int(y))


def channels_of(all_builds: Iterable[Build]) -> dict[tuple[str, str], list[str]]:
    """(платформа, тег) → каналы, где сборка есть и не отозвана, в порядке release, beta, dev."""
    seen: dict[tuple[str, str], set[str]] = {}
    for b in all_builds:
        if not b.revoked:
            seen.setdefault((b.platform, b.tag), set()).add(b.channel)
    return {key: [c for c in CHANNELS if c in found] for key, found in seen.items()}


def group(all_builds: Iterable[Build], platform: str, channel: str) -> list[dict]:
    """Сборки одной платформы и канала по веткам, ветки свежая сверху.

    → [{branch: "1.2.x", builds: [Build, …свежая сверху], released_in: {tag: [каналы, где сборка уже есть]}}]."""
    all_builds = list(all_builds)
    where = channels_of(all_builds)
    by_branch: dict[str, list[Build]] = {}
    for b in all_builds:
        if b.platform == platform and b.channel == channel:
            by_branch.setdefault(branch_of(b), []).append(b)
    return [{"branch": name,
             "builds": (rows := sorted(by_branch[name], key=_order, reverse=True)),
             "released_in": {b.tag: where.get((platform, b.tag), []) for b in rows}}
            for name in sorted(by_branch, key=_branch_key, reverse=True)]


def fresh(branch: dict) -> Build | None:
    """Последняя не отозванная сборка ветки — её и выпускает «Выпустить свежую»."""
    return next((b for b in branch["builds"] if not b.revoked), None)


def count_label(n: int) -> str:
    """«1 сборка», «2 сборки», «5 сборок», «21 сборка»."""
    if n % 10 == 1 and n % 100 != 11:
        word = "сборка"
    elif 2 <= n % 10 <= 4 and not 12 <= n % 100 <= 14:
        word = "сборки"
    else:
        word = "сборок"
    return f"{n} {word}"


def branch_title(branch: dict) -> str:
    """«1.1.x — 5 сборок»."""
    return f"{branch['branch']} — {count_label(len(branch['builds']))}"


def releasable_to(channel: str) -> tuple[str, ...]:
    """Куда можно перевести сборку из канала: dev → beta, release; beta → release; release — никуда."""
    return {"dev": ("beta", "release"), "beta": ("release",)}.get(channel, ())
