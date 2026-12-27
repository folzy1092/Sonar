#!/usr/bin/env python3
"""I07. SwiftUI со сменой размеров окна и редактированием очереди, без запуска плеера."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1] / "Sonar/Features/Player"
source = (root / "FullPlayerView.swift").read_text()
state = source[source.index("    enum QueueFocus:"):source.index("    @Bindable var panel:")]
assert "QueueSheet(panel: queuePanel, embedded: true)" in source
assert "QueueSheet(panel: queuePanel)" in source
swift = """
import SwiftUI
struct QueueUpcomingSelection: Hashable { let slot: Int }
struct QueueBatchEdit { let id: Int }
struct QueueSheet {
""" + state + """
}
@MainActor final class Recorder {
    var sessions = Set<UUID>()
    var widths = Set<Int>()
    var sidebarWidths = Set<Int>()
    var focus = Set<Int>()
    var panelIDs = Set<ObjectIdentifier>()
}
struct Content: View {
    let recorder: Recorder
    let width: CGFloat
    @State private var identity = UUID()
    @State private var selectedControl = 7
    var body: some View {
        let _ = recorder.sessions.insert(identity)
        let _ = recorder.widths.insert(Int(width))
        let _ = recorder.focus.insert(selectedControl)
        Text("Боковая панель и основная колонка")
    }
}
struct Stand: View {
    let recorder: Recorder
    let width: CGFloat
    let large: Bool
    @State private var panel = QueueSheet.Panel()
    var body: some View {
        let column = PlayerColumnWidth.queue(window: width, regular: width >= 700, largeText: large)
        let _ = recorder.panelIDs.insert(ObjectIdentifier(panel))
        PlayerColumns(queueWidth: column) {
            Content(recorder: recorder, width: width)
        } queue: {
            let _ = recorder.sidebarWidths.insert(Int(column))
            Text("Очередь")
        }.frame(width: width, height: 768).dynamicTypeSize(large ? .accessibility3 : .large)
    }
}
@main struct Run {
    @MainActor static func main() {
        _ = NSApplication.shared
        let record = Recorder()
        let host = NSHostingView(rootView: Stand(recorder:record, width:1024, large:false))
        for large in [false,true] {
            for width:CGFloat in [320,375,640,768,887,888,1015,1016,1024,1366,390] {
                let actual = PlayerColumnWidth.queue(window:width, regular:true, largeText:large)
                let expected:CGFloat = large ? 456 : 408
                precondition(actual == (width >= (large ? 1016 : 888) ? expected : 0))
                precondition(PlayerColumnWidth.queue(window:width, regular:false, largeText:large) == 0)
                host.rootView = Stand(recorder:record, width:width, large:large)
                host.setFrameSize(NSSize(width:width,height:768))
                host.layoutSubtreeIfNeeded()
                _ = host.fittingSize
                RunLoop.main.run(until: Date().addingTimeInterval(0.01))
            }
        }
        precondition(record.widths.count == 11 && record.sessions.count == 1 && record.focus == [7])
        precondition(record.sidebarWidths == [408,456] && record.panelIDs.count == 1)
        let panel = QueueSheet.Panel()
        precondition(!panel.engaged)
        panel.lastFocus = .row(QueueUpcomingSelection(slot: 4))
        precondition(panel.engaged)
        panel.lastFocus = nil
        panel.choosing = true
        precondition(panel.engaged)
        panel.choosing = false
        panel.showingShelf = true
        precondition(panel.engaged)
        print("PASS 22 changes, stable SwiftUI player and queue state, 408/456 pt, compact fallback")
    }
}
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "Player.swift"
    path.write_text(swift)
    out = Path(folder) / "columns"
    subprocess.run(["xcrun", "swiftc", "-swift-version", "6", path, root / "PlayerColumns.swift", "-o", out], check=True)
    subprocess.run([out], check=True, timeout=30)
