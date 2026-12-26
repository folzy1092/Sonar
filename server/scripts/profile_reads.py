"""X04. Профиль запросов на новой SQLite :memory:. Из каталога server: python scripts/profile_reads.py."""
import argparse
import base64
from contextlib import closing
import hashlib
import json
import math
from pathlib import Path
import platform
import re
import sqlite3
import statistics
import sys
from time import perf_counter_ns, thread_time_ns

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from sonar import collab, dm, friends, groups, profile_look, public_profile, rooms, sync  # noqa: E402
from sonar.db import connect, tx  # noqa: E402

NOW = 1800000000000


def populate(con, n):
    """Одни и те же авторы, каждый на месте отдельного владельца. Подписки — только строки тестовой БД."""
    with tx(con):
        for i in range(2*n + 1):
            uid = f"u{i:03}"
            con.execute("INSERT INTO users (id, number, login, username, display_name, created_at) VALUES (?,?,?,?,?,?)",
                        (uid, i+1, uid, uid, f"Person {i}", NOW))
            png = b"\x89PNG\r\n\x1a\n" + bytes([i % 256]) * 2048
            sync.put(con, uid, "setting", "profile.avatar", "data:image/png;base64," + base64.b64encode(png).decode(), NOW)
        con.execute("INSERT INTO rooms (id, host_id, leader_id, anchor_ts, created_at) VALUES ('r','u000','u000',?,?)", (NOW, NOW))
        con.execute("INSERT INTO dm_threads (id, created_at) VALUES ('d',?)", (NOW,))
        con.execute("INSERT INTO dm_members (thread_id,user_id) VALUES ('d','u000'),('d','u001')")
        sync.put(con, "u000", "playlist", "p", {"name": "Studio"}, NOW)
        for i in range(n+1):
            uid = f"u{i:03}"
            if i < rooms.ROOM_MAX_MEMBERS_DEEP:
                con.execute("INSERT INTO room_members (room_id, user_id, joined_at) VALUES ('r',?,?)", (uid, i))
            if i <= collab.MEMBERS_MAX:
                con.execute("INSERT INTO playlist_collab VALUES ('p',?,?,?)", (uid, "owner" if i == 0 else "member", i))
            if i == 0:
                continue
            track = {"title": f"Track {i}", "artist": f"Artist {i}"}
            ref = f"sc:{i}"
            sync.put(con, "u000", "like", ref, {"added_at": NOW-i, "track": track}, NOW)
            con.execute("INSERT INTO friends (a, b, since) VALUES ('u000',?,?)", (uid, NOW-i))
            state = json.dumps({"ref": ref, "track": track, "is_playing": True})
            con.execute("INSERT INTO player_state (user_id, heartbeat_at, state_json) VALUES (?,?,?)", (uid, NOW-i, state))
            owner = f"u{i+n:03}"
            con.execute("INSERT INTO subscriptions (user_id, plan, kind, source, started_at, ends_at, created_at)"
                        " VALUES (?, 'echo', 'new', 'fixture', 1, 4102444800000, 1)", (owner,))
            con.execute("INSERT INTO sub_seats (member_id, owner_id, added_at) VALUES (?,?,?)", (uid, owner, NOW))
            con.execute("INSERT INTO group_messages (id,chat_id,from_id,text,sent_at) VALUES (?,'public',?,'test',?)",
                        (f"g{i}", uid, NOW-i))
            con.execute("INSERT INTO dm_messages (id,thread_id,from_id,text,sent_at) VALUES (?,'d','u001','test',?)",
                        (f"m{i}", NOW-i))
            con.execute("INSERT INTO dm_attachments VALUES (?,0,'track',?)", (f"m{i}", json.dumps({"ref": ref})))


def reads(con):
    return {
        "snapshot": lambda: sync.snapshot_page(con, "u000", 0, sync.PULL_BUDGET),
        "likes": lambda: public_profile.likes_page(con, "u000", "u001", 0, 50),
        "collab": lambda: collab.playlist_json(con, "p", "u000"),
        "room": lambda: rooms.for_member(con, "r", "u000"),
        "friends": lambda: friends.listing(con, "u000", "u000"),
        "playing": lambda: friends.now_listening(con, "u000", NOW),
        "group": lambda: groups.messages(con, "u000", "public", None),
        "dm": lambda: dm.message_page(con, "u000", "d", None, 50, None),
    }


def trace_read(con, read):
    sql = []
    con.set_trace_callback(sql.append)
    try:
        value = read()
    finally:
        con.set_trace_callback(None)
    return value, [q for q in sql if q.lstrip().upper().startswith(("SELECT", "WITH"))]


def plans(con, sql):
    distinct = {}
    for q in sql:
        key = re.sub(r"'[^']*'|\b\d+\b", "?", q)
        if key not in distinct:
            distinct[key] = {"sql": key, "count": 0,
                             "plan": [r[3] for r in con.execute("EXPLAIN QUERY PLAN " + q)]}
        distinct[key]["count"] += 1
    return list(distinct.values())


def cold():
    # Только кэш разбора картинок. Соединение, подготовленные выражения и данные SQLite остаются тёплыми.
    profile_look._cache.clear()
    profile_look._cache_bytes = 0


def profile(con, read, repeat, reset):
    cold()
    if not reset:
        read()
    value, sql = trace_read(con, read)
    ticks, cpu = [], []
    for _ in range(repeat):
        if reset:
            cold()
        cpu_start = thread_time_ns()
        start = perf_counter_ns()
        current = read()
        ticks.append((perf_counter_ns() - start) / 1000)
        cpu.append((thread_time_ns() - cpu_start) / 1000)
        if current != value:
            raise RuntimeError("Повторное чтение вернуло другой ответ")
    payload = json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
    return {"selects": len(sql), "response_sha256": hashlib.sha256(payload).hexdigest(),
            "min_us": min(ticks), "median_us": statistics.median(ticks),
            "p95_us": sorted(ticks)[math.ceil(.95 * repeat) - 1], "max_us": max(ticks),
            "cpu_p95_us": sorted(cpu)[math.ceil(.95 * repeat) - 1], "cpu_samples_us": cpu,
            "samples_us": ticks, "plans": plans(con, sql)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repeat", type=int, default=21)
    args = parser.parse_args()
    if args.repeat < 1:
        parser.error("--repeat должен быть положительным")
    report = {"python": platform.python_version(), "sqlite": sqlite3.sqlite_version, "cpu": platform.machine(),
              "repeat": args.repeat, "fixture_time": NOW, "samples": {}}
    for count in [1, 50]:
        with closing(connect(":memory:")) as con:
            populate(con, count)
            report["samples"][count] = {
                k: {t: profile(con, read, args.repeat, t == "cold") for t in ["cold", "warm"]}
                for k, read in reads(con).items()
            }
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
