import Foundation
import XCTest
@testable import Sonar

final class SetEnergyTests: XCTestCase {
    private struct Fixture: Decodable {
        struct Example: Decodable {
            let name: String
            let points: [Int]
            let count, offset: Int
            let lo, hi: Double
            let expected: [Double]
        }
        let version: Int
        let cases: [Example]
    }

    func testSharedTargets() throws {
        let url = Bundle(for: Self.self).url(forResource: "set-builder-energy.fixture", withExtension: "json")
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().appendingPathComponent("windows/src/player/blend/set-builder-energy.fixture.json")
        let fixture = try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
        XCTAssertEqual(fixture.version, 1)
        XCTAssertGreaterThanOrEqual(fixture.cases.count, 8)
        for example in fixture.cases {
            let p = example.points
            let points = SetEnergy(p[0], p[1], p[2])
            for (i, expected) in example.expected.enumerated() {
                XCTAssertEqual(points.target(i + example.offset, count: example.count, lo: example.lo, hi: example.hi),
                               expected, accuracy: 1e-9, example.name)
            }
        }
    }

    func testManualStepsAndPresetSeeds() {
        XCTAssertEqual(SetEnergy(.flat), SetEnergy(50, 50, 50))
        XCTAssertEqual(SetEnergy(.rise), SetEnergy(0, 50, 100))
        XCTAssertEqual(SetEnergy(.wave), SetEnergy(0, 100, 0))
        XCTAssertEqual(SetEnergy(.fall), SetEnergy(100, 50, 0))
        let points = SetEnergy(-1, 53, 105)
        XCTAssertEqual(points.warmup, 0)
        XCTAssertEqual(points.peak, 55)
        XCTAssertEqual(points.finish, 100)
    }

    func testGlobalEnergyAndOffsetOnBothSidesOfPeak() throws {
        let input = [-18, -15, -12, -9, -6, -9, -12, -15, -18].enumerated().map { i, loudness in
            SetInput(ref: "sc:\(i)", bpm: 120, key: 0, loudness: Double(loudness))
        }
        let initial = [2, 1, 0, 3, 4, 7, 8, 6, 5]
        let pins: Set<Int> = [3, 4]
        let profile = try XCTUnwrap(SetEnergy.Profile(SetEnergy(.wave), input: input, count: 9))
        let slots = SetSlots.order(input, slots: initial, pins: pins, curve: .fall, rebuild: false, profile: profile)
        XCTAssertEqual(slots, Array(0..<9))
        XCTAssertTrue(SetSlots.fits(before: initial, after: slots, pins: pins))
        XCTAssertEqual(slots.sorted(), initial.sorted())
        let high = try XCTUnwrap(SetEnergy.Profile(SetEnergy(100, 0, 100), input: input, count: 9))
        let inverted = SetSlots.order(input, slots: initial, pins: pins, curve: .wave, rebuild: false, profile: high)
        XCTAssertEqual(inverted[0], 2)
        XCTAssertEqual(inverted[5], 7)
    }

