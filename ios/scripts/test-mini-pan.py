#!/usr/bin/env python3
"""Exercise the actual mini-player pan callbacks, page math and completion guards on a Swift host.

UIKit callback delivery and animation timing still require the physical iPhone.
"""
from pathlib import Path
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1] / "Sonar"
mini = (root / "Features/Player/MiniPlayer.swift").read_text()
math = (root / "Features/Player/PlayerCompact.swift").read_text()
queue = root / "Playback/Queue.swift"

# Wiring assertions: the recognizer sits on the fixed viewport, not the moving card or the window.
viewport = mini.split("    var body: some View", 1)[1].split("    private func pageCandidates", 1)[0]
assert viewport.index(".modifier(MiniDragOffset(") < viewport.index(".frame(width: width, height: height, alignment: .leading)") < viewport.index(".gesture(")
assert "MiniHorizontalPan(" in viewport and "DragGesture(" not in viewport
assert ".onTapGesture(perform: open)" in mini
assert "touch.location(in: window).x >= SwipeIntent.edgeWidth" in mini
assert "recognizer.maximumNumberOfTouches = 1" in mini
assert "case .cancelled, .failed: cancelled()" in mini
assert "transaction.disablesAnimations = true" in mini
assert "engine.position" not in mini.split("private struct MiniTrackCard:", 1)[1].split("private struct MiniProgressReadout", 1)[0]
assert ".task(id: prefetch)" in mini
assert ".opacity(page.slot == 0 || frozen != nil ? 1 : 0)" in viewport
assert ".allowsHitTesting(frozen == nil && page.slot == 0)" in viewport
assert ".accessibilityHidden(page.slot != 0)" in viewport
assert "guard prefetch.keys.count > 1" in viewport
assert "warmed = prefetch.keys" in viewport
assert "engine.current" not in mini.split("    private func movePan",1)[1].split("    private func endPan",1)[0]

def part(source, start, end):
    return source[source.index(start):source.index(end, source.index(start))]

