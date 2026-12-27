import XCTest
@testable import Sonar

// Те же пары, что в windows/src/player/blend/planner.test.ts.
final class BlendLengthTests: XCTestCase {
    private let opts = BlendFixtures.opts { $0.timing = .auto; $0.cutSec = 0; $0.lengthSec = 16 }

    private func fresh(_ ref: String, bpm: Double = 120, energy: Double = 0.2) -> BlendAnalysis {
        var track = BlendFixtures.track(ref, bpm: bpm, energy: energy)
        track.version = 2
        track.bars.low = track.bars.energy
        track.bars.onsets = track.bars.energy
        track.bars.mid = track.bars.energy
        return track
    }

    private func voices(_ start: Double, _ end: Double) -> BlendVocalTiming {
        .init(confidence: 0.95, spans: [.init(startMs: start, endMs: end, role: .main)])
    }

    func testFirstUnfinishedVoiceIncludesNestedLinesAndExactBoundaries() {
        let times = [[1, 5], [4, 10], [6, 7], [8, 9], [12, 50], [15, 25], [40, 60], [60, 61]]
        let spans = times.map { BlendVocalTiming.Span(startMs: Double($0[0]), endMs: Double($0[1]), role: .main) }
        let index = BlendPlanner.SpanIndex(spans)
        for ms in stride(from: 0.0, through: 65, by: 0.5) {
            XCTAssertEqual(index.firstUnfinished(at: ms), spans.firstIndex { $0.endMs > ms } ?? spans.count)
        }
        XCTAssertEqual(BlendPlanner.SpanIndex([]).firstUnfinished(at: 1), 0)
    }

    func testVoiceScoreWithLongVerseAndBackingMatchesContributions() {
        let a = fresh("a"), b = fresh("b")
        let linesA: [BlendVocalTiming.Span] = [
            .init(startMs: 100_000, endMs: 126_000, role: .main),
            .init(startMs: 106_000, endMs: 106_150, role: .adlib),
            .init(startMs: 121_000, endMs: 122_000, role: .adlib)
        ]
        let linesB: [BlendVocalTiming.Span] = [
            .init(startMs: 4500, endMs: 18_000, role: .main),
            .init(startMs: 6000, endMs: 6050, role: .adlib),
            .init(startMs: 14_000, endMs: 14_500, role: .adlib)
        ]
        let plan = BlendFixtures.planOf(.smooth) { $0.outMs = 110_000; $0.inMs = 8000; $0.bars = 8 }
        func overlap(_ left: [BlendVocalTiming.Span], _ right: [BlendVocalTiming.Span]) -> Double {
            var options = opts
            options.vocalsA = .init(confidence: 0.95, spans: left)
            options.vocalsB = .init(confidence: 0.95, spans: right)
            return BlendPlanner.vocalOverlap(plan, BlendPair(a, b, opts: options))
        }
        var expected = 0.0
        for left in linesA {
            for right in linesB { expected += overlap([left], [right]) }
        }
        XCTAssertGreaterThan(expected, 0)
        XCTAssertEqual(overlap(linesA, linesB), expected, accuracy: 0.00000001)
    }

    func testCalmPairAllowsWholePhraseAndAllFiveLengths() throws {
        let a = fresh("a"), b = fresh("b")
        let choices = BlendPlanner.plan(a, b, opts: opts)
        let best = try XCTUnwrap(choices.first)
        XCTAssertEqual(best.bars, 16)
        XCTAssertEqual(best.kind, .smooth)
        XCTAssertEqual(best.outMs, 48 * 2000)
        XCTAssertEqual(best.inMs, 0)
        XCTAssertTrue(Set(choices.map(\.bars)).isSuperset(of: [1, 2, 4, 8, 16]))
        XCTAssertEqual(BlendPlanner.plan(a, b, opts: opts), choices)
        for plan in choices {
            let curves = BlendMix.curvesFor(plan, nyquist: BlendFixtures.nyquist)
            for deck in [curves.a, curves.b] {
                for keys in deck.values {
                    XCTAssertTrue(keys.allSatisfy { $0.bar >= 0 })
                }
            }
        }
    }

    func testVoicesShortenOverlapAndManualTimingPreservesOriginalShape() throws {
        var a = fresh("a", energy: 0.9), b = fresh("b", energy: 0.9)
        var dense = opts
        dense.lengthSec = 10
        dense.vocalsA = voices(90_000, 128_000)
        dense.vocalsB = voices(0, 25_000)
        let best = try XCTUnwrap(BlendPlanner.plan(a, b, opts: dense).first)
        let curves = BlendMix.curvesFor(best, nyquist: BlendFixtures.nyquist)
        XCTAssertLessThanOrEqual(curves.promoteBar - Double(best.inAtBar), 2)
        var exact = dense
        exact.timing = .startBefore(seconds: 16)
        let plans = BlendPlanner.plan(a, b, opts: exact)
        dense.type = .smooth
        let manual = try XCTUnwrap(BlendPlanner.plan(a, b, opts: dense).first)
        XCTAssertEqual(manual.bars, BlendPlanner.shapeOf(.smooth, base: BlendPlanner.lengthBars(10, tempo: 120)).bars)
        a.version = 1
        b.version = 1
        XCTAssertFalse(plans.isEmpty)
        XCTAssertEqual(plans, BlendPlanner.plan(a, b, opts: exact))
    }

