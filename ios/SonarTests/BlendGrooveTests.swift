import Foundation
import XCTest
@testable import Sonar

// Те же сигналы, позиции и темповые отношения, что в windows/src/player/blend/groove.test.ts.
final class BlendGrooveTests: XCTestCase {
    private let starts = [1000.0, 3000, 5000, 7000, 9000, 11000, 13000, 15000]
    private let four = 0x1111
    private let mask = [1, 0, 0, 0, 0, 0x4440, 0x1111, 0]

    private func features(_ times: [Int], hz: Double) -> BlendFrames {
        let rate = Double(BlendFeatures.sampleRate)
        var x = [Float](repeating: 0, count: BlendFeatures.sampleRate * 18)
        for ms in times {
            let base = BlendMath.jsRoundInt(Double(ms) * rate / 1000)
            for i in 0..<Int(ceil(0.12 * rate)) {
                let envelope = 0.7 * exp(-Double(i) / (0.035 * rate))
                x[base + i] = Float(envelope * sin(2 * .pi * hz * Double(i) / rate))
            }
        }
        return BlendFeatures.frames(of: x)
    }

    private func track(_ kicks: [Int]) -> BlendAnalysis {
        var a = BlendFixtures.track("fixture", nBars: kicks.count)
        a.version = 2
        a.bars.low = kicks.map { _ in 0.9 }
        a.bars.onsets = a.bars.low
        a.bars.kicks = kicks
        return a
    }

    func testAttackPositionsSilenceAndHighFrequencies() {
        let times = [1000, 11750, 12250, 12750, 13000, 13500, 14000, 14500]
        let empty = starts.map { _ in 0 }
        let bass = features(times, hz: 75)
        XCTAssertEqual(BlendGroove.kickMasks(bass, starts: starts, barMs: 2000), mask)
        XCTAssertEqual(BlendStructure.barFeatures(bass, starts: starts, barMs: 2000).bars.kicks, mask)
        XCTAssertEqual(BlendGroove.kickMasks(features(times, hz: 3800), starts: starts, barMs: 2000), empty)
        XCTAssertEqual(BlendGroove.kickMasks(features([], hz: 75), starts: starts, barMs: 2000), empty)
    }

    func testPlateauCountsOnceAtFirstFrame() {
        let zero = [Float](repeating: 0, count: 6)
        let f = BlendFrames(count: 6, rms: zero, low: [0, 0, 1, 1, 0, 0], mid: zero,
                            fluxLow: [0, 0, 1, 1, 0, 0], fluxMid: zero, fluxHigh: zero,
                            chroma: [Float](repeating: 0, count: 72))
        XCTAssertEqual(BlendGroove.kickMasks(f, starts: [BlendFeatures.frameTimeMs(2)],
                                              barMs: 16 * BlendFeatures.frameMs), [1])
    }

    func testSustainedOnly() {
        XCTAssertEqual(BlendGroove.groove(mask + [0, 1], from: 0, until: 10), [86, 90, 94, 96, 100, 104, 108])
        XCTAssertEqual(BlendGroove.groove(mask, from: 6, until: 8), [96, 100, 104, 108])
        XCTAssertEqual(BlendGroove.groove([1, 0, 0, 0x11, 0, 1], from: 0, until: 6), [])
        XCTAssertEqual(BlendGroove.groove([0x1113], from: 0, until: 0.75), [0, 4, 8])
    }

    func testNoBassAndIncompleteMapAreDifferent() {
        let a = track(starts.map { _ in four })
        var b = track(starts.map { _ in 0 })
        for i in b.bars.low.indices { b.bars.low[i] = 0.05 }
        XCTAssertEqual(BlendPlanner.bassTransfer(a, b, out: 0, entry: 0, bars: 8, ratio: 1), 7.75)
        XCTAssertNil(BlendPlanner.bassTransfer(a, b, out: 0, entry: 1, bars: 8, ratio: 1))
    }

    func testIncomingSeriesAndTempoRatio() {
        let a = track(starts.map { _ in four })
        var b = track(mask)
        XCTAssertEqual(BlendPlanner.bassTransfer(a, b, out: 0, entry: 0, bars: 8, ratio: 1), 5.375)
        XCTAssertEqual(BlendPlanner.bassTransfer(a, b, out: 0, entry: 1, bars: 8, ratio: 1), 4.375)
        XCTAssertEqual(BlendPlanner.bassTransfer(a, b, out: 0, entry: 1, bars: 4, ratio: 2), 2.1875)
        XCTAssertEqual(BlendPlanner.bassTransfer(a, b, out: 0, entry: 4, bars: 4, ratio: 0.5), 2.75)
        b.gridStable = false
        XCTAssertNil(BlendPlanner.bassTransfer(a, b, out: 0, entry: 0, bars: 8, ratio: 1))
    }

    func testOutgoingSeriesAndNoLegacyGuessWhenBothMapsPresent() {
        let a = track([four, four, four, 0x11, 0, 0, 0, 1])
        let b = track(starts.map { _ in four })
        XCTAssertEqual(BlendGroove.guidedSwap(a.bars, b.bars, out: 0, entry: 0, bars: 8, ratio: 1), 3.5)
        XCTAssertEqual(BlendGroove.guidedSwap(b.bars, b.bars, out: 0, entry: 0, bars: 8, ratio: 1), 4)
        var lone = track([1, 0, 0, 0, 1, 0, 0, 1])
        XCTAssertNil(BlendGroove.guidedSwap(b.bars, lone.bars, out: 0, entry: 0, bars: 8, ratio: 1))
        for i in 0..<5 { lone.bars.low[i] = 0 }
        XCTAssertNil(BlendPlanner.bassTransfer(b, lone, out: 0, entry: 0, bars: 8, ratio: 1))
        lone.version = 1
        lone.bars.kicks = nil
        XCTAssertEqual(BlendPlanner.bassTransfer(b, lone, out: 0, entry: 0, bars: 8, ratio: 1), 5)
    }

    func testOnlyAutomaticSynchronizedBassUsesMasks() throws {
        let a = track(Array(repeating: four, count: 64))
        var b = track(mask + Array(repeating: four, count: 56))
        let auto = BlendFixtures.opts { $0.timing = .auto; $0.cutSec = 0; $0.lengthSec = 15 }
        let plans = BlendPlanner.plan(a, b, opts: auto)
        let swap = try XCTUnwrap(plans.first { $0.kind == .bass })
        XCTAssertEqual(swap.bars, 8)
        XCTAssertEqual(swap.bassSwapBar, 5.375)
        let c = BlendMix.curvesFor(swap, nyquist: BlendFixtures.nyquist)
        let left = try XCTUnwrap(c.a[.low])
        let right = try XCTUnwrap(c.b[.low])
        XCTAssertEqual(left[1].bar, right[0].bar, accuracy: 1e-10)
        XCTAssertEqual(right[1].bar, 5.375, accuracy: 1e-10)
        XCTAssertEqual(right[1].v, 0)
        XCTAssertTrue(plans.allSatisfy { ($0.sync && $0.kind == .bass) || $0.bassSwapBar == nil })
        var manual = auto
        manual.type = .bass
        let forced = try XCTUnwrap(BlendPlanner.plan(a, b, opts: manual).first)
        XCTAssertEqual(forced.kind, .bass)
        XCTAssertNil(forced.bassSwapBar)
        b.gridStable = false
        XCTAssertTrue(BlendPlanner.plan(a, b, opts: auto).allSatisfy { $0.bassSwapBar == nil })
    }
}
