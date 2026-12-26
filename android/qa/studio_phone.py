"""Снять живой маршрут на созданном для CI AVD. Исходное условие задаёт studio_fixture.py."""
from pathlib import Path
import os
import re
import subprocess
import sys
import time
from xml.etree import ElementTree as ET

APP = "com.folzy.sonar"


def adb(*args, binary=False):
    data = subprocess.check_output(["adb", "-s", "emulator-5582", *args], timeout=24)
    return data if binary else data.decode().strip()


def point(tree, labels, bottom=False):
    matches = []
    for node in tree.iter("node"):
        if node.get("package") != APP:
            continue
        if not any(label in labels for label in (node.get("text"), node.get("content-desc"))):
            continue
        x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.get("bounds")))
        if x2 > x1 and y2 > y1:
            matches.append(((x1 + x2) // 2, (y1 + y2) // 2))
    if matches:
        return sorted(matches, key=lambda p: p[1], reverse=bottom)[0]


def find(*labels, bottom=False):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        result = adb("exec-out", "uiautomator", "dump", "/dev/tty")
        if "<hierarchy" in result and "</hierarchy>" in result:
            xml = result[result.index("<hierarchy"):result.index("</hierarchy>") + len("</hierarchy>")]
            pos = point(ET.fromstring(xml), labels, bottom)
            if pos:
                print(labels[0], pos)
                return pos
        time.sleep(0.6)
    raise AssertionError(labels)


def tap(*labels, bottom=False):
    x, y = find(*labels, bottom=bottom)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(1.4)


def record(out):
    if (os.environ.get("GITHUB_REF") != "refs/heads/dev" or os.environ.get("RUNNER_ENVIRONMENT") != "github-hosted" or
            adb("shell", "getprop", "ro.boot.qemu.avd_name") != "SonarStudioCI" or
            adb("shell", "settings", "get", "global", "airplane_mode_on") != "1"):
        raise SystemExit("Только изолированный CI AVD ветки dev")

    def snap(name):
        (out / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p", binary=True))

    source = out.parent / "phone.webm"
    movie = out / "phone.mp4"
    result = adb("emu", "screenrecord", "start", "--size", "720x1560", "--bit-rate", "2200000",
                 "--fps", "18", "--time-limit", "170", str(source))
    if "KO:" in result:
        raise RuntimeError(result)
    try:
        adb("shell", "am", "start", "-W", "-n", APP + "/.SonarActivity")
        find("Alpine")
        snap("home")
        tap("Alpine")
        tap("Horizon / Alpine")
        find("Pause", "Пауза")
        snap("album")
        tap("Horizon / Alpine", bottom=True)
        find("Sound", "Звук")
        snap("player")
        tap("Sound", "Звук")
        find("Equalizer", "Эквалайзер")
        snap("sound")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        find("Lyrics", "Текст песни")
        snap("back")
    except Exception:
        snap("failure")
        raise
    finally:
        adb("emu", "screenrecord", "stop")
        time.sleep(1)
        if source.exists():
            subprocess.run(["ffmpeg", "-v", "error", "-i", source, "-an", "-vf", "fps=18,format=yuv420p",
                            "-c:v", "libx264", "-preset", "veryfast", "-crf", "19", "-movflags", "+faststart",
                            movie], check=True)
    assert movie.stat().st_size > 4096
    subprocess.run(["ffprobe", "-v", "error", "-show_entries", "stream=duration,width,height,nb_frames", movie], check=True)
    (out / "index.html").write_text(
        '<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
        '<title>Sonar · Android</title><style>body{background:#161616;color:#eee;font:16px/1.45 system-ui;max-width:440px;'
        'margin:16px auto;padding:0 14px}video{display:block;width:100%;max-height:70vh}a{color:#ccd6ff}</style>'
        '<h1>Android · API 34</h1><video controls playsinline preload="metadata" poster="player.png" src="phone.mp4"></video>'
        '<p>С Главной открой Alpine, запусти Horizon, раскрой плеер, открой настройки звука и вернись.</p>'
        '<p>Классика, тестовые файлы на изолированном телефоне, без сети и записи звука. '
        '<a href="commit.txt">Версия</a> · <a href="phone.mp4">MP4</a></p></html>', encoding="utf-8")


if __name__ == "__main__":
    record(Path(sys.argv[1]).resolve())
