"""SVC-01. Два установленных тестовых клиента и временный FastAPI.

Запускать из корня с подготовленной сборкой build-for-testing и APK debug + androidTest
в одноразовом AVD. python shared/studio/sync_pair.py emulator-5588 /tmp/ios-project <udid> build/SVCPairDD
Транспорт в тестах заменён файлами, прокси не слушает сеть, учётные данные остаются в памяти.
"""
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "server"))
from sonar import sync
from sonar.config import Settings
from sonar.db import connect
from sonar.web import create_app


def main(serial, ios, udid, derived):
    assert re.fullmatch(r"emulator-\d+", serial)
    adb = ["adb", "-s", serial]
    app = "com.folzy.sonar"
    runner = app + ".test/" + app + ".core.importer.ImportRecoveryCheck"
    assert b"sdk" in subprocess.check_output([*adb, "shell", "getprop", "ro.product.model"]).lower()
    with tempfile.TemporaryDirectory(prefix="sonar-pair-") as tmp:
        con = connect(":memory:")
        sync.PULL_BUDGET = 300
        with TestClient(create_app(con, Settings(data_dir=Path(tmp)))) as api:
            headers = {}
            for platform, method in (("ios", "register"), ("android", "login")):
                reply = api.post("/api/auth/" + method, json={
                    "login": "pairtest", "password": "local-test-only",
                    "device": {"id": platform + "-pair", "platform": platform, "name": platform},
                })
                assert reply.is_success, reply.status_code
                headers[platform] = {"Authorization": "Bearer " + reply.json()["session"]}
            apple = subprocess.Popen([
                "xcodebuild", "test-without-building", "-project", "Sonar.xcodeproj", "-scheme", "Sonar",
                "-destination", "id=" + udid, "-derivedDataPath", derived, "-parallel-testing-enabled", "NO",
                "-only-testing:SonarTests/PlaylistSyncTests/testPairedReconnect", "CODE_SIGNING_ALLOWED=NO",
            ], cwd=ios, env=dict(os.environ, TEST_RUNNER_SONAR_SYNC_PAIR=tmp))
            android = None
            index = {"ios": 0, "android": 0}
            lost = None
            cut = False
            final = None
            side = "ios"
            while True:
                index[side] += 1
                name = f"{side}-{index[side]}"
                start = time.monotonic()
                while time.monotonic() - start < 75:
                    if apple.poll() is not None:
                        raise RuntimeError(f"XCTest завершён до {name}")
                    if side == "ios":
                        path = Path(tmp, name + ".request")
                        if path.exists():
                            request = json.loads(path.read_bytes())
                            break
                    else:
                        if android.poll() is not None:
                            raise RuntimeError("Ранний выход Android: " + android.stdout.read()[:400])
                        read = subprocess.run([*adb, "exec-out", "run-as", app, "cat", f"cache/sonar-pair/{name}.request"],
                                              capture_output=True, timeout=5)
                        if read.stdout.startswith(b"{"):
                            request = json.loads(read.stdout)
                            break
                    time.sleep(.09)
                else:
                    raise TimeoutError(name)
                print(name, list(request), flush=True)
                if request.get("phase") == "replayed":
                    assert lost and not android
                    android = subprocess.Popen([*adb, "shell", "am", "instrument", "-w", "-e", "mode", "sync-pair", runner],
                                                stdout=subprocess.PIPE, text=True)
                    waiting = name
                    side = "android"
                    continue
                if "ops" in request:
                    r = api.post("/api/sync/push", json=request, headers=headers[side])
                    assert r.status_code == 200, r.status_code
                    data = r.content
                    assert r.json()["applied"] == [op["op_id"] for op in request["ops"]]
                    if lost is None:
                        assert side == "ios" and len(request["ops"]) == 5
                        lost = (request, r.json()["rev"])
                        data = b"{"
                    elif side == "ios":
                        assert lost == (request, r.json()["rev"])
                elif "since" in request:
                    r = api.get("/api/sync/pull", params=request, headers=headers[side])
                    assert r.status_code == 200
                    data = r.content
                    if side == "android" and not cut and request["since"] > 0:
                        data = data[:len(data) // 2]
                        cut = True
                else:
                    assert cut and request["revision"] > lost[1]
                    data = b"{}"
                    if side == "android":
                        final = request["revision"]
                    else:
                        assert request["revision"] == final
                if side == "ios":
                    write(tmp, name, data)
                    if "revision" in request:
                        break
                else:
                    encoded = base64.b64encode(data).decode("ascii")
                    cmd = f"cd cache/sonar-pair && echo {encoded} | base64 -d > response && mv response {name}.reply"
                    subprocess.run([*adb, "shell", f"run-as {app} sh -c '{cmd}'"], check=True, timeout=5)
                    if final is not None:
                        output = android.communicate(timeout=10)[0]
                        assert "PASS SVC-01" in output, output[:400]
                        side = "ios"
                        write(tmp, waiting, b"{}")
            assert apple.wait(timeout=45) == 0
            rows = con.execute("SELECT key, value_json FROM sync_rows WHERE type='playlist_item'").fetchall()
            kept = [(r["key"], json.loads(r["value_json"])) for r in rows if r["value_json"]]
            ordered = sorted(((key, value) for key, value in kept if value), key=lambda pair: pair[1]["position"])
            assert [value["ref"] for _, value in ordered] == ["sc:2", "sc:1", "sc:3"]
            assert ordered[1][0].endswith("_r2")
            print("SVC-01 OK", index, "revision", final, [key for key, _ in ordered])


def write(folder, name, data):
    tmp = Path(folder, name + ".tmp")
    tmp.write_bytes(data)
    tmp.rename(Path(folder, name + ".reply"))


if __name__ == "__main__":
    main(*sys.argv[1:])
