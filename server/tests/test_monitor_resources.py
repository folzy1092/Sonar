import os
import shutil
from pathlib import Path
from types import SimpleNamespace

import pytest

from sonar.monitor_resources import ResourceSampler


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="ascii")


def test_cpu_intervals_and_nested_cgroup_limits(tmp_path, monkeypatch):
    proc = tmp_path / "proc"
    cgroup = tmp_path / "group mounts"
    team = cgroup / "team"
    leaf = team / "sonar"
    _write(proc / "self/cgroup", "0::/delegated/team/sonar\n")
    escaped_mount = str(cgroup).replace(" ", "\\040")
    _write(proc / "self/mountinfo", f"7 6 0:27 /delegated {escaped_mount} ro - cgroup2 cgroup rw\n")
    _write(proc / "self/statm", "280 100 10 0 0 0 0\n")
    _write(proc / "stat", "cpu 100 0 50 850 0 0 0 0 0 0\n")
    _write(proc / "meminfo", "MemTotal: 98304 kB\nMemAvailable: 65536 kB\n")
    _write(leaf / "cpuset.cpus.effective", "0-3,6,7\n")
    _write(leaf / "cpu.max", "400000 100000\n")
    _write(team / "cpu.max", "250000 100000\n")
    _write(cgroup / "cpu.max", "max 100000\n")
    _write(leaf / "cpu.stat", "usage_usec 500000\nuser_usec 300000\n")
    mib = 1024**2
    for path, limit, current, cache in [(leaf, 20, 12, 2), (team, 32, 29, 1)]:
        _write(path / "memory.max", f"{limit * mib}\n")
        _write(path / "memory.current", f"{current * mib}\n")
        _write(path / "memory.stat", f"inactive_file {cache * mib}\n")
    monkeypatch.setattr(os, "cpu_count", lambda: 16)
    monkeypatch.setattr(os, "sched_getaffinity", lambda _: set(range(8)), raising=False)
    monkeypatch.setattr(os, "sysconf", lambda _: 4096, raising=False)

    sampler = ResourceSampler(
        tmp_path / "db/sonar.db", tmp_path / "files", tmp_path / "backup",
        proc=proc, clock=iter([10.0, 12.0]).__next__, process_clock=iter([4.0, 6.5]).__next__,
    )
    initial = sampler.sample()
    assert initial["cpu_process_pct"] is initial["cpu_host_pct"] is initial["cpu_container_pct"] is None
    _write(proc / "stat", "cpu 130 0 60 910 0 0 0 0 20 0\n")
    _write(leaf / "cpu.stat", "usage_usec 4500000\n")
    metrics = sampler.sample()
    assert metrics["cpu_process_pct"] == 50.0
    assert metrics["cpu_container_pct"] == 80.0
    assert metrics["cpu_host_pct"] == 40.0
    assert metrics["rss_bytes"] == 409600
    assert metrics["memory_limit_bytes"] == 20 * mib
    assert metrics["memory_available_bytes"] == 4 * mib


def test_absent_proc_data_and_unknown_volumes_are_nullable(tmp_path, monkeypatch):
    def denied(_):
        raise PermissionError("test")

    monkeypatch.setattr(shutil, "disk_usage", denied)
    metrics = ResourceSampler(tmp_path / "sonar.db", tmp_path / "files", tmp_path / "backups",
                              proc=tmp_path / "unknown").sample()
    assert all(value is None for name, value in metrics.items() if name != "volumes")
    assert metrics["volumes"] == dict.fromkeys(
        ("db", "files", "backups"), {"free_bytes": None, "total_bytes": None, "free_pct": None},
    )


def test_missing_paths_use_nearest_existing_parent_with_correct_volumes(tmp_path, monkeypatch):
    files = tmp_path / "support_files"
    files.mkdir()
    asked = []

    def usage(path):
        asked.append(path)
        if not path.exists():
            raise FileNotFoundError
        if path == files:
            return SimpleNamespace(total=400, free=20)
        return SimpleNamespace(total=200, free=50)

    monkeypatch.setattr(shutil, "disk_usage", usage)
    metrics = ResourceSampler(tmp_path / "db/data/sonar.db", files, tmp_path / "copies",
                              proc=tmp_path / "missing-proc").sample()
    assert metrics["volumes"] == {
        "db": {"free_bytes": 50, "total_bytes": 200, "free_pct": 25.0},
        "files": {"free_bytes": 20, "total_bytes": 400, "free_pct": 5.0},
        "backups": {"free_bytes": 50, "total_bytes": 200, "free_pct": 25.0},
    }
    assert asked[:3] == [tmp_path / "db/data", tmp_path / "db", tmp_path]


def test_counter_reset_and_zero_interval_do_not_forge_cpu_load(tmp_path, monkeypatch):
    proc, mount = tmp_path / "proc", tmp_path / "cgroups"
    _write(proc / "self/cgroup", "0::/sonar\n")
    _write(proc / "stat", "cpu 100 0 0 500\n")
    _write(mount / "sonar/cpu.stat", "usage_usec 100\n")
    _write(mount / "sonar/cpu.max", "100000 100000\n")
    monkeypatch.setattr(os, "cpu_count", lambda: 4)
    sampler = ResourceSampler(
        tmp_path / "sonar.db", tmp_path / "files", tmp_path / "backups",
        proc=proc, cgroup_mount=mount, clock=iter([1.0, 1.0, 2.0]).__next__,
        process_clock=iter([1.0, 2.0, 3.0]).__next__,
    )
    sampler.sample()
    assert sampler.sample()["cpu_process_pct"] is None
    _write(proc / "stat", "cpu 1 0 0 5\n")
    _write(mount / "sonar/cpu.stat", "usage_usec 1\n")
    metrics = sampler.sample()
    assert metrics["cpu_host_pct"] is metrics["cpu_container_pct"] is None
    assert metrics["cpu_process_pct"] == 100


@pytest.mark.skipif(not Path("/proc/self/statm").is_file(), reason="требуется /proc")
def test_real_local_sample(tmp_path):
    sampler = ResourceSampler(tmp_path / "sonar.db", tmp_path / "files", tmp_path / "backups")
    metrics = sampler.sample()
    assert metrics["rss_bytes"] > 0
    assert 0 <= metrics["memory_available_bytes"] <= metrics["memory_limit_bytes"]
    assert all(volume["total_bytes"] > 0 for volume in metrics["volumes"].values())
    assert sampler.sample()["cpu_process_pct"] is not None
