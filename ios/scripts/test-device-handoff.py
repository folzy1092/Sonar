#!/usr/bin/env python3
"""P06/P07. Два клиента Swift против exchange с временной SQLite. Без HTTP, AV и учётных данных."""
from pathlib import Path
from types import SimpleNamespace
import json
import re
import secrets
import sqlite3
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[2]
server = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "server/sonar"
handoff = (server / "api/handoff.py").read_text()
db = (server / "db.py").read_text()
con = sqlite3.connect(":memory:")
con.row_factory = sqlite3.Row
i = db.index("CREATE TABLE IF NOT EXISTS playback_handoffs")
con.execute(db[i:db.index(";", i)])
clock = 1000
sessions = SimpleNamespace(PLATFORMS={"ios"}, device_row=lambda db, uid, name: {"platform": "ios", "id": name})
api = dict(json=json, re=re, sessions=sessions, secrets=secrets, now_ms=lambda: clock, ApiError=ValueError)
exec(compile(handoff[handoff.index("ACTIVE = "):], "handoff.py", "exec"), api)
playback = root / "ios/Sonar/Playback"
transport = (playback / "PlaybackEngine.swift").read_text()
swift = (root / "ios/scripts/test-device-handoff.swift").read_text()
start = transport.index("extension DeviceHandoff {")
swift += "\n" + transport[start:transport.index("\n}", transport.index("final class Transfer: HandoffPlayer", start)) + 2]
with tempfile.TemporaryDirectory() as folder:
    source = Path(folder) / "Checks.swift"
    source.write_text(swift)
    out = Path(folder) / "checks"
    subprocess.run(["xcrun", "swiftc", "-swift-version", "6", source, playback / "DeviceHandoff.swift",
                    playback.parent / "Core/Account/PrivateSession.swift", "-o", out], check=True)
    with subprocess.Popen([out], stdout=subprocess.PIPE, stdin=subprocess.PIPE, text=True) as process:
        count = 0
        for line in process.stdout:
            if line.startswith("PASS"):
                print(line.strip())
                continue
            sender, encoded = line.strip().split(" ", 1)
            if sender == "reset":
                con.execute("DELETE FROM playback_handoffs")
                result = {}
            else:
                body = json.loads(encoded)
                assert set(body) <= {"id", "target", "action", "position_ms", "track", "ref", "duration_ms"}
                if body["action"] == "offer":
                    assert set(body["track"]) == {"title", "artist", "ref", "duration_ms", "explicit"}
                if sender == "expire":
                    sender = "target"
                    clock += 16000
                s = SimpleNamespace(user_id="one", id=sender, device_id=sender)
                try:
                    result = api["exchange"](con, s, body)
                except ValueError as conflict:
                    # Отмена источника опередила ready. API возвращает 409,
                    # клиент сверяет status той же попытки.
                    assert conflict.args[:2] == (409, "handoff_conflict")
                    result = {"code": conflict.args[1]}
                count += 1
            process.stdin.write(json.dumps(result) + "\n")
            process.stdin.flush()
        assert process.wait(timeout=20) == 0
        print("server exchange:", count)
