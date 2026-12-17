"""Интервальные метрики процесса, узла и cgroup v2. Вызывать вне обработки HTTP."""
from __future__ import annotations

import os
import re
import shutil
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path


def _read(path: Path) -> str:
    try:
        return path.read_text(encoding="ascii").strip()
    except (OSError, UnicodeError):
        return ""


def _unsigned(value: str) -> int | None:
    return int(value) if value.isascii() and value.isdecimal() and len(value) <= 24 else None


def _row_values(path: Path) -> dict[str, int]:
    result = {}
    for row in _read(path).splitlines():
        fields = row.split()
        if len(fields) >= 2 and (value := _unsigned(fields[1])) is not None:
            result[fields[0].removesuffix(":")] = value
    return result


def _host_cpu(proc: Path) -> tuple[int, int] | None:
    try:
        with (proc / "stat").open(encoding="ascii") as source:
            label, *fields = source.readline().split()
        # guest и guest_nice уже входят в user и nice. idle и iowait не загружают CPU.
        ticks = [int(value) for value in fields[:8]]
        if label == "cpu" and len(ticks) >= 4 and min(ticks) >= 0:
            return sum(ticks), sum(ticks[3:5])
    except (OSError, ValueError):
        pass
    return None


def _resident_bytes(proc: Path) -> int | None:
    fields = _read(proc / "self/statm").split()
    if len(fields) < 2 or (pages := _unsigned(fields[1])) is None:
        return None
    try:
        return pages * os.sysconf("SC_PAGE_SIZE")
    except (AttributeError, OSError, ValueError):
        return None


def _mount_path(value: str) -> Path:
    return Path(re.sub(r"\\([0-7]{3})", lambda match: chr(int(match[1], 8)), value))


def _cgroup_paths(proc: Path, mount: Path | None) -> tuple[Path, ...]:
    for line in _read(proc / "self/cgroup").splitlines():
        if line.startswith("0::/"):
            group = Path(line[3:])
            if ".." in group.parts:
                return ()
            break
    else:
        return ()

    if mount is None:
        candidates = []
        for line in _read(proc / "self/mountinfo").splitlines():
            before, delimiter, after = line.partition(" - cgroup2 ")
            fields = before.split()
            if delimiter and after and len(fields) >= 5:
                root, location = map(_mount_path, fields[3:5])
                if group.is_relative_to(root):
                    candidates.append((location / group.relative_to(root), location))
                elif group == Path("/"):
                    # В отдельном namespace cgroup может называться /,
                    # даже если mountinfo показывает её расположение на узле.
                    candidates.append((location, location))
    else:
        candidates = [(mount / group.relative_to("/"), mount)]

    # При нескольких mount point предпочитаем тот, из которого видны и предки.
    for leaf, root in sorted(candidates, key=lambda pair: len(pair[0].relative_to(pair[1]).parts), reverse=True):
        try:
            exists = leaf.is_dir()
        except OSError:
            continue
        if exists:
            paths = [leaf]
            while paths[-1] != root:
                paths.append(paths[-1].parent)
            return tuple(paths)
    return ()


def _capacity_count(value: str) -> int | None:
    total = 0
    for interval in value.split(","):
        start, sep, end = interval.partition("-")
        low = _unsigned(start)
        high = _unsigned(end) if sep else low
        if low is None or high is None or high < low:
            return None
        total += high - low + 1
    return total or None


def _cpu_capacity(paths: tuple[Path, ...]) -> tuple[float | None, float | None]:
    limits = []
    if host := os.cpu_count():
        limits.append(host)
    for path in paths:
        if cores := _capacity_count(_read(path / "cpuset.cpus.effective")):
            limits.append(cores)
        fields = _read(path / "cpu.max").split()
        if len(fields) == 2:
            limit, period = map(_unsigned, fields)
            if limit and period:
                limits.append(limit / period)
    container_capacity = min(limits, default=None)
    try:
        if affinity := len(os.sched_getaffinity(0)):
            limits.append(affinity)
    except (AttributeError, OSError):
        pass
    return min(limits, default=None), container_capacity


