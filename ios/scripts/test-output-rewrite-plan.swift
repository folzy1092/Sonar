// swiftc SingleOutputPairPlan.swift test-output-rewrite-plan.swift -o check && ./check
// Runs the production frame/curve math. It does not claim that a device emitted sound.
import Foundation

@main
enum OutputRewriteGeometryChecks {
    static func main() {
        let rates = [44_100.0, 48_000.0]
        var plans = 0, gains = 0, cursors = 0
        for ra in rates {
            for rb in rates {
                for overlap in [0.0, 0.000001, 0.1, 0.50, 1.99, 2.0, 6.0] {
                    let a = Int64(ra * 2), b = Int64(rb * 3)
                    guard let p = SingleOutputPairPlan(firstFrames: a, firstRate: ra,
                        secondFrames: b, secondRate: rb, overlap: overlap) else { fatalError("Valid local pair") }
                    let span = min(2, overlap)
                    precondition(p.outgoingFadeFrames == 0 || p.outgoingFadeFrames >= 2)
                    precondition(p.incomingFadeFrames == 0 || p.incomingFadeFrames >= 2)
                    precondition(p.outgoingFadeFrames <= a && p.incomingFadeFrames <= b)
                    precondition(abs(p.transitionStart - (2 - span)) <= max(1/ra, 1/rb))
                    precondition(abs(p.duration - (5 - span)) <= max(1/ra, 1/rb))
                    precondition(abs(Double(p.outgoingFadeFrames)/ra - Double(p.incomingFadeFrames)/rb)
                                 <= 1/ra + 1/rb)
                    // This is the cursor the transport actually schedules, not an interpolation of UI positions.
                    // Calling it for nonchronological times covers seek/replay on unequal-rate assets.
                    let times = [0, p.duration.nextDown, p.transitionStart,
                                 max(0, p.transitionStart - 0.317), 2.001, 0.001, p.transitionStart + 0.127]
                    for time in times where time < p.duration {
                        guard let cursor = p.cursor(at: time) else { fatalError("Missing legal cursor") }
                        precondition(cursor.firstAt <= a && cursor.firstAt >= 0)
                        precondition(cursor.secondAt < b && cursor.secondAt >= 0)
                        precondition(cursor.secondDelay >= 0)
                        if time < p.transitionStart {
                            precondition(cursor.secondAt == 0)
                            precondition(abs(Double(cursor.secondDelay)/rb - (p.transitionStart - time)) <= 1/rb)
                        } else {
                            precondition(cursor.secondDelay == 0)
                            precondition(abs(Double(cursor.secondAt)/rb - (time - p.transitionStart)) <= 1.01/rb)
                        }
                        precondition(abs(Double(cursor.firstAt)/ra - min(time, 2)) <= 1/ra)
                        cursors += 1
                    }
                    for bad in [-1, Double.nan, Double.infinity, p.duration, p.duration + 1] {
                        precondition(p.cursor(at: bad) == nil)
                    }
                    plans += 1
                }
            }
        }
        for n in 0...4096 {
            let t = Double(n) / 4096
            let now = SingleOutputPairPlan.gains(at: t)
            let last = SingleOutputPairPlan.gains(at: max(0, t - 1/4096.0))
            precondition(now.outgoing <= last.outgoing && now.incoming >= last.incoming)
            let power = now.outgoing * now.outgoing + now.incoming * now.incoming
            precondition(abs(power - 1) < 0.00001)
            precondition(max(now.outgoing,now.incoming) > 0.707)
            gains += 1
        }
        for overlap in [-1, Double.nan, Double.infinity, 6.1] {
            precondition(SingleOutputPairPlan(firstFrames: 100, firstRate: 44_100,
                secondFrames: 100, secondRate: 48_000, overlap: overlap) == nil)
        }
        for frames: Int64 in [0, -1, Int64(UInt32.max) + 1] {
            precondition(SingleOutputPairPlan(firstFrames: frames, firstRate: 44_100,
                secondFrames: 100, secondRate: 48_000, overlap: 0) == nil)
        }
        for rate in [0, Double.nan, Double.infinity] {
            precondition(SingleOutputPairPlan(firstFrames: 100, firstRate: 44_100,
                secondFrames: 100, secondRate: rate, overlap: 0) == nil)
        }
        print("PASS: \(plans) rate/duration/ramp combinations, \(cursors) live scheduling cursors, \(gains) gain pairs. Digital math only.")
    }
}
