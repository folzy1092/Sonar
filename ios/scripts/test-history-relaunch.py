#!/usr/bin/env python3
"""IOS-05. Два процесса XCTest на одном симуляторе. Только для отдельной сборочной копии ios."""
from pathlib import Path
import argparse
import subprocess
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("copy", type=Path)
parser.add_argument("simulator")
parser.add_argument("logs", type=Path)
args = parser.parse_args()
work = args.copy.resolve()
if work == Path(__file__).resolve().parents[1] or not (work / "Sonar.xcodeproj").is_dir():
    raise RuntimeError("Нужна отдельная сборочная копия ios с готовым Sonar.xcodeproj")
if any((p / ".git").exists() for p in [work, *work.parents]):
    detached = (work.parent / ".git").is_file() and subprocess.run(
        ["git", "symbolic-ref", "--quiet", "HEAD"], cwd=work, stdout=subprocess.DEVNULL).returncode == 1
    if not detached or not work.is_relative_to(Path("/tmp").resolve()):
        raise RuntimeError("Действующее дерево проекта менять нельзя. Подойдёт временная сборочная копия.")
args.logs.mkdir(parents=True, exist_ok=True)
target = work / "Sonar/Playback/PlaybackEngine.swift"
tests = work / "SonarTests/PlayerTimeRowLayoutTests.swift"
engine = target.read_text()
suite = tests.read_text()
# Сохраняем штатные выбор вхождения, формирование позиции, применение снимка, shuffle и QueueSheet.
# Для тестового экземпляра нет подписок на аккаунт, реальной загрузки или записи присутствия.
init = "    init() {\n        waveMode = WaveMode.stored("
seek = "        let start = deferredBeforeLoad ?? (fresh ? position : (restoredBeforeLoad ?? 0))\n"
persist = "    private func saveSnapshot(force: Bool = false) {\n"
for marker in [init, seek, persist]:
    if engine.count(marker) != 1:
        raise RuntimeError("Изменился код движка: " + marker)
probe = engine.replace(init, """    @ObservationIgnored private var historyInspection = false
    @ObservationIgnored private(set) var selectedForInspection: [(slot: Int, start: Double)] = []
    init(historyInspection saved: PlaybackSnapshot) {
        historyInspection = true
        apply(saved, mode: .queue)
    }

""" + init).replace(seek, seek + """        if historyInspection {
            selectedForInspection.append((order[pos], start))
            pendingStart = nil
            position = start
            return
        }
""").replace(persist, persist + "        if historyInspection { return }\n")
body = Path(__file__).with_suffix(".swift").read_text().replace("__RUN_ID__", str(uuid.uuid4()))
extra = suite + "\n" + body
try:
    target.write_text(probe)
    tests.write_text(extra)
    for action, case in [("test", "testWriteQueueOnFirstLaunch"), ("test-without-building", "testHistoryOnSecondLaunch")]:
        output = args.logs / ("IOS05-" + case + ".log")
        command = ["xcodebuild", action, "-project", "Sonar.xcodeproj", "-scheme", "Sonar", "-destination",
                   "id=" + args.simulator, "-derivedDataPath", "build/DD", "-parallel-testing-enabled", "NO",
                   "-jobs", "2", "CODE_SIGNING_ALLOWED=NO", "-only-testing:SonarTests/QueueRelaunchScreenTests/" + case]
        with output.open("w") as log:
            result = subprocess.run(command, cwd=work, stdout=log, stderr=subprocess.STDOUT)
        print(output)
        result.check_returncode()
        if not any(case in line and "passed" in line for line in output.read_text().splitlines()):
            raise RuntimeError("XCTest не подтвердил выполнение " + case)
finally:
    for file, patched, initial in [(target, probe, engine), (tests, extra, suite)]:
        if file.read_text() == patched:
            file.write_text(initial)
