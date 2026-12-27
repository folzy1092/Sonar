#!/usr/bin/env python3
"""TRIAL18. Helium и изолированное приложение U05 на запущенном симуляторе iOS."""
import argparse
from pathlib import Path
import runpy
import subprocess
import tempfile
import re
import uuid

scripts = Path(__file__).resolve().parent
probe = runpy.run_path(str(scripts / 'test-deep-link-simulator.py'))
browser = runpy.run_path(str(scripts.parents[1] / 'site/tests/share_return.py'))


def verify(root, device):
    scheme = "u05-" + uuid.uuid4().hex
    bundle = "local.sonar." + scheme
    def sim(command, *args, check=True):
        return subprocess.run(["xcrun", "simctl", command, device, *args],
                              check=check, capture_output=True, text=True, timeout=60)

    def deliver(url, installed):
        assert url.startswith("sonar://playlist/")
        target = scheme + url.removeprefix("sonar")
        if not installed:
            assert sim("get_app_container", bundle, check=False).returncode != 0
            failed = sim("openurl", target, check=False)
            missing = "-10814" in failed.stderr or "LSApplicationWorkspaceErrorDomain, code=115" in failed.stderr
            assert failed.returncode != 0 and missing, failed
            return
        code = url.split('/')[-1]
        assert re.fullmatch(r'[A-Za-z0-9_-]{1,80}', code)
        # Устанавливаем только стенд и открываем ту же ссылку штатным системным вызовом XCTest.
        # Переход проверяет текст на экране, один номер события и точный публичный код.
        case = ("playlist/" + code, "playlist " + code)
        target_dir = root / code
        target_dir.mkdir()
        probe["build"](target_dir, bundle, scheme, scenarios=[[case]])
        probe["run"](target_dir, device, bundle)
        assert sim("get_app_container", bundle, check=False).returncode != 0
    browser["main"](deliver)


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--device", required=True, help="UDID запущенного симулятора")
    with tempfile.TemporaryDirectory(prefix="sonar-t18-") as temp:
        verify(Path(temp), args.parse_args().device)
