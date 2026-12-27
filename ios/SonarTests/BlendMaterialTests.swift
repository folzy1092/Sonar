import XCTest
@testable import Sonar

final class BlendMaterialTests: XCTestCase {
    private let options = BlendFixtures.opts { $0.timing = .auto }

    private func sample(_ ref: String, seconds: Double, level: Double, fade: Bool = false) -> BlendAnalysis {
        let rate = Double(BlendAnalyzer.sampleRate)
        let n = Int((seconds * rate).rounded())
        let mono: [Float] = (0..<n).map { i in
            let gain = fade ? pow(1 - Double(i) / Double(n), 2) : 1
            return Float(gain * level * sin(Double(i) * 2 * .pi * 220 / rate))
        }
        return BlendAnalyzer.analyze(mono, ref: ref)
    }

    func testQuietAmbientFadeAndLoudEnd() {
        let quiet = sample("quiet", seconds: 8, level: 0.00001)
        let fade = sample("fade", seconds: 8, level: 0.7, fade: true)
        let loud = sample("loud", seconds: 8, level: 0.8)
        XCTAssertGreaterThan(quiet.endMs, 7900)
        XCTAssertLessThan(fade.endMs, quiet.endMs)
        XCTAssertGreaterThan(loud.endMs, 7900)
        for a in [quiet, fade, loud] {
            XCTAssertNil(BlendTailAnalysis.analyze(a).coda)
            for p in BlendPlanner.plan(a, loud, opts: options) {
                XCTAssertGreaterThanOrEqual(p.inMs, 0)
                XCTAssertGreaterThanOrEqual(p.outMs, 0)
                XCTAssertLessThanOrEqual(p.endAMs, a.durationMs - 300)
            }
        }
    }

    func testShortJinglesDoNotUseTrailingSilenceToFit() {
        let a = sample("a", seconds: 0.4, level: 0.6)
        let b = sample("b", seconds: 0.8, level: 0.3)
        XCTAssertTrue(BlendPlanner.plan(a, b, opts: options).isEmpty)
        XCTAssertTrue(BlendPlanner.plan(b, a, opts: options).isEmpty)
        let long = BlendFixtures.track("long", bpm: 120)
        let short = BlendFixtures.track("short", bpm: 120, nBars: 1, tailMs: 28000)
        XCTAssertFalse(BlendTailAnalysis.fitsMaterial(long, short, outMs: 100000, endAMs: 120000,
                                                       inMs: -1, usedB: 1000, automatic: true))
        XCTAssertTrue(BlendPlanner.plan(long, short, opts: options).isEmpty)
    }

    func testConfirmedPauseBeforeLoudEndingRemainsIntact() {
        var a = BlendFixtures.track("a", bpm: 120, tailMs: 0)
        let b = BlendFixtures.track("b", bpm: 120)
        a.sections = [.init(bar: 52, role: .pause, confidence: 0.8), .init(bar: 60, role: .outro, confidence: 0.8)]
        let plans = BlendPlanner.plan(a, b, opts: options)
        XCTAssertFalse(plans.isEmpty)
        for p in plans {
            XCTAssertGreaterThanOrEqual(p.outMs, 120000)
            XCTAssertLessThanOrEqual(p.endAMs + (p.kind == .echo ? 1000 : 0), a.durationMs - 300)
        }
        a.sections?[1].bar = 63
        XCTAssertTrue(BlendPlanner.plan(a, b, opts: options).isEmpty)
        a.sections?[0].confidence = 0.3
        XCTAssertFalse(BlendPlanner.plan(a, b, opts: options).isEmpty)
    }
}
