import Foundation
import XCTest
@testable import Sonar

// Единственный набор частот, смещений и пар — windows/src/player/blend/pulse.fixture.json.
final class BlendPulseTests: XCTestCase {
    private struct Pair: Decodable {
        let bpmA: Double, bpmB: Double, maskA: Int, maskB: Int, sync: Bool

        init(from decoder: Decoder) throws {
            var row = try decoder.unkeyedContainer()
            bpmA = try row.decode(Double.self)
            bpmB = try row.decode(Double.self)
            maskA = try row.decode(Int.self)
            maskB = try row.decode(Int.self)
            sync = try row.decode(Bool.self)
        }
    }

    private struct Fixture: Decodable {
        let beatMs: Int, firstMs: Int, driftMs: [Int], octaves: [Pair]

        func signal(_ drift: [Int], weights: [Double] = [1, 1, 1, 1]) -> [Float] {
            let rate = Double(BlendFeatures.sampleRate)
            let seconds = max(14, 3 + (drift.count + 1) / 2)
            var samples = [Float](repeating: 0, count: BlendFeatures.sampleRate * seconds)
            for (j, offset) in drift.enumerated() {
                let at = BlendMath.jsRoundInt(Double(firstMs + j * beatMs + offset) * rate / 1000)
                for i in 0..<Int(ceil(0.12 * rate)) {
                    let amp = weights[j % 4] * exp(-Double(i) / (0.035 * rate))
                    samples[at + i] = Float(amp * sin(2 * .pi * 75 * Double(i) / rate))
                }
            }
            return samples
        }

        func profile(_ drift: [Int], weights: [Double] = [1, 1, 1, 1]) -> BlendBars {
            let f = BlendFeatures.frames(of: signal(drift, weights: weights))
            let starts = (0..<6).map { Double(firstMs + $0 * beatMs * 4) }
            return BlendStructure.barFeatures(f, starts: starts, barMs: Double(beatMs * 4)).bars
        }
    }

    private func load() throws -> Fixture {
        let url = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/pulse.fixture.json")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    private func track(_ ref: String, bpm: Double = 128, mask: Int = 15) -> BlendAnalysis {
        var a = BlendFixtures.track(ref, bpm: bpm)
        a.version = 2
        a.bars.kicks = a.bars.low.map { _ in 0x1111 }
        a.bars.pulse = a.bars.low.map { _ in 95 }
        a.bars.accents = a.bars.low.map { _ in mask }
        return a
    }

    func testLocalAccelerationAndDeceleration() throws {
        let f = try load()
        for sign in [-1, 1] {
            let pulse = try XCTUnwrap(f.profile(f.driftMs.map { sign * $0 }).pulse)
            XCTAssertGreaterThanOrEqual(pulse[0], 90)
            XCTAssertGreaterThanOrEqual(pulse[1], 90)
            XCTAssertLessThan(pulse[3], 60)
            XCTAssertTrue((0..<20).contains(pulse[4]))
            XCTAssertEqual(pulse[5], -1)
        }
    }

    func testAccentsOnStrongAndWeakBeatsSilenceAndSteadyKick() throws {
        let f = try load()
        let cases: [([Double], Int)] = [
            ([1, 0.15, 1, 0.15], 5), ([0.15, 1, 0.15, 1], 10), ([1, 1, 1, 1], 15), ([0, 0, 0, 0], 0)
        ]
        for (weights, mask) in cases {
            let bars = f.profile(Array(repeating: 0, count: 20), weights: weights)
            XCTAssertEqual(bars.accents, [mask, mask, mask, mask, mask, 0])
        }
    }

    func testDriftOutsideSearchRadiusDoesNotRestoreSync() throws {
        let f = try load()
        let steady = f.profile(Array(repeating: 0, count: 20))
        for offset in [170, 210, 240] {
            let a = f.profile(Array(repeating: offset, count: 20))
            XCTAssertEqual(a.pulse, [0, 0, 0, 0, 0, -1])
            XCTAssertFalse(BlendPulse.localSync(a, steady, out: 0, entry: 0, bars: 5, ratio: 1))
        }
    }

    func testGlobalStabilityCannotMask119msOfDriftInLastFourBars() throws {
        let f = try load()
        let steady = f.profile(Array(repeating: 0, count: 20))
        for sign in [-1, 1] {
            let drift = Array(repeating: 0, count: 64 * 4) + f.driftMs.map { $0 * sign } + [119 * sign]
            let a = BlendAnalyzer.analyze(f.signal(drift), ref: "local:live")
            XCTAssertEqual(a.bpm, 120, accuracy: 0.05)
            XCTAssertTrue(a.gridStable)
            XCTAssertTrue(BlendPulse.localSync(a.bars, steady, out: 0, entry: 0, bars: 4, ratio: 1))
            XCTAssertFalse(BlendPulse.localSync(a.bars, steady, out: a.bars.low.count - 4, entry: 0, bars: 4, ratio: 1))
        }
    }

    func testBothDirectionsAndParityOfOctaveCandidates() throws {
        let pairs = try load().octaves
        XCTAssertGreaterThanOrEqual(pairs.count, 11)
        for p in pairs {
            let a = track("a", bpm: p.bpmA, mask: p.maskA)
            let b = track("b", bpm: p.bpmB, mask: p.maskB)
            let plans = BlendPlanner.plan(a, b, opts: BlendFixtures.opts)
            XCTAssertFalse(plans.isEmpty)
            XCTAssertEqual(plans.contains(where: \.sync), p.sync, "\(p)")
            for plan in plans {
                for bar in [0, Double(plan.bars) / 2, Double(plan.bars)] {
                    let bpm = BlendMix.tempoAt(plan, bar: bar)
                    let rate = bpm.map { $0 * plan.beatRatio / b.bpm } ?? BlendFixtures.opts.rateB
                    XCTAssertEqual(rate, 1, accuracy: 0.00001)
                }
            }
            if !p.sync { XCTAssertTrue(plans.allSatisfy { $0.kind != .bass && $0.kind != .drop }) }
        }
    }

    func testDriftAtEitherEndRemovesSynchronizedPlansOnly() {
        for left in [true, false] {
            var a = track("a"), b = track("b")
            XCTAssertTrue(BlendPlanner.plan(a, b, opts: BlendFixtures.opts).contains(where: \.sync))
            if left { for i in 40..<64 { a.bars.pulse?[i] = 10 } }
            else { for i in 0..<18 { b.bars.pulse?[i] = 10 } }
            let plans = BlendPlanner.plan(a, b, opts: BlendFixtures.opts)
            XCTAssertFalse(plans.isEmpty)
            XCTAssertTrue(plans.allSatisfy { !$0.sync && $0.parts[.tempo] == 0 })
        }
    }
}
