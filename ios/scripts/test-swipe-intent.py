#!/usr/bin/env python3
"""U03. Разделение осей, приоритет края и прерывание завершения анимации мини-плеера."""
from pathlib import Path
import subprocess
import shutil
import tempfile

src = Path(__file__).resolve().parents[1] / "Sonar"
player = (src / "Features/Player/MiniPlayer.swift").read_text()
start = player.index("    private func interrupt()")
end = player.index("\n}", start)
full = (src / "Features/Player/FullPlayerView.swift").read_text()
assert ".sheet(item: $dialogs.route, onDismiss: dialogDismissed" in full
assert "swipeIntent.begin(" in full.split("private var closeDrag:",1)[1]
assert "!voiceOver, !dialogs.busy" in full
assert ".accessibilityHidden(chromeHidden)" in full
swift = (src / "App/SwipeIntent.swift").read_text().replace("import CoreGraphics", "import Foundation") + (src / "Features/Player/PlayerDialogs.swift").read_text() + r"""
struct TrackMenuItem {}
struct Track {}
struct LyricCardRequest {}
struct Transaction { var animation: Int?; var disablesAnimations = false }
enum Animation { case easeOut(duration:Double) }
enum Completion { case removed }
func withTransaction(_ t:Transaction,_ run:()->Void) { run() }
@MainActor final class Mini {
    var generation = 0, touching = false, settling = false, ignoreUntilLift = false
    var motionEnabled = true, frozen:Int?, shift:CGFloat = 0, complete:(()->Void)?
    var settleOffset: CGFloat?
    func withAnimation(_ a:Animation,completionCriteria:Completion, _ action:()->Void,completion:@escaping ()->Void){
        action(); complete = completion
    }
""" + player[start:end].replace("private func", "func").replace("} completion: {", "} completion: { [self] in") + r"""
}
for _ in 0..<100 {
    var lane = SwipeIntent.undecided
    lane.begin(x: 12, dx: 64, dy: 2, horizontal:true, vertical:true)
    lane.begin(x: 12, dx: 64, dy: 200, horizontal:true, vertical:true)
    precondition(lane == .edge)
    lane = .undecided
    lane.begin(x: 24, dx: -15, dy: 2, horizontal:true, vertical:true)
    lane.begin(x: 24, dx: -15, dy: 200, horizontal:true, vertical:true)
    precondition(lane == .carousel)
    lane = .undecided
    lane.begin(x: 4, dx: 2, dy: 16, horizontal:true, vertical:true)
    lane.begin(x: 4, dx: 230, dy: 16, horizontal:true, vertical:true)
    precondition(lane == .sheet)
    for cover in [true, false] {
        lane = .undecided
        lane.begin(x: 64, dx: 47, dy: 44, horizontal: cover, vertical: true)
        precondition(lane == .blocked && !lane.canPresentPlayerSheet(dragging: true, presenting: false))
    }
    for stale in [SwipeIntent.sheet, .edge, .carousel, .blocked] {
        precondition(!stale.canPresentPlayerSheet(dragging: false, presenting: false))
    }
    lane = .undecided
    precondition(!lane.canPresentPlayerSheet(dragging: true, presenting: false))
    precondition(!lane.canPresentPlayerSheet(dragging: false, presenting: true))
    precondition(lane.canPresentPlayerSheet(dragging: false, presenting: false))
    precondition(SwipeIntent.canPop(depth: 2, transitioning: false, presented: false))
    precondition(!SwipeIntent.canPop(depth: 1, transitioning: false, presented: false))
    precondition(!SwipeIntent.canPop(depth: 2, transitioning: true, presented: false))
    precondition(!SwipeIntent.canPop(depth: 2, transitioning: false, presented: true))
    for start in [(CGFloat(8), CGFloat(35), CGFloat(4)), (55, 17, 16), (65, -3, -16)] {
        var header = SwipeIntent.undecided
        header.begin(x: start.0, dx: start.1, dy: start.2, horizontal: false, vertical: true)
        header.begin(x: start.0, dx: 4, dy: 230, horizontal: false, vertical: true)
        precondition(header == .blocked || header == .edge)
    }
    var dialogs = PlayerDialogs()
    var stale: UUID?
    let menu: [(PlayerDialogs.Source,PlayerDialogs.Content)] = [
        (.queue, .queue), (.footer, .queue), (.speed, .speed), (.chip, .speed),
        (.sound,.sound), (.track, .track(TrackMenuItem())), (.lyrics, .lyrics(Track())),
        (.lyrics, .card(LyricCardRequest())), (.add, .add(Track())), (.devices, .devices)
    ]
    for (source, content) in menu {
        precondition(dialogs.present(content, from: source))
        let id = dialogs.route!.id
        if let stale { precondition(!dialogs.close(stale)) }
        precondition(dialogs.dismissed() == nil)
        precondition(!dialogs.present(.speed, from: .speed))
        precondition(dialogs.close(id))
        precondition(!dialogs.present(.queue, from: .footer))
        precondition(dialogs.dismissed() == source && !dialogs.busy)
        precondition(dialogs.dismissed() == nil)
        stale = id
    }
    let mini = Mini()
    mini.frozen = 1; mini.shift = 30; mini.finish(at: 320)
    mini.touching = true; mini.interrupt()
    precondition(mini.ignoreUntilLift && !mini.settling && mini.shift == 0 && mini.settleOffset == nil)
    mini.frozen = 2; mini.shift = 12
    mini.complete?()
    precondition(mini.frozen == 2 && mini.shift == 12)
    mini.complete = nil
    mini.motionEnabled = false
    mini.finish(at: 320)
    precondition(mini.frozen == nil && mini.shift == 0 && !mini.settling)
}
print("PASS 100 edge, horizontal, vertical and interrupted animation cycles")
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "gestures.swift"
    path.write_text(swift)
    command = ["xcrun", "swift"] if shutil.which("xcrun") else ["swift"]
    subprocess.run(command + ["-swift-version", "6", path], check=True)