    func testIncomingRecordingHasRoomForEndOfTransitionAtRequestedSpeed() {
        let a = fresh("a")
        var b = fresh("b")
        b.durationMs = 3700
        b.endMs = b.durationMs
        var fast = opts
        fast.rateB = 1.25
        let plans = BlendPlanner.plan(a, b, opts: fast)
        XCTAssertFalse(plans.isEmpty)
        for plan in plans {
            let end = BlendMix.curvesFor(plan, nyquist: BlendFixtures.nyquist).endBar
            let used = (end - Double(plan.inAtBar)) * 2000 * (plan.sync ? plan.beatRatio : 1.25)
            XCTAssertLessThanOrEqual(plan.inMs + used, b.durationMs - 300)
        }
        b.durationMs = 900
        b.endMs = b.durationMs
        XCTAssertTrue(BlendPlanner.plan(a, b, opts: opts).isEmpty)
    }

    func testMatchedPhraseBoundariesIncludeShortIntros() throws {
        for intro in [1, 4, 8] {
            var a = fresh("a"), b = fresh("b")
            a.phrases = [.init(bar: 0, kind: .body), .init(bar: 64 - intro, kind: .outro)]
            b.phrases = [.init(bar: 0, kind: .intro), .init(bar: intro, kind: .body)]
            var normal = opts
            normal.lengthSec = 10
            let choices = BlendPlanner.plan(a, b, opts: normal)
            let match = try XCTUnwrap(choices.first { $0.inAtBar == 0 && $0.bars == intro })
            XCTAssertGreaterThanOrEqual(match.parts[.phrases] ?? 0, 0.95)
            XCTAssertEqual(choices.first, match)
            XCTAssertTrue(match.sync)
            XCTAssertEqual(match.outMs, Double(64 - intro) * 2000)
            XCTAssertEqual(match.inMs, 0)
            let offset = try XCTUnwrap(choices.first { $0.kind == match.kind && $0.bars != intro })
            XCTAssertGreaterThan(match.score, offset.score)
        }
    }

    func testLateFilterWithSameAudibleCueCountsOnce() throws {
        var a = fresh("a", bpm: 100, energy: 0.9)
        let b = fresh("b", bpm: 71, energy: 0.9)
        a.durationMs = a.endMs + 500
        var dense = opts
        dense.lengthSec = 10
        dense.vocalsA = voices(a.endMs - 20_000, a.endMs)
        dense.vocalsB = voices(0, 24_000)
        let choices = BlendPlanner.plan(a, b, opts: dense)
        let best = try XCTUnwrap(choices.first)
        XCTAssertEqual(choices.filter { $0.kind == .filter }.map(\.bars), [2])
        XCTAssertEqual(best.kind, .filter)
        XCTAssertEqual(best.inAtBar, 1)
        XCTAssertEqual(best.outMs, 148_800)
        XCTAssertEqual(best.endAMs, 153_600)
        XCTAssertEqual(best.inMs, 0)
        // Тот же стык с обычным фильтром и с разметкой первого слова.
        XCTAssertEqual(best.vocalPickup, true)
        var regular = best
        regular.vocalPickup = nil
        let pair = BlendPair(a, b, opts: dense)
        let regularOverlap = BlendPlanner.vocalOverlap(regular, pair)
        // Исторический контроль. У старого фильтра вход занимал целую долю.
        // Для 100→71 это восемь окон по 300 мс на последнем такте.
        var oldOverlap = 0.0
        for i in 0..<8 {
            let x = (Double(i) + 0.5) / 8
            let aGain = x < 0.25 ? 1 - 0.82 * x / 0.25 : 0.18 * (1 - x) / 0.75
            let bGain = sin(min(1, x / 0.25) * .pi / 2)
            oldOverlap += 0.3 * aGain * bGain
        }
        XCTAssertGreaterThan(regularOverlap, oldOverlap)
        let newOverlap = BlendPlanner.vocalOverlap(best, pair)
        XCTAssertLessThan(newOverlap, oldOverlap)
        regular.parts[.vocal] = 1 / (1 + 2 * oldOverlap)
        let control = ScorePart.allCases.reduce(0.0) { $0 + $1.weight * (regular.parts[$1] ?? 0) }
        XCTAssertEqual(BlendMath.round(control / BlendPlanner.weightSum, 4), 0.7151, accuracy: 0.00001)
        regular.parts[.vocal] = 1 / (1 + 2 * regularOverlap)
        let drums = ScorePart.allCases.reduce(0.0) { $0 + $1.weight * (regular.parts[$1] ?? 0) }
        XCTAssertEqual(BlendMath.round(drums / BlendPlanner.weightSum, 4), 0.7077, accuracy: 0.00001)
        XCTAssertEqual(best.score, 0.7419, accuracy: 0.00001)
        dense.type = .filter
        XCTAssertEqual(BlendPlanner.plan(a, b, opts: dense).first?.bars, 4)
    }
}
