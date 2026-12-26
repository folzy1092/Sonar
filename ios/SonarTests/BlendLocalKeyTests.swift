import Foundation
import XCTest
@testable import Sonar

// Зеркало local-key.test.ts и planner.test.ts. Только распределения энергии и синтетические карты.
final class BlendLocalKeyTests: XCTestCase {
    private func keyed(_ ref: String, _ key: Int, bpm: Double = 128) -> BlendAnalysis {
        var a = BlendFixtures.track(ref, bpm: bpm, key: key)
        a.version = 2
        a.bars.kicks = a.bars.low.map { _ in 0x1111 }
        a.bars.localKey = a.bars.low.map { _ in key }
        a.bars.localKeyConf = a.bars.low.map { _ in 68 }
        return a
    }

    private func bass(_ a: BlendAnalysis, _ b: BlendAnalysis) throws -> TransitionPlan {
        let opts = BlendFixtures.opts { $0.type = .bass; $0.cutSec = 0 }
        return try XCTUnwrap(BlendPlanner.plan(a, b, opts: opts).first)
    }

    func testMainKeyExitKeyAndEmptyTail() {
        let c: [Float] = [5, 2, 3.5, 2, 4.5, 4, 2, 4.5, 2, 3.5, 1.5, 4]
        let d = c.indices.map { c[($0 + 10) % 12] }
        let all = Array(repeating: c, count: 50) + Array(repeating: d, count: 8)
            + Array(repeating: [Float](repeating: 0, count: 12), count: 6)
        let sum = c.indices.map { 50 * Double(c[$0]) + 8 * Double(d[$0]) }
        XCTAssertEqual(BlendKey.key(ofChroma: sum).key, 0)
        let result = BlendKey.tonalWindows(all)
        XCTAssertEqual(result.localKey.count, all.count)
        XCTAssertEqual(result.localKey[15], 0)
        XCTAssertEqual(result.localKey[54], 2)
        XCTAssertGreaterThanOrEqual(result.localKeyConf[54], 15)
        XCTAssertEqual(result.localKey[58], -1)
        XCTAssertEqual(result.localKey.last, -1)
        XCTAssertEqual(result.localKeyConf.last, 0)
    }

    func testExitKeyOverridesGlobalKey() throws {
        var a = keyed("a", 0)
        let b = keyed("b", 1)
        XCTAssertEqual(try bass(a, b).shift, -1)
        for i in 52..<64 { a.bars.localKey?[i] = 1 }
        let plan = try bass(a, b)
        XCTAssertEqual(plan.shift, 0)
        XCTAssertEqual(plan.parts[.key], 1)
    }

    func testUncertainChangedOrMixedEntryDoesNotShift() throws {
        let a = keyed("a", 0)
        var b = keyed("b", 1)
        b.bars.localKeyConf = Array(repeating: 6, count: 64)
        XCTAssertEqual(try bass(a, b).shift, 0)
        b.bars.localKeyConf = Array(repeating: 70, count: 64)
        for i in 0..<16 { b.bars.localKey?[i] = 2 }
        XCTAssertEqual(try bass(a, b).shift, 0)
        b.bars.localKey = (0..<64).map { $0.isMultiple(of: 2) ? 3 : 1 }
        XCTAssertEqual(try bass(a, b).shift, 0)
    }

    func testMixedMapsAndLegacyPair() throws {
        let a = BlendFixtures.track("a", key: 0)
        let b = BlendFixtures.track("b", key: 1)
        XCTAssertEqual(try bass(keyed("a", 0), b).shift, 0)
        XCTAssertEqual(try bass(a, keyed("b", 1)).shift, 0)
        XCTAssertEqual(try bass(a, b).shift, -1)
    }

    func testLateOneBarFilterCannotBorrowConfidenceFromUnheardBars() throws {
        func dense(_ ref: String, _ key: Int, bpm: Double) -> BlendAnalysis {
            var a = keyed(ref, key, bpm: bpm)
            a.bars.low = Array(repeating: 0.9, count: 64)
            a.bars.onsets = a.bars.low
            a.bars.energy = a.bars.low
            return a
        }
        let opts = BlendFixtures.opts { $0.timing = .auto; $0.lengthSec = 10; $0.cutSec = 0 }
        let plans = BlendPlanner.plan(dense("a", 0, bpm: 100), dense("b", 1, bpm: 71), opts: opts)
        let filter = try XCTUnwrap(plans.first)
        XCTAssertEqual(filter.kind, .filter)
        XCTAssertEqual(filter.bars - filter.inAtBar, 1)
        XCTAssertFalse(filter.sync)
        XCTAssertEqual(filter.shift, 0)
    }
}