    func testManualCurveUsesTheTimedWindowAndCanPullPeakFromRemainingTracks() throws {
        let tracks = (0..<15).map { i in
            let ref = "sc:\(i)"
            var a = BlendFixtures.track(ref, bpm: 120, nBars: 90, tailMs: 0)
            a.loudness = i == 14 ? -6 : -18
            a.version = 2
            a.bars.kicks = Array(repeating: 0x1111, count: 90)
            return SetTimeTrack(ref: ref, durationMs: 180_000, analysis: a, rate: 1)
        }
        let order = Array(tracks.indices)
        let standard = try XCTUnwrap(SetBuilderTime.build(tracks, curve: .rise, length: .twenty, settings: .defaults,
                                                         crossfadeMs: 6000, order: order, preserveOccurrences: true, pins: [0]))
        let k = standard.result.rows.count
        XCTAssertTrue((6...8).contains(k))
        XCTAssertFalse(standard.result.rows.contains { $0.slot == 14 })
        func run(previous: TimedSet.Baseline?) throws -> TimedSet {
            try XCTUnwrap(SetBuilderTime.build(tracks, curve: .rise, length: .twenty, settings: .defaults,
                                               crossfadeMs: 6000, order: order, preserveOccurrences: true,
                                               energy: SetEnergy(.wave), pins: [0], previous: previous))
        }
        let cold = try run(previous: nil), warm = try run(previous: standard.baseline)
        XCTAssertEqual(cold.result, warm.result)
        XCTAssertEqual(cold.durationMs, warm.durationMs)
        XCTAssertEqual(warm.baseline?.count, k)
        XCTAssertEqual(warm.result.rows.first?.slot, 0)
        let peak = try XCTUnwrap(warm.result.rows.firstIndex { $0.slot == 14 })
        XCTAssertTrue(((k - 1) / 2...k / 2).contains(peak))
    }

    func testSpeedAndDurationInvalidateEarlierBase() throws {
        var input = (0..<30).map { SetTimeTrack(ref: "sc:\($0)", durationMs: 180_000, analysis: nil, rate: 1) }
        func count(_ length: SetLength, _ previous: TimedSet.Baseline?) throws -> TimedSet.Baseline {
            let result = SetBuilderTime.build(input, curve: .fall, length: length, settings: .defaults,
                                              crossfadeMs: 6000, energy: SetEnergy(.wave), previous: previous)
            return try XCTUnwrap(result?.baseline)
        }
        let initial = try count(.twenty, nil)
        XCTAssertEqual(initial.count, 6)
        for i in input.indices { input[i].rate = 2 }
        let faster = try count(.twenty, initial)
        XCTAssertEqual(faster.count, 14)
        XCTAssertEqual(try count(.fortyFive, faster).count, 30)
        input[0].durationMs = 0
        input[1].available = false
        XCTAssertEqual(try count(.fortyFive, faster).count, 28)
    }

    func testDraggingBackToSamePointAndRestoringAPreset() throws {
        var draft = SetDraft()
        let input = (0..<13).map { i in
            SetInput(ref: "sc:\(i)", bpm: 120, key: 0, loudness: Double(i) - 18)
        }
        func choose(_ points: SetEnergy?) throws -> SetResult {
            XCTAssertNil(draft.select(input, curve: .flat, length: .all, energy: points))
            return try XCTUnwrap(draft.result)
        }
        let classic = try choose(nil)
        let manual = try choose(SetEnergy(.rise))
        XCTAssertNotEqual(manual, classic)
        XCTAssertEqual(try choose(nil), classic)
        let pins = Set([2, 6, 10].compactMap { classic.rows[$0].slot })
        for pin in pins { draft.toggle(pin) }
        let pinned = try choose(SetEnergy(.wave))
        _ = try choose(SetEnergy(95, 10, 40))
        XCTAssertEqual(try choose(SetEnergy(.wave)), pinned)
        XCTAssertTrue(SetSlots.fits(before: classic.rows.compactMap(\.slot), after: pinned.rows.compactMap(\.slot), pins: pins))
    }

    func testChangingLengthDoesNotRebasePinsOnPreviousManualResult() throws {
        var draft = SetDraft()
        let input = (0..<13).map { SetInput(ref: "sc:\($0)", bpm: 120, key: 0, loudness: Double($0) - 18) }
        _ = draft.select(input, curve: .rise, length: .all)
        draft.toggle(0)
        _ = draft.select(input, curve: .rise, length: .all, energy: SetEnergy(.fall))
        XCTAssertNotEqual(draft.result?.rows.compactMap(\.slot), Array(input.indices))
        let next = try XCTUnwrap(draft.select(input, curve: .rise, length: .twenty, energy: SetEnergy(.wave)))
        XCTAssertEqual(next.order, Array(input.indices))
    }
}
