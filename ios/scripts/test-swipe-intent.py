#!/usr/bin/env python3
"""U03. Разделение осей, приоритет края и прерывание завершения анимации мини-плеера."""
from pathlib import Path
import subprocess
import tempfile

src = Path(__file__).resolve().parents[1] / "Sonar"
player = (src / "Features/Player/MiniPlayer.swift").read_text()
start = player.index("    private func interrupt()")
end = player.index("\n}", start)
swift = (src / "App/SwipeIntent.swift").read_text() + r"""
struct Transaction { var animation: Int?; var disablesAnimations = false }
enum Animation { case easeOut(duration:Double) }
enum Completion { case removed }
func withTransaction(_ t:Transaction,_ run:()->Void) { run() }
final class Mini {
    var generation = 0, touching = false, settling = false, ignoreUntilLift = false
    var reduceMotion = false, frozen:Int?, shift:CGFloat = 0, complete:(()->Void)?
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
        precondition(lane == .blocked && !lane.canOpenQueue(dragging: true, presenting: false))
    }
    for stale in [SwipeIntent.sheet, .edge, .carousel, .blocked] {
        precondition(!stale.canOpenQueue(dragging: false, presenting: false))
    }
    lane = .undecided
    precondition(!lane.canOpenQueue(dragging: true, presenting: false))
    precondition(!lane.canOpenQueue(dragging: false, presenting: true))
    precondition(lane.canOpenQueue(dragging: false, presenting: false))
    precondition(SwipeIntent.canPop(depth: 2, transitioning: false, presented: false))
    precondition(!SwipeIntent.canPop(depth: 1, transitioning: false, presented: false))
    precondition(!SwipeIntent.canPop(depth: 2, transitioning: true, presented: false))
    precondition(!SwipeIntent.canPop(depth: 2, transitioning: false, presented: true))
    let mini = Mini()
    mini.frozen = 1; mini.shift = 30; mini.finish(at: 320)
    mini.touching = true; mini.interrupt()
    precondition(mini.ignoreUntilLift && !mini.settling && mini.shift == 0)
    mini.frozen = 2; mini.shift = 12
    mini.complete?()
    precondition(mini.frozen == 2 && mini.shift == 12)
    mini.complete = nil
}
print("PASS 100 edge, horizontal, vertical and interrupted animation cycles")
"""
with tempfile.TemporaryDirectory() as folder:
    path = Path(folder) / "gestures.swift"
    path.write_text(swift)
    subprocess.run(["xcrun", "swift", "-swift-version", "6", path], check=True)
