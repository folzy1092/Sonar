// swiftc ios/Sonar/Playback/SingleOutputPairPlan.swift ios/Sonar/Playback/SingleOutputQueueTimeline.swift ios/scripts/test-single-output-timeline.swift -o /tmp/timeline-check && /tmp/timeline-check
import Foundation

@main
enum SingleOutputTimelineHost {
    static func main() throws {
        typealias T = SingleOutputQueueTimeline
        func source(_ generation: UInt64, _ rate: Double) -> T.Source {
            .init(ref: "repeated", generation: generation, frames: 480_000, sampleRate: rate, channels: 2)
        }
        let graph = UUID()
        var t = T(graph: graph, graphRate: 48_000, retirementWindowFrames: 4_800)!
        var active = try t.start(source(1, 48_000), at: 0)
        var lastEnd: Int64 = 0
        var assertions = 0
        func check(_ condition: Bool) { precondition(condition); assertions += 1 }
        // 30 consecutive promotions on the SAME two nodes and graph. The old
        // physical node is reused repeatedly; its stale callbacks never own it.
        for n in 2...31 {
            let old = active
            let next = try t.prepare(source(UInt64(n), n % 2 == 0 ? 44_100 : 48_000), expectedActive: old)
            try t.markPrepared(next)
            let start = lastEnd + 120_000
            let end = lastEnd + 144_000
            let plan = try t.scheduleHandoff(active: old, incoming: next, start: start, end: end)
            check(plan.gains(at: start).incoming == 0)
            check(plan.gains(at: end).outgoing == 0)
            check(try t.advance(to: end - 1) == nil)
            check(try t.advance(to: end)?.active == next)
            check(next.graph == graph && next.node == old.node.other)
            check(next.epoch > old.epoch)
            check(!t.isCurrentCallback(old))
            check(!t.acknowledgeRetired(next))
            check(t.mayRetire(old))
            check(t.acknowledgeRetired(old))
            check(!t.acknowledgeRetired(old))
            check(t.position?.mediaFrame == (n % 2 == 0 ? 22_050 : 24_000))
            active = next
            lastEnd = end
        }
        let before = t.position
        try t.pause(at: lastEnd)
        try t.resume(at: lastEnd + 4_800, schedulesIntact: true)
        check(t.position == before)
        let seek = try t.seek(active: active, mediaFrame: 123, at: lastEnd + 4_800)
        check(t.position?.mediaFrame == 123)
        check(!t.isCurrentCallback(active))
        check(t.isCurrentCallback(seek.active))
        t.failGraph()
        check(t.requiresExplicitRecovery && !t.isCurrentCallback(seek.active))
        print("PASS \(assertions) pure timeline assertions; no device/audio proof")
    }
}
