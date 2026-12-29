#!/usr/bin/env python3
"""Exercise the actual iPhone button/swipe actions and Haptics policy with a recording UIKit sink.
Usage: python3 ios/scripts/test-track-haptics.py [checkout]. Requires swiftc; no physical Taptic output.
"""
from pathlib import Path
import re
import subprocess
import sys
import tempfile

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
ios = root / "ios/Sonar"
full = (ios / "Features/Player/FullPlayerView.swift").read_text()
mini = (ios / "Features/Player/MiniPlayer.swift").read_text()
haptics = (ios / "DesignSystem/Haptics.swift").read_text().replace("import UIKit", "import Foundation")
engine = (ios / "Playback/PlaybackEngine.swift").read_text()
router = (ios / "App/Router.swift").read_text()
root_view = (ios / "App/RootView.swift").read_text()
assert "BottomChrome(bottomInset: bottomInset, sidebar: sidebarWidth > 0, miniOccluded: barGone || router.playerOpen) { router.openPlayerFromMini() }" in root_view
assert "MiniPlayer(compact: collapsed, occluded: miniOccluded, open: openPlayer)" in root_view
assert ".onTapGesture(perform: open)" in mini
assert ".onAppear { Haptics.preparePlayer() }" in full and ".onAppear { Haptics.preparePlayer() }" in mini
# Copy the real observed-property observer and actual entry point, omitting only the Observation macro.
router_open = router[router.index("    @ObservationIgnored private var openingFromMini"):
                     router.index("    /// Стек Профиля")]
router_open = router_open.replace("@ObservationIgnored ", "")

def method(source, name):
    start = source.index("    func " + name)
    return source[start:source.index("\n    }", start) + 6]

def button(icon):
    found = re.search(r"Button \{ ([^\n]+) \} label: \{ skipIcon\(\." + icon + r"\) \}\s*\.buttonStyle\(PressableStyle\(scale: PlayerControlsLayout\.pressedScale, haptic: false\)\)", full)
    assert found, f"{icon}: inherited press vibration must not fire as well"
    return found[1]

def swipe(source):
    return next(x.strip().split("//")[0] for x in source.splitlines() if "engine.swipe(to: action)" in x)

