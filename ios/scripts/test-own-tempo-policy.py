#!/usr/bin/env python3
"""Check wiring and (when swiftc is installed) actual own-tempo clock/rate math.
No AVFoundation or device audio is exercised by this script.
"""
from pathlib import Path
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
src = root / "ios/Sonar"
read = lambda file: (src / file).read_text()
controller = read("Core/Blend/BlendController.swift")
automation = read("Core/Blend/BlendDeckAutomation.swift")
planner = read("Core/Blend/BlendPlanner.swift")
settings = read("Core/Blend/BlendSettings.swift")
engine = read("Playback/PlaybackEngine.swift")
player = read("Playback/BlendPlayerDeck.swift")
view = read("Features/Settings/Player/BlendSettingsCard.swift")
translations = read("Core/I18n/Strings+Journal.swift")

def declaration(text, needle):
    start = text.index(needle)
    end = text.index("{", start) + 1
    depth = 1
    while depth:
        depth += (text[end] == "{") - (text[end] == "}")
        end += 1
    return text[start:end]

checks = [
    "var keepOwnTempo = false" in settings and "var keepOwnTempo = false" in planner,
    'SonarDeep.amDev && UserDefaults.standard.bool(forKey: BlendSettings.ownTempoDiagnosticKey)' in engine,
    '@AppStorage(BlendSettings.ownTempoDiagnosticKey)' in view and "private var keepOwnTempo = false" in view,
    view.index("if isDev") < view.index('t("Сведение без изменения темпа")'),
    translations.count('"Сведение без изменения темпа":') == 5,
    "if live != nil, let pair { settings.keepOwnTempo = pair.settings.keepOwnTempo }" in controller,
    "keepOwnTempo: settings.keepOwnTempo" in controller,
    "syncOk = !opts.keepOwnTempo &&" in planner,
    "guard !pair.settings.keepOwnTempo else { return }" in declaration(controller, "private func syncB"),
    "guard !pair.settings.keepOwnTempo," in declaration(controller, "private func syncA"),
    "!pair.settings.keepOwnTempo" in declaration(controller, "private func restoreOutgoing"),
    "deck.canConfigurePausedRate" in declaration(controller, "private func loaded"),
    declaration(controller, "private func loaded").index("guard deck.canConfigurePausedRate")
        < declaration(controller, "private func loaded").index("deck.rate = goal"),
    "ownsCurrentItem && item.status == .readyToPlay && player.rate == 0 && isPaused" in player,
    "own_speed_B_target_not_ready" in controller,
    "TRANSITION_TEMPO_POLICY" in controller,
    "bOwnTempo" in declaration(controller, "private func loaded"),
    "BlendPlanner.barMs(anA) / rateA * rateB" in declaration(automation, "static func bOwnTempo"),
    "settings.keepOwnTempo, !host.ownTempoTransitionReady()" in controller,
    "rateReturn.phase == .idle" in engine,
    "own_speed_B_duration_unverified_or_short" in controller,
    "ownTempoRequiredBMs(plan, anA: a," in read("Core/Blend/BlendPlanner+Score.swift"),
    'm.contextBefore.algorithm.rawValue' in engine and 'm.contextAfter.state.rawValue' in engine,
]
assert all(checks), [i + 1 for i, ok in enumerate(checks) if not ok]
print(f"PASS {len(checks)} structural wiring checks; not Swift/device execution")

swift = shutil.which("swiftc")
if not swift:
    print("SKIP pure Swift math host: swiftc unavailable")
else:
    # Compile source implementations verbatim, not a second version of the math.
    source = """
import Foundation
struct TransitionPlan { let inAtBar: Int; let inMs: Double; let outMs: Double; let beatRatio: Double }
struct BlendAnalysis { let bpm: Double }
enum BlendPlanner { static func barMs(_ a: BlendAnalysis) -> Double { 240000 / a.bpm } }
""" + declaration(automation, "struct BlendBarMap") + """
enum BlendController {
""" + declaration(controller, "static func ownRateMatches") + """
}
@main enum Check {
    static func main() {
        var count = 0
        for bpm in [64.0, 128.0, 192.0] {
            for aRate in [0.935, 1, 1.15] {
                for bRate in [0.962, 1, 1.083] {
                    let analysis = BlendAnalysis(bpm: bpm)
                    let plan = TransitionPlan(inAtBar: 2, inMs: 551.1, outMs: 2891.2, beatRatio: 2)
                    let a = BlendBarMap.a(plan, analysis)
                    let b = BlendBarMap.bOwnTempo(plan, analysis, rateA: aRate, rateB: bRate)
                    for n in 0...120 {
                        let time = Double(n) * 100
                        let am = plan.outMs + Double(plan.inAtBar) * BlendPlanner.barMs(analysis) + time * aRate
                        let bm = plan.inMs + time * bRate
                        precondition(abs(a.bar(atMs: am) - b.bar(atMs: bm)) < 1e-8)
                        count += 1
                    }
                    precondition(BlendController.ownRateMatches(Double(Float(bRate)), bRate))
                    precondition(!BlendController.ownRateMatches(bRate * 0.999, bRate))
                    count += 2
                }
            }
        }
        precondition(!BlendController.ownRateMatches(.nan, 1))
        precondition(!BlendController.ownRateMatches(1, .infinity))
        print("PASS \\(count + 2) source-extracted Swift clock/rate cases; no device proof")
    }
}
"""
    with tempfile.TemporaryDirectory() as d:
        path = Path(d) / "check.swift"
        exe = Path(d) / "check"
        path.write_text(source)
        subprocess.run([swift, "-parse-as-library", str(path), "-o", str(exe)], check=True)
        subprocess.run([str(exe)], check=True)
