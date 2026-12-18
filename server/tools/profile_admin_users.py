"""Measure ONLY a new synthetic database. Run with PYTHONPATH=server and developer test dependencies."""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import re
import secrets
import sqlite3
import tempfile
import threading
import time
from contextlib import closing
from pathlib import Path
from statistics import median

import httpx

from sonar import lyrics
from sonar.admin import payments, users
from sonar.config import Settings
from sonar.db import connect, now_ms, tx
from sonar.web import create_app


def seed(con):
    with tx(con):
        con.executemany("INSERT INTO users (id,number,login,username,display_name,created_at) VALUES (?,?,?,?,?,?)",
                        ((str(n), n, str(n), str(n), "test", n) for n in range(1200)))
        con.executemany("INSERT INTO events(user_id,device_id,platform,kind,service,at,day) "
                        "VALUES (?,?,'ios','play','sc',?,'2026-12-17')",
                        ((str(n % 60), str(n % 60), n) for n in range(72_000)))
        con.executemany("INSERT INTO plays(user_id,ref,artist,played_at,listened_ms) VALUES ('0',?,'fixture',?,60000)",
                        ((f"sc:{n % 20}", n) for n in range(2000)))
        con.executemany("INSERT INTO player_state(user_id,state_json) VALUES (?,?)",
                        ((str(n), json.dumps({"pad": "x" * 1800})) for n in range(1200)))
        con.executemany("INSERT INTO sync_rows(user_id,type,key,value_json,client_ts,rev) VALUES ('0','like',?,?,1,1)",
                        ((f"sc:{n}", json.dumps({"track": {"ref": f"sc:{n}", "title": "fixture"}})) for n in range(20)))


def profile_sql(con):
    for label, fn in (("list", lambda: users.listing(con)), ("card", lambda: users.card(con, "0")),
                      ("tracks", lambda: lyrics.user_tracks(con, "0", 20)), ("payments", lambda: payments.user_block(con, "0"))):
        fn()
        samples = []
        for _ in range(7):
            t = time.perf_counter()
            fn()
            samples.append((time.perf_counter() - t) * 1000)
        print(f"{label}: {median(samples):.2f} ms (median, n=7)")


async def profile_http(con, path):
    app = create_app(con, Settings(data_dir=path.parent))
    # No external accounts, notifications, network or production URL. A local fixture session only.
    cookie, csrf = secrets.token_hex(16), secrets.token_hex(16)
    auth = con.execute("SELECT id FROM admins").fetchone()[0]
    con.execute("UPDATE admins SET must_change=0 WHERE id=?", (auth,))
    con.execute("INSERT INTO admin_sessions(token_hash,admin_id,csrf,created_at,expires_at) VALUES (?,?,?,?,?)",
                (hashlib.sha256(cookie.encode()).hexdigest(), auth, csrf, now_ms(), now_ms() + 60_000))
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://fixture",
                                 cookies={"sonar_admin": cookie}) as client:
        for action in ("sub", "revoke_sub"):
            html = (await client.get("/admin/users/0")).text
            match = re.search(f'action="[^"]+/{action}">\\s*<input type="hidden" name="operation" value="([^"]+)"', html)
            data = {"csrf": csrf, "plan": "echo", "days": "1", "confirm": "1"}
            if match:  # Running the same driver against the pre-receipt baseline.
                data["operation"] = match.group(1)
            with closing(sqlite3.connect(path, check_same_thread=False)) as blocker:
                blocker.execute("BEGIN IMMEDIATE")
                timer = threading.Timer(.180, blocker.rollback)
                timer.start()
                try:
                    t = time.perf_counter()
                    post = asyncio.create_task(client.post(f"/admin/users/0/{action}", data=data))
                    await asyncio.sleep(.010)
                    wake = (time.perf_counter() - t) * 1000
                    a, b = await asyncio.gather(client.get("/admin/users"), client.get("/admin/users/0"))
                    assert a.status_code == b.status_code == 200
                    get_at = (time.perf_counter() - t) * 1000
                    r = await post
                    assert r.status_code == 303 and "?m=sub_" in r.headers["location"]
                    print(f"{action} with 180ms write lock: 10ms timer woke at {wake:.1f}ms; "
                          f"parallel list + detail ready at {get_at:.1f}ms; all done at {(time.perf_counter()-t)*1000:.1f}ms")
                finally:
                    timer.join()


def main():
    logging.getLogger("sonar.web").setLevel(logging.ERROR)  # Don't print ephemeral fixture credentials.
    with tempfile.TemporaryDirectory() as work:
        path = Path(work) / "fixture.db"
        with closing(connect(path)) as con:
            seed(con)
            profile_sql(con)
            asyncio.run(profile_http(con, path))


if __name__ == "__main__":
    main()
