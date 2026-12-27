import Foundation
import XCTest
@testable import Sonar

final class SetBuilderTimeTests: XCTestCase {
    private struct Fixture: Decodable {
        let tracks: Int
        let trackMs, rate, bpm: Double
        let cases: [Example]
        struct Example: Decodable {
            let minutes, count: Int
            let durationMs, dryMs, overlapMs, skippedMs, remainingMs, nextMs: Double
        }
    }

    private func row(_ index: Int, _ ms: Double = 180_000, rate: Double = 1, bpm: Double? = nil) -> SetTimeTrack {
        let ref = "sc:\(index)"
        let analysis = bpm.map { bpm in
            var a = BlendFixtures.track(ref, bpm: bpm, nBars: 90, tailMs: 0)
            a.version = 2
            a.durationMs = ms
            a.endMs = ms
            a.bars.kicks = Array(repeating: 0x1111, count: 90)
            a.phrases = [.init(bar: 0, kind: .intro), .init(bar: 16, kind: .body), .init(bar: 64, kind: .outro)]
            return a
        }
        return .init(ref: ref, durationMs: ms, analysis: analysis, rate: rate)
    }

    private func build(_ tracks: [SetTimeTrack], _ length: SetLength = .twenty,
                       curve: SetCurve = .wave, kind: BlendType = .auto) throws -> TimedSet {
        var settings = BlendSettings.defaults
        settings.type = kind
        return try XCTUnwrap(SetBuilderTime.build(tracks, curve: curve, length: length, settings: settings, crossfadeMs: 6000))
    }

    func testCommonSetDurations() throws {
        let url = Bundle(for: Self.self).url(forResource: "set-builder-time.fixture", withExtension: "json")
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/set-builder-time.fixture.json")
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        let tracks = (0..<fixture.tracks).map { i in
            var track = row(i, fixture.trackMs, rate: fixture.rate, bpm: fixture.bpm)
            track.analysis?.phrases = [
                .init(bar: 0, kind: .intro), .init(bar: 16, kind: .body), .init(bar: 32, kind: .build),
                .init(bar: 48, kind: .drop), .init(bar: 64, kind: .body), .init(bar: 80, kind: .outro)
            ]
            return track
        }
        XCTAssertEqual(SetLength.allCases.map(\.rawValue), [0, 20, 45, 90])
        for example in fixture.cases {
            let timed = try build(tracks, XCTUnwrap(SetLength(rawValue: example.minutes)))
            XCTAssertEqual(timed.result.rows.count, example.count)
            XCTAssertEqual(timed.result.analyzed, example.count)
            XCTAssertEqual(timed.durationMs, example.durationMs)
            XCTAssertEqual(timed.dryMs, example.dryMs)
            XCTAssertEqual(timed.overlapMs, example.overlapMs)
            XCTAssertEqual(timed.skippedMs, example.skippedMs)
            XCTAssertEqual(timed.remainingMs, example.remainingMs)
            XCTAssertEqual(timed.nextMs, example.nextMs)
            XCTAssertEqual(timed.tempoMs, 0)
        }
    }

    func testOwnRatesWithoutMapsAndFallback() throws {
        let tracks = (0..<100).map { row($0, rate: 1.25) }
        for length in SetLength.allCases where length != .all {
            let set = try build(tracks, length)
            let n = (length.rawValue * 60_000 - 6000) / 138_000
            XCTAssertEqual(set.result.rows.count, n)
            XCTAssertEqual(set.durationMs, Double(144_000 * n - 6000 * (n - 1)))
            XCTAssertEqual(set.durationMs + set.remainingMs, Double(length.rawValue * 60_000))
            XCTAssertEqual(set.fallbacks, n - 1)
            XCTAssertEqual(set.overlapMs, Double(6000 * (n - 1)))
            XCTAssertEqual(set.dryMs, Double(144_000 * n))
            XCTAssertEqual(set.result.analyzed, 0)
        }
        let singleRate = try build([row(1, rate: 1.25), row(2), row(3)])
        XCTAssertEqual(singleRate.dryMs, 504_000)
        XCTAssertEqual(singleRate.durationMs, 492_000)
    }

