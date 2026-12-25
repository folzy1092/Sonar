// swiftc -swift-version 6 -parse-as-library Sonar/Playback/SingleOutputRateTrajectory.swift scripts/test-single-output-rate-trajectory.swift -o /tmp/sonar-rate-trajectory && /tmp/sonar-rate-trajectory
import Foundation

@main
struct RateTrajectoryCheck {
    static func main() throws {
        var checks = 0
        func check(_ condition: Bool) { precondition(condition); checks += 1 }
        func close(_ a: Double, _ b: Double, tolerance: Double = 1e-7) -> Bool {
            abs(a - b) <= tolerance
        }
        for from in [0.935, 1.083, 0.962, 1, 0.25, 4] {
            let t = try SingleOutputRateTrajectory(outputStart: 48_000, duration: 96_000,
                                                    mediaStart: 240_000, from: from, to: 1)
            check(close(t.rate(at: 48_000), from)); check(close(t.rate(at: 144_000), 1))
            check(close(t.mediaEnd, 240_000 + 48_000 * (from + 1)))
            var previous = try t.mediaFrame(at: 0)
            for i in stride(from: Int64(480), through: 192_000, by: 480) {
                let m = try t.mediaFrame(at: i)
                check(m > previous)
                check(close(try t.outputFrame(at: m), Double(i)))
                check(close(m - previous, 240 * (t.rate(at: i - 480) + t.rate(at: i))))
                previous = m
            }
        }
        print("RATE_TRAJECTORY \(checks)/\(checks) pure clock checks passed; no render/device claims")
    }
}