def _memory(proc: Path, paths: tuple[Path, ...]) -> tuple[int | None, int | None]:
    host = _row_values(proc / "meminfo")
    limits = [host["MemTotal"] * 1024] if "MemTotal" in host else []
    available = [host["MemAvailable"] * 1024] if "MemAvailable" in host else []
    for path in paths:
        limit = _unsigned(_read(path / "memory.max"))
        if limit is None:
            continue
        limits.append(limit)
        current = _unsigned(_read(path / "memory.current"))
        if current is not None:
            reclaimable = min(current, _row_values(path / "memory.stat").get("inactive_file", 0))
            available.append(max(0, limit - current + reclaimable))
    limit = min(limits, default=None)
    free = min(available, default=None)
    if free is not None and limit is not None:
        free = min(free, limit)
    return free, limit


def _volume(path: Path) -> dict[str, int | float | None]:
    candidate = path.absolute()
    for candidate in (candidate, *candidate.parents):
        try:
            used = shutil.disk_usage(candidate)
        except (FileNotFoundError, NotADirectoryError):
            continue
        except OSError:
            break
        if used.total > 0:
            return {"free_bytes": used.free, "total_bytes": used.total, "free_pct": round(used.free / used.total * 100, 2)}
        break
    return {"free_bytes": None, "total_bytes": None, "free_pct": None}


@dataclass(frozen=True)
class _CpuPoint:
    at: float
    process: float
    host: tuple[int, int] | None
    container: tuple[Path, int] | None


def _percentage(used: float, capacity: float) -> float | None:
    if used < 0 or capacity <= 0:
        return None
    return round(min(100.0, used / capacity * 100), 1)


class ResourceSampler:
    """Замеры с интервалом по монотонным часам; первый замер CPU служит базой."""

    def __init__(
        self, db_path: Path, files_dir: Path, backups_dir: Path, *,
        proc: Path = Path("/proc"), cgroup_mount: Path | None = None,
        clock: Callable[[], float] = time.monotonic, process_clock: Callable[[], float] = time.process_time,
    ) -> None:
        self.volumes = {"db": db_path.parent, "files": files_dir, "backups": backups_dir}
        self.proc, self.cgroup_mount = proc, cgroup_mount
        self.clock, self.process_clock = clock, process_clock
        self.previous: _CpuPoint | None = None

    def sample(self) -> dict:
        cgroups = _cgroup_paths(self.proc, self.cgroup_mount)
        usage = _row_values(cgroups[0] / "cpu.stat").get("usage_usec") if cgroups else None
        container = (cgroups[0], usage) if usage is not None else None
        point = _CpuPoint(self.clock(), self.process_clock(), _host_cpu(self.proc), container)
        previous, self.previous = self.previous, point
        process_pct = host_pct = container_pct = None
        if previous is not None and (elapsed := point.at - previous.at) > 0:
            process_capacity, container_capacity = _cpu_capacity(cgroups)
            if process_capacity:
                process_pct = _percentage(point.process - previous.process, elapsed * process_capacity)
            if point.host is not None and previous.host is not None:
                ticks = point.host[0] - previous.host[0]
                idle = point.host[1] - previous.host[1]
                if idle >= 0:
                    host_pct = _percentage(ticks - idle, ticks)
            if container_capacity and point.container is not None and previous.container is not None:
                if point.container[0] == previous.container[0]:
                    microseconds = point.container[1] - previous.container[1]
                    container_pct = _percentage(microseconds, elapsed * container_capacity * 1_000_000)
        memory_available, memory_limit = _memory(self.proc, cgroups)
        return {
            "cpu_process_pct": process_pct, "cpu_host_pct": host_pct, "cpu_container_pct": container_pct,
            "rss_bytes": _resident_bytes(self.proc), "memory_available_bytes": memory_available,
            "memory_limit_bytes": memory_limit, "volumes": {name: _volume(path) for name, path in self.volumes.items()},
        }