    func testAutoRetryAndFallbackPreservePauseInVersionAndEstimate() throws {
        var a = row(1, bpm: 120)
        a.analysis?.sections = [.init(bar: 82, role: .pause, confidence: 0.8),
                                .init(bar: 89, role: .outro, confidence: 0.8)]
        let b = row(2, bpm: 120)
        let result = try XCTUnwrap(SetBuilderTime.build([a, b], curve: .wave, length: .twenty,
            settings: .defaults, crossfadeMs: 6000, order: [0, 1]))
        let points = try XCTUnwrap(SetBuilderTime.points([a, b], order: [0, 1], settings: .defaults, crossfadeMs: 6000))
        XCTAssertEqual(result.durationMs, 360_000)
        XCTAssertEqual(result.overlapMs, 0)
        XCTAssertEqual(result.transitions, points)
        XCTAssertEqual(points.first?.outMs, 180_000)
        XCTAssertEqual(points.first?.overlapMs, 0)
        var manual = BlendSettings.defaults
        manual.timing = .cutLimit
        let chosen = try XCTUnwrap(SetBuilderTime.points([a, b], order: [0, 1], settings: manual, crossfadeMs: 6000))
        XCTAssertLessThan(try XCTUnwrap(chosen.first?.outMs), 178_000)
    }

    func testFallbackMatchesRealTimePauseBoundaryAndShortRecording() throws {
        var a = row(1, bpm: 120)
        a.analysis?.sections = [.init(bar: 79, role: .pause, confidence: 0.8),
                                .init(bar: 84, role: .outro, confidence: 0.8)]
        var b = row(2, 900, bpm: 120)
        b.analysis = BlendFixtures.track(b.ref, bpm: 120, nBars: 1, tailMs: 0)
        func overlap(_ from: SetTimeTrack, _ to: SetTimeTrack) throws -> Double {
            try XCTUnwrap(SetBuilderTime.points([from, to], order: [0, 1], settings: .defaults,
                                                crossfadeMs: 6000)?.first?.overlapMs)
        }
        XCTAssertEqual(try overlap(a, b), 0)
        a.rate = 0.99
        XCTAssertEqual(try overlap(a, b), 2000 / 3.0, accuracy: 0.001)
        a.rate = 1
        a.analysis?.durationMs = 58_000
        a.durationMs = 58_000
        a.analysis?.endMs = 58_000
        a.analysis?.sections = [.init(bar: 24, role: .pause, confidence: 0.8),
                                .init(bar: 28, role: .outro, confidence: 0.8)]
        XCTAssertEqual(try overlap(a, b), 2000 / 3.0, accuracy: 0.001)
        b.analysis = nil
        XCTAssertEqual(try overlap(a, b), 300, accuracy: 0.001)
    }

    func testShortTracksUseNativeOverlapCap() throws {
        let set = try build([row(1, 10_000), row(2, 12_000)])
        XCTAssertEqual(set.overlapMs, 10_000 / 3.0, accuracy: 0.001)
        XCTAssertEqual(set.durationMs, 22_000 - 10_000 / 3.0, accuracy: 0.001)
    }

    func testShowNextEvenWhenGoingOverCostsMoreThanEndingEarly() throws {
        for length in SetLength.allCases where length != .all {
            let target = Double(length.rawValue) * 60_000
            for extra in [30_000.0, 60_000.0, 100_000.0] {
                let set = try build([row(1, target - 60_000), row(2, 66_000 + extra)], length)
                XCTAssertEqual(set.remainingMs, 60_000)
                let next = try XCTUnwrap(set.overrun(for: length))
                XCTAssertEqual(next.duration, target + extra)
                XCTAssertEqual(next.extra, extra)
                XCTAssertNil(set.overrun(for: .all))
            }
            XCTAssertNil(try build([row(1, target)], length).overrun(for: length))
            XCTAssertNil(try build([row(1, target + 1000)], length).overrun(for: length))
        }
    }