types = part(mini, "    private struct Page:", "    var body: some View")
snapshot = part(mini, "    private func pageCandidates", "    private struct PrefetchInputs")
callbacks = part(mini, "    private func beginPan", "\n}\n\n/// Смещение")
# Allow the harness to call entrypoints; all callback code is production code.
callbacks = callbacks.replace("private func ", "func ").replace("} completion: {", "} completion: { [self] in").replace("func matchesCurrent(", "private func matchesCurrent(").replace("func dragOffset(", "private func dragOffset(")
translation = part(mini, "@MainActor @Observable private final class MiniPageTranslation", "\nprivate struct MiniDragOffset")
math = part(math, "enum CoverSwipe", "/// Тап по обложке")
swift = """
import Foundation
import Observation
@MainActor final class UIPanGestureRecognizer {
    enum Phase { case began, changed, cancelled }
    final class Surface { var window: Int? = 1 }
    var view: Surface? = Surface()
    var state = Phase.began
}
enum SwipeDirection: String { case left, right }
enum GestureAction { case next, previous, like, off }
enum GestureContext { case player, mini }
struct SettingsStore {}
enum Gestures {
    @MainActor static var left = GestureAction.next, right = GestureAction.previous
    @MainActor static func action(_ settings: SettingsStore, _ context: GestureContext, _ direction: SwipeDirection) -> GestureAction {
        direction == .left ? left : right
    }
}
struct Track: Equatable { let ref: String }
enum RoomRules { static func loop(_ mode: RepeatMode, inRoom: Bool) -> RepeatMode { inRoom ? .off : mode } }
struct MiniReadout { init(_ track: Track, _ engine: Engine) {} }
final class Transit { func cancel() {} }
@MainActor enum Haptics {
    static func trackStep(at position: Int, _ run: () -> Void) { run() }
}
@MainActor enum GestureRunner {
    static var likes = 0
    static func perform(_ action: GestureAction, track: Track?) { precondition(action == .like); likes += 1 }
}
final class Engine {
    var pos = 1, roomQueueGeneration = 0, timelineGeneration = 0, accepts = true
    let tracks = [Track(ref: "a"), Track(ref: "b"), Track(ref: "c"), Track(ref: "c"), Track(ref: "b")]
    var order = [0, 1, 2]
    var repeatMode = RepeatMode.off, inRoom = false
    var currentReads = 0
    var current: Track? { currentReads += 1; return order.indices.contains(pos) ? tracks[order[pos]] : nil }
    var commands: [GestureAction] = []
    func neighbor(for action: GestureAction) -> Track? {
        let i = action == .next ? pos + 1 : action == .previous ? pos - 1 : -1
        return order.indices.contains(i) ? tracks[order[i]] : nil
    }
    func swipe(to action: GestureAction) {
        commands.append(action)
        if accepts, neighbor(for: action) != nil { pos += action == .next ? 1 : -1; timelineGeneration += 1 }
    }
}
struct Transaction { var animation: Int?; var disablesAnimations = false }
enum Animation { case easeOut(duration:Double) }
enum Completion {case removed}
@MainActor var transactionCount = 0
@MainActor func withTransaction(_ tx: Transaction, _ run: () -> Void) { transactionCount += 1; precondition(tx.disablesAnimations && tx.animation == nil); run() }
""" + math + translation + """
@MainActor final class Harness {
    let settings = SettingsStore(), engine = Engine(), transit: Transit? = Transit()
    var occluded = false, motionEnabled = true, touching = false, settling = false, ignoreUntilLift = false
    var generation = 0
    var settleOffset: CGFloat?
    private var frozen: Snapshot?
    private var warmed = [PageKey]()
    private let translation = MiniPageTranslation()
    var shift: CGFloat { get { translation.shift } set { translation.shift = newValue } }
    var completions: [() -> Void] = []
    var captured: Bool { frozen != nil }
    func visibleIDs(warm: Bool = false) -> [String] {
        let track = engine.current!
        let pages = pageCandidates(track)
        let keys = pages.map(\\.key)
        if warm { warmed = keys }
        return presentedPages(idle: pages[0], candidates: pages, keys: keys).map(\\.id)
    }
    func beginPan(dx: CGFloat, width: CGFloat) {
        beginPan(dx: dx, width: width, pan: UIPanGestureRecognizer())
    }
    func withAnimation(_ a: Animation, completionCriteria: Completion, _ run: () -> Void, completion: @escaping () -> Void) {
        run(); completions.append(completion)
    }
""" + types + snapshot + callbacks + """
}
@main struct Test {
    @MainActor static func main() async {
        let lost = Harness(), stalled = Harness(), held = Harness()
        let detached = UIPanGestureRecognizer(), active = UIPanGestureRecognizer()
        lost.beginPan(dx: -55, width: 360, pan: detached)
        detached.view = nil
        held.beginPan(dx: -45, width: 360, pan: active)
        stalled.beginPan(dx: -35, width: 360)
        stalled.cancelPan()
        precondition(stalled.settling)
        try? await Task.sleep(nanoseconds: 750_000_000)
        precondition(!lost.captured && lost.shift == 0 && lost.engine.commands.isEmpty)
        precondition(!stalled.captured && stalled.shift == 0 && !stalled.settling)
        precondition(held.captured && held.shift == -45 && active.view != nil)
        held.cancelPan()
        let performance = Harness()
        performance.beginPan(dx: -10, width: 360)
        let reads = performance.engine.currentReads, transactions = transactionCount
        for _ in 0..<120 { performance.movePan(dx: -10, width: 360) }
        print("HOTPATH duplicate=120 currentReads=\\(performance.engine.currentReads-reads) transactions=\\(transactionCount-transactions)")
        precondition(performance.engine.currentReads == reads && transactionCount == transactions)
        for step in 1...120 { performance.movePan(dx: -10-Double(step), width: 360) }
        precondition(performance.engine.currentReads == reads && transactionCount == transactions+120)
        performance.cancelPan()
        let warmed = Harness()
        precondition(warmed.visibleIDs() == ["b"])
        let before = warmed.visibleIDs(warm: true)
        precondition(before.count == 3)
        warmed.beginPan(dx: -10, width: 360)
        precondition(warmed.visibleIDs() == before) // same cards already mounted, no insertion on first drag
        warmed.endPan(dx: -160, dy: 0, velocity: 0, width: 360)
        precondition(warmed.visibleIDs() == before) // frozen identity persists until release completes
        warmed.completions.last?()
        precondition(warmed.visibleIDs() == ["c"]) // new warm waits until stable idle, not during settle
        warmed.occluded = true
        precondition(warmed.visibleIDs(warm: true) == ["c"])
        warmed.occluded = false
        warmed.motionEnabled = false
        precondition(warmed.visibleIDs(warm: true) == ["c"])
        print("WARM pages 1→3 idle, identical page IDs on begin, one live card on settle/occluded/reduced")
        for width in [140.0, 360.0, 420.0] {
            precondition(MiniPageMotion.beginsHorizontally(dx: 10, dy: 2))
            precondition(!MiniPageMotion.beginsHorizontally(dx: 10, dy: 9))
            precondition(!MiniPageMotion.beginsHorizontally(dx: 0, dy: 0))
            for _ in 0..<100 {
                let left = Harness()
                left.beginPan(dx: -10, width: width)
                precondition(left.shift == -10 && left.captured && left.engine.commands.isEmpty)
                for x in 11...40 { left.movePan(dx: -Double(x), width: width); precondition(left.shift == -Double(x)) }
                left.endPan(dx: -width*0.4, dy: 1, velocity: 0, width: width)
                precondition(left.engine.commands == [.next] && left.engine.pos == 2 && left.settling)
                precondition(left.settleOffset == -CoverCarousel.step(width: width))
                left.queueChanged() // Expected local transition must not interrupt the frozen page at release.
                precondition(left.captured)
                left.completions.last?()
                precondition(!left.captured && left.shift == 0 && left.settleOffset == nil)
                let right = Harness()
                right.beginPan(dx: 10, width: width)
                right.movePan(dx: width*0.15, width: width)
                right.endPan(dx: width*0.15, dy: 1, velocity: width*4, width: width)
                precondition(right.engine.commands == [.previous] && right.engine.pos == 0)
                let reverse = Harness()
                reverse.beginPan(dx: 10, width: width)
                reverse.endPan(dx: width*0.15, dy: 1, velocity: -width*8, width: width)
                precondition(reverse.engine.commands.isEmpty && reverse.settleOffset == 0)
                let cancelled = Harness()
                cancelled.beginPan(dx: 20, width: width)
                cancelled.cancelPan()
                precondition(cancelled.engine.commands.isEmpty && cancelled.settleOffset == 0)
                let obsolete = Harness()
                obsolete.beginPan(dx: 20, width: width)
                obsolete.engine.roomQueueGeneration += 1
                obsolete.queueChanged()
                precondition(!obsolete.captured && obsolete.ignoreUntilLift && obsolete.shift == 0)
                obsolete.movePan(dx: 40, width: width)
                obsolete.endPan(dx: width, dy: 0, velocity: 0, width: width)
                precondition(obsolete.engine.commands.isEmpty && !obsolete.ignoreUntilLift)
                let duplicateReload = Harness()
                duplicateReload.beginPan(dx: 20, width: width)
                duplicateReload.engine.timelineGeneration += 1
                duplicateReload.endPan(dx: width, dy: 0, velocity: 0, width: width)
                precondition(duplicateReload.engine.commands.isEmpty)
                let duplicateCurrent = Harness()
                duplicateCurrent.beginPan(dx: -20, width: width)
                duplicateCurrent.engine.order[1] = 4 // Same ref b, different queue occurrence.
                duplicateCurrent.endPan(dx: -width, dy: 0, velocity: 0, width: width)
                precondition(duplicateCurrent.engine.commands.isEmpty)
                let duplicateNeighbor = Harness()
                duplicateNeighbor.beginPan(dx: -20, width: width)
                duplicateNeighbor.engine.order[2] = 3 // Same ref c, different queue occurrence.
                duplicateNeighbor.endPan(dx: -width, dy: 0, velocity: 0, width: width)
                precondition(duplicateNeighbor.engine.commands.isEmpty)
                let refused = Harness()
                refused.engine.accepts = false
                refused.beginPan(dx: 20, width: width)
                refused.endPan(dx: width, dy: 0, velocity: 0, width: width)
                precondition(refused.engine.commands == [.previous] && refused.settleOffset == 0)
                let quiet = Harness()
                quiet.motionEnabled = false
                quiet.beginPan(dx: 20, width: width)
                quiet.movePan(dx: 40, width: width)
                precondition(quiet.shift == 0)
                quiet.endPan(dx: width, dy: 0, velocity: 0, width: width)
                precondition(quiet.engine.commands == [.previous] && quiet.shift == 0 && !quiet.settling)
                let stale = Harness()
                stale.beginPan(dx: 20, width: width)
                stale.cancelPan()
                let completion = stale.completions.last!
                stale.beginPan(dx: -10, width: width)
                completion()
                precondition(stale.captured && stale.shift == -10 && !stale.settling)
                let vertical = Harness()
                vertical.beginPan(dx: 10, width: width)
                vertical.endPan(dx: width*0.4, dy: width*0.5, velocity: width*4, width: width)
                precondition(vertical.engine.commands.isEmpty)
            }
        }
        let edge = Harness()
        edge.engine.pos = 0
        edge.beginPan(dx: 20, width: 360)
        precondition(edge.shift > 0 && edge.shift < 20)
        edge.endPan(dx: 300, dy: 0, velocity: 0, width: 360)
        precondition(edge.engine.commands.isEmpty)
        Gestures.right = .like
        let like = Harness()
        like.beginPan(dx: 20, width: 360)
        like.endPan(dx: 300, dy: 0, velocity: 0, width: 360)
        precondition(GestureRunner.likes == 1 && like.engine.commands.isEmpty)
        print("PASS 300 rounds: live offsets, release/fling/reverse, cancellation, queue/load identity, refused command, reduced/disabled movement, stale completion, vertical/edge, like")
    }
}
"""
with tempfile.TemporaryDirectory() as temp:
    host = Path(temp) / "MiniHost.swift"
    host.write_text(swift)
    executable = Path(temp) / "mini-host"
    # Linux SDKs can have a separately packaged Observation runtime.
    flags = ["-static-stdlib"] if sys.platform.startswith("linux") else []
    subprocess.run(["swiftc", "-swift-version", "6", "-parse-as-library", *flags, str(host), str(queue), "-o", str(executable)], check=True)
    subprocess.run([str(executable)], check=True)
