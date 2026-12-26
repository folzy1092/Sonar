#!/usr/bin/env python3
"""Z03. Тот же Swift-эталон и QueueMath на хосте без запуска приложения."""
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
playback = root / "Sonar/Playback"
engine = (playback / "PlaybackEngine.swift").read_text()
view = (root / "Sonar/Features/Player/FullPlayerView.swift").read_text()
snapshot = (playback / "PlaybackSnapshot.swift").read_text()
tests = (root / "SonarTests/QueueOccurrenceTests.swift").read_text()
assert 'autoRefs.contains(' not in engine + view
assert 'autoIndices.contains(order[pos])' in engine
assert 'self.autoIndices.contains(index)' in engine
assert 'QueueAutoplay.withoutUpcoming(order, pos: pos, automatic: autoIndices)' in engine
assert 'self.autoIndices.insert(self.tracks.count - 1)' in engine
assert 'QueueAutoplay.tailStart(engine.order.suffix(upcoming.count)' in view
assert 'automatic: saved.automatic' in engine and 'autoIndices: queue.automatic.sorted()' in engine
assert 'if let autoIndices { return Set(autoIndices) }' in snapshot
assert 'automatic.compactMap { remap[$0] }.sorted()' in snapshot
assert 'autoIndices: body.autoIndices' in snapshot and 'autoIndices: window.autoIndices' in snapshot
task = engine.split("private func topUpAutoplay()", 1)[1].split("private func stopAutoplayRequest()", 1)[0]
after = task.split("await MusicCore.shared.similar", 1)[1].split("self.tracks.append", 1)[0]
assert all(word in after for word in ['!Task.isCancelled', 'id == self.queueId', 'bool("general.similar_autoplay")'])
assert 'if !enabled { stopAutoplayRequest() }' in engine and 'autoplayTask?.cancel()' in engine
print("12/12 связей очереди и снимка. Это проверка исходников.", flush=True)
if "--source-only" in sys.argv:
    sys.exit(0)

with tempfile.TemporaryDirectory(prefix="sonar-queue-") as temp:
    runner = Path(temp) / "main.swift"
    runner.write_text("import Foundation\n" + tests[tests.index("enum QueueOccurrenceModel {"):] + """
for seed in 0..<10_000 {
    if let failure = QueueOccurrenceModel.run(seed) { fatalError(failure) }
}
print("Z03: 10000 последовательностей × 24 команды, расхождений нет")
""")
    exe = Path(temp) / "queue"
    subprocess.run(["swiftc", "-swift-version", "6", str(playback / "Queue.swift"), str(runner), "-o", str(exe)],
                   check=True, timeout=180)
    subprocess.run([str(exe)], check=True, timeout=60)