    func testUnknownDurationDuplicatesAndSkippedTrack() throws {
        let tracks = [row(1, 1_000_000), row(1), row(2, 400_000), row(3, 206_000), row(4, 0), row(5, .nan)]
        let set = try build(tracks)
        XCTAssertEqual(set.result.rows.map(\.ref), ["sc:1", "sc:3"])
        XCTAssertEqual(set.remainingMs, 0)
        XCTAssertEqual(set.unknown, 2)
        XCTAssertEqual(tracks[0].durationMs, 1_000_000)
        let none = try build([row(1, 1_900_000), row(2, 1_230_000)])
        XCTAssertTrue(none.result.rows.isEmpty)
        XCTAssertEqual(none.nextMs, 1_230_000)
        let bad = try build([row(1, 1, rate: .nan), row(2, 60_000, rate: 0), row(3, .infinity), row(4, -1)])
        XCTAssertEqual(bad.unknown, 4)
        XCTAssertTrue(bad.result.rows.isEmpty)
    }

    func testRejectPreviewAndUseFullRecordingWhenCardMissing() throws {
        var preview = row(1, 30_000, bpm: 120)
        preview.durationMs = 180_000
        let set = try build([preview, row(2)])
        XCTAssertEqual(set.durationMs, 354_000)
        XCTAssertEqual(set.result.analyzed, 0)
        var complete = row(1, rate: 2, bpm: 120)
        complete.durationMs = 0
        XCTAssertEqual(try build([complete]).durationMs, 90_000)
    }

    func testActualIncomingSpeedAndHeldTempo() throws {
        let a = row(1, bpm: 120), b = row(2, rate: 1.04, bpm: 120)
        let options = BlendFixtures.opts { $0.lengthSec = 10; $0.cutSec = 16; $0.tempoTolPct = 8
            $0.timing = .auto; $0.rateB = 1.04; $0.heldTempo = true
        }
        let anA = try XCTUnwrap(a.analysis), anB = try XCTUnwrap(b.analysis)
        let plan = try XCTUnwrap(BlendPlanner.plan(anA, anB, opts: options).first)
        XCTAssertTrue(plan.sync)
        let end = BlendMix.curvesFor(plan, nyquist: 24_000).promoteBar
        let next = BlendTimeline.expectedB(plan, anB, bar: end)
        let heard = BlendTimeline.plannedWallMs(plan, fromBar: 0, toBar: end, held: true)
        let set = try build([a, b], curve: .flat)
        let direct = plan.outMs + heard + (b.durationMs - next) / b.rate
        let held = 2000.0 * (1 - 1 / b.rate)
        XCTAssertEqual(set.durationMs, direct + held, accuracy: 0.001)
        var rendered = b
        rendered.directReturn = true
        XCTAssertEqual(try build([a, rendered], curve: .flat).durationMs, direct, accuracy: 0.001)
        XCTAssertEqual(set.fallbacks, 0)
        XCTAssertEqual(set.overlapMs, BlendTimeline.plannedWallMs(plan, fromBar: Double(plan.inAtBar),
                                                                  toBar: end, held: true), accuracy: 0.001)
    }

    func testEchoDoesNotCountTailTwiceAndFreeTempoUsesOwnSpeed() throws {
        for rate in [1.0, 1.25] {
            let a = row(1, bpm: 120), b = row(2, rate: rate, bpm: 120)
            let options = BlendFixtures.opts { $0.type = .echo; $0.lengthSec = 10; $0.cutSec = 16; $0.tempoTolPct = 8
                $0.timing = .auto; $0.rateB = rate; $0.heldTempo = true
            }
            let anA = try XCTUnwrap(a.analysis), anB = try XCTUnwrap(b.analysis)
            let plan = try XCTUnwrap(BlendPlanner.plan(anA, anB, opts: options).first)
            let set = try build([a, b], curve: .flat, kind: .echo)
            XCTAssertEqual(set.overlapMs, 1000)
            XCTAssertEqual(set.durationMs, plan.endAMs + (b.durationMs - plan.inMs) / rate, accuracy: 0.001)
            XCTAssertEqual(set.tempoMs, 0, accuracy: 0.001)
        }
    }
}
