#!/usr/bin/env python3
"""Расшифровка журнала вылета iPhone: строки «Sonar + 3283496 (0x…)» → имя функции, файл и строка.

    python ios/scripts/symbolicate.py <журнал.log> <номер сборки | путь к Sonar-dSYM.zip | папке .dSYM>

С номером сборки dSYM качается артефактом CI `Sonar-ios-dsym-<номер>` (нужен `gh`). Расшифровка — `llvm-symbolizer`
(есть в Linux и macOS), ничего не ставит. Журнал не меняется — результат печатается.
"""
import glob
import io
import json
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

REPO = "folzy1092/Sonar"
BASE = 0x100000000  # __TEXT основного бинаря arm64: смещение в журнале — от него
FRAME = re.compile(r"^(\s*\d+\s+)Sonar \+ (\d+)(.*)$")


def dsym_dir(arg: str, tmp: Path) -> Path:
    p = Path(arg)
    if arg.isdigit():
        out = subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts?name=Sonar-ios-dsym-{arg}&per_page=5"],
                             check=True, capture_output=True, text=True).stdout
        arts = json.loads(out)["artifacts"]
        if not arts:
            sys.exit(f"нет артефакта Sonar-ios-dsym-{arg} (сборки до 2026-12-07 его не выкладывали)")
        raw = subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{arts[0]['id']}/zip"],
                             check=True, capture_output=True).stdout
        outer = zipfile.ZipFile(io.BytesIO(raw))
        p = tmp / "Sonar-dSYM.zip"
        p.write_bytes(outer.read("Sonar-dSYM.zip"))
    if p.suffix == ".zip":
        zipfile.ZipFile(p).extractall(tmp)
        p = tmp
    hits = glob.glob(str(p / "**" / "Sonar.app.dSYM" / "Contents" / "Resources" / "DWARF" / "Sonar"), recursive=True)
    if not hits:
        sys.exit(f"в {p} нет Sonar.app.dSYM")
    return Path(hits[0])


def main() -> None:
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    lines = Path(sys.argv[1]).read_text(encoding="utf-8").splitlines()
    with tempfile.TemporaryDirectory() as t:
        dwarf = dsym_dir(sys.argv[2], Path(t))
        frames = [(i, m) for i, l in enumerate(lines) if (m := FRAME.match(l))]
        addrs = [hex(BASE + int(m.group(2))) for _, m in frames]
        out = subprocess.run(["llvm-symbolizer", "--obj", str(dwarf), "--demangle", "--no-inlines", *addrs],
                             check=True, capture_output=True, text=True).stdout
        blocks = [b.splitlines() for b in out.strip().split("\n\n")]
        for (i, m), b in zip(frames, blocks):
            name = b[0] if b else "?"
            where = b[1].split("/Sonar/", 1)[-1] if len(b) > 1 else ""
            lines[i] = f"{m.group(1)}Sonar  {name}  — {where}"
    print("\n".join(lines))


if __name__ == "__main__":
    main()
