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

def snapshot_type(declaration):
    start = snapshot.index(declaration)
    return snapshot[start:snapshot.index("\n}", start) + 2]


with tempfile.TemporaryDirectory(prefix="sonar-queue-") as temp:
    runner = Path(temp) / "main.swift"
    # Настоящие восстановление и метки. Вместо библиотеки здесь только номера строк и ref.
    restore = snapshot_type("struct QueueMarks:") + "\n" + snapshot_type("enum SnapshotRestore {")
    runner.write_text("import Foundation\n" + restore + "\n" + tests[tests.index("enum QueueOccurrenceModel {"):] + """
struct Track: Equatable, Sendable { let slot: Int; let ref: Int }
struct PlaylistQueue: Equatable, Sendable {
    func remapped(_ slots: [Int: Int]) -> Self { self }
}
typealias PlaybackOrigin = PlaylistQueue
let rows = (0..<2000).map { Track(slot: $0, ref: $0 % 100) }
let order = Array(rows.indices.reversed())
for cycle in 0..<100 {
    let pos = 500 + cycle
    let next = order[pos + 1]
    let auto = next - 100
    var reads = Set<Int>()
    let restored = SnapshotRestore.queue(
        tracks: rows, order: order, pos: pos, offline: true,
        automatic: [auto], marks: QueueMarks(manual: [next], pinned: [auto])
    ) { row in
        precondition(reads.insert(row.slot).inserted)
        return row.ref == rows[next].ref
    }!
    precondition(reads.count == rows.count && restored.moved && restored.order.count == 20)
    precondition(restored.tracks[restored.order[restored.pos]].slot == next)
    precondition(restored.marks.manual.map { restored.tracks[$0].slot } == [next])
    precondition(restored.automatic.map { restored.tracks[$0].slot } == [auto])
    precondition(restored.marks.pinned == restored.automatic)
}
print("J01/J08: 100 восстановлений по 2000 строк, повторы и метки совпали")
for seed in 0..<10_000 {
    if let failure = QueueOccurrenceModel.run(seed) { fatalError(failure) }
}
print("Z03: 10000 последовательностей × 24 команды, расхождений нет")
""")
    exe = Path(temp) / "queue"
    subprocess.run(["swiftc", "-swift-version", "6", str(playback / "Queue.swift"), str(runner), "-o", str(exe)],
                   check=True, timeout=180)
    subprocess.run([str(exe)], check=True, timeout=60)