# Each UI entry point calls the actual engine dispatch. Only playback IO, installed access and the
# final UIKit actuator are stand-ins. Compare queue position AND pulses, including no-op moves.
swift = """
@MainActor final class SettingsStore {
    static let shared = SettingsStore(); var on = true
    func bool(_ key: String) -> Bool { precondition(key == "general.haptics"); return on }
}
@MainActor final class UIImpactFeedbackGenerator {
    enum Style { case light, soft, medium }; let style: Style
    static var pulses: [(Style, Double?)] = []
    static var preparations = 0
    init(style: Style) { self.style = style }
    func impactOccurred() { Self.pulses.append((style, nil)) }
    func impactOccurred(intensity: Double) { Self.pulses.append((style, intensity)) }
    func prepare() { Self.preparations += 1 }
}
class UISelectionFeedbackGenerator { func selectionChanged() {} }
class UINotificationFeedbackGenerator { enum Kind {case success}; func notificationOccurred(_ k: Kind) {} }
@MainActor final class InstalledBuildAccess {static let shared = InstalledBuildAccess(); var permitsUse = true}
enum GestureAction {case next, previous, off}
class Journal {
    enum A {case next, open, close}; enum P {case player}; static let shared = Journal()
    func action(_ a:A) {}; func action(_ a:A,_ p:P) {}
}
@MainActor class Blend {
    var isActive = false
    var promote: (() -> Void)?
    func finishNow() -> Bool { guard let promote else { return false }; promote(); return true }
}
@MainActor final class RoomProbe {
    enum Intent { case next, previous }
    var commands: [Intent] = []
    func transport(_ intent: Intent) { commands.append(intent) }
}
@MainActor class Engine {
    var inRoom = false
    var currentRoom: RoomProbe?
    var pos = 0, order = [0,1,1], position = 0.0, queueEnded = false, loopMode = RepeatMode.off
    let blend = Blend()
    func refreshPlaylistQueue() -> Bool { true }
    func finishPlay(skipped: Bool) {};func load(autoplay: Bool, userSelection: Bool = false) {};func resume() {};func seek(to: Double) { position = to }
""" + "\n".join(method(engine, name) for name in ("next()", "previous()", "swipe(to")) + "\n}\n@MainActor class Router {\n" + router_open + "\n}\n" + haptics
swift += """
@main struct Test {
    @MainActor static func main() {
        let engine = Engine()
        func check(_ position: Int, _ pulses: Int, _ action: () -> Void) {
            UIImpactFeedbackGenerator.pulses = []
            action()
            precondition(engine.pos == position)
            precondition(UIImpactFeedbackGenerator.pulses.count == pulses)
            precondition(UIImpactFeedbackGenerator.pulses.allSatisfy { $0.0 == .light && $0.1 == nil })
        }
""" + f"""
        func next() {{ {button("next")} }}
        func previous() {{ {button("prev")} }}
        func fullSwipe(_ action: GestureAction) {{ {swipe(full)} }}
        func miniSwipe(_ action: GestureAction) {{ {swipe(mini)} }}
""" + """
        check(1,1,next); check(2,1,next); check(2,0,next)
        engine.position = 5; check(2,0,previous); check(1,1,previous)
        check(2,1) { fullSwipe(.next) }; check(1,1) { miniSwipe(.previous) }
        check(0,1,previous); check(0,0,previous)
        SettingsStore.shared.on = false; check(1,0,next); SettingsStore.shared.on = true
        InstalledBuildAccess.shared.permitsUse = false; check(1,0,next); InstalledBuildAccess.shared.permitsUse = true
        check(2,0) { engine.next() } // same engine called outside touch UI
        engine.order = [0]; engine.pos = 0; engine.loopMode = .all; check(0,0,next)
        // A running, accepted blend promotion changes the same queue position synchronously.
        engine.order = [0,1,1]; engine.pos = 0; engine.loopMode = .off
        engine.blend.isActive = true; engine.blend.promote = { engine.pos = 1 }
        check(1,1,next); engine.blend.promote = nil
        check(2,1,next); check(2,0,next); engine.blend.isActive = false
        // Warm-up by appearance/prepare never emits an impact; an unaccepted action stays silent.
        UIImpactFeedbackGenerator.pulses = []
        let prepares = UIImpactFeedbackGenerator.preparations
        Haptics.preparePlayer()
        precondition(UIImpactFeedbackGenerator.preparations == prepares + 1)
        precondition(UIImpactFeedbackGenerator.pulses.isEmpty)
        let router = Router()
        Haptics.tapThenStep() // previous unrelated navigation < 350ms ago
        UIImpactFeedbackGenerator.pulses = []
        router.openPlayerFromMini()
        precondition(router.playerOpen && UIImpactFeedbackGenerator.pulses.count == 1)
        precondition(UIImpactFeedbackGenerator.pulses[0].0 == .light && UIImpactFeedbackGenerator.pulses[0].1 == nil)
        router.openPlayerFromMini()
        precondition(UIImpactFeedbackGenerator.pulses.count == 1) // same open is rejected
        router.playerOpen = false // standard close/debounce
        SettingsStore.shared.on = false
        UIImpactFeedbackGenerator.pulses = []
        let disabledPrepares = UIImpactFeedbackGenerator.preparations
        Haptics.preparePlayer()
        router.openPlayerFromMini()
        precondition(router.playerOpen && UIImpactFeedbackGenerator.pulses.isEmpty)
        precondition(UIImpactFeedbackGenerator.preparations == disabledPrepares)
        // No pulse for canceled/no-op swipe and no pulse from automatic engine movement itself.
        SettingsStore.shared.on = true
        engine.pos = 2
        check(2,0) { miniSwipe(.off) }
        check(2,0) { fullSwipe(.next) }
        engine.pos = 0
        check(1,0) { engine.next() }
        let room = RoomProbe()
        engine.inRoom = true
        engine.currentRoom = room
        engine.position = 5
        check(1,0,next); check(1,0,previous)
        check(1,0) { fullSwipe(.next) }; check(1,0) { miniSwipe(.previous) }
        precondition(room.commands == [.next, .previous, .next, .previous])
        precondition(engine.position == 5)
        print("Manual-step position/pulse, active blend, prepared actuator, accepted mini open, disabled/no-op and automatic checks passed")
    }
}
"""
with tempfile.TemporaryDirectory() as d:
    p = Path(d) / "Test.swift"
    p.write_text(swift)
    executable = str(Path(d) / "test")
    subprocess.run(["swiftc", "-parse-as-library", str(p), str(ios / "Playback/Queue.swift"), "-o", executable], check=True)
    subprocess.run([executable], check=True)
