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
    static var pulses: [Double] = []
    init(style: Style) { self.style = style }
    func impactOccurred(intensity: Double = 1) {
        precondition(style == .soft); Self.pulses.append(intensity)
    }
    func prepare() {}
}
class UISelectionFeedbackGenerator { func selectionChanged() {} }
class UINotificationFeedbackGenerator { enum Kind {case success}; func notificationOccurred(_ k: Kind) {} }
@MainActor final class InstalledBuildAccess {static let shared = InstalledBuildAccess(); var permitsUse = true}
enum GestureAction {case next, previous, off}
class Journal {enum A {case next};static let shared = Journal();func action(_ a:A) {}}
class Blend { var isActive = false; func finishNow() -> Bool { false } }
@MainActor class Engine {
    func closeStagedRetire() {} // this fixture has no experimental retired deck
    var pos = 0, order = [0,1,1], position = 0.0, queueEnded = false, loopMode = RepeatMode.off
    let blend = Blend()
    func finishPlay(skipped: Bool) {};func load(autoplay: Bool) {};func resume() {};func seek(to: Double) { position = to }
""" + "\n".join(method(engine, name) for name in ("next()", "previous()", "swipe(to")) + "\n}\n" + haptics
swift += """
@main struct Test {
    @MainActor static func main() {
        let engine = Engine()
        func check(_ position: Int, _ pulses: Int, _ action: () -> Void) {
            UIImpactFeedbackGenerator.pulses = []
            action()
            precondition(engine.pos == position)
            precondition(UIImpactFeedbackGenerator.pulses.count == pulses)
            precondition(UIImpactFeedbackGenerator.pulses.allSatisfy { $0 > 0 && $0 <= 0.2 })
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
        print("13/13 manual-step position and pulse checks")
    }
}
"""
with tempfile.TemporaryDirectory() as d:
    p = Path(d) / "Test.swift"
    p.write_text(swift)
    executable = str(Path(d) / "test")
    subprocess.run(["swiftc", "-parse-as-library", str(p), str(ios / "Playback/Queue.swift"), "-o", executable], check=True)
    subprocess.run([executable], check=True)
