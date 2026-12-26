import XCTest
@testable import Sonar

/// Общие примеры с windows/src/player/blend/set-builder-slots.test.ts и Android SetSlotsTest.kt.
final class SetSlotsTests: XCTestCase {
    private let input = (0..<13).map { SetInput(ref: "sc:\($0)", bpm: 120, key: 0, loudness: -9) }
    private let slots = Array(0..<13)

    func testFourPinnedPositionsAndThreeIndependentGaps() {
        let pins: Set<Int> = [0, 4, 8, 12]
        let next = SetSlots.order(input, slots: slots, pins: pins, curve: .wave, rebuild: true)
        XCTAssertTrue(SetSlots.fits(before: slots, after: next, pins: pins))
        for first in [1, 5, 9] {
            let group = next[first..<(first + 3)]
            XCTAssertNotEqual(group, slots[first..<(first + 3)])
            XCTAssertEqual(group.sorted(), Array(first..<(first + 3)))
        }
        XCTAssertEqual(slots, Array(input.indices))
    }

    func testChangingLengthCannotMoveOrOmitAPin() {
        let pins: Set<Int> = [2, 8]
        XCTAssertTrue(SetSlots.fits(before: slots, after: Array(slots.prefix(9)), pins: pins))
        for after in [Array(slots.prefix(8)), Array(slots.dropFirst()), Array(slots.reversed())] {
            XCTAssertFalse(SetSlots.fits(before: slots, after: after, pins: pins))
        }
        XCTAssertFalse(SetSlots.fits(before: slots, after: slots, pins: [29]))
    }

    func testMixedAnalysisAndLockedTail() {
        let mixed = slots.map { i in
            SetInput(ref: input[i].ref, bpm: i > 9 ? nil : 100 + Double(i), key: i * 7 % 24, loudness: -9)
        }
        let order = SetSlots.order(mixed, slots: slots, pins: [], curve: .fall, rebuild: false)
        XCTAssertEqual(order.map { mixed[$0].ref }, SetBuilder.build(mixed, curve: .fall).rows.map(\.ref))
        let reshaped = SetSlots.order(mixed, slots: slots, pins: [9], curve: .wave, rebuild: true)
        XCTAssertEqual(Array(reshaped.suffix(4)), [9, 10, 11, 12])
        XCTAssertEqual(SetSlots.order(mixed, slots: slots, pins: Set(slots), curve: .rise, rebuild: true), slots)
    }

    func testCountBothSidesOfPinnedRow() {
        var mixed = input
        mixed[5] = SetInput(ref: "sc:5", bpm: 159, key: 0, loudness: -9)
        let result = SetSlots.rank(mixed, slots: slots)
        XCTAssertEqual(result.jumps, 2)
        XCTAssertEqual(result.rows.filter(\.jump).map(\.ref), ["sc:5", "sc:6"])
    }

    func testTwoAnalyzedRowsRequiredInOneGap() {
        let mixed = input + [SetInput(ref: "tail", bpm: nil, key: nil, loudness: nil)]
        let rows = SetSlots.rank(mixed, slots: Array(mixed.indices)).rows
        let odd = Set(stride(from: 1, through: 11, by: 2))
        XCTAssertFalse(SetSlots.canRebuild(rows, pins: odd))
        XCTAssertTrue(SetSlots.canRebuild(rows, pins: odd.subtracting([11])))
    }

    func testDuplicateRefsHaveIndependentSlots() {
        let repeated = Array(repeating: input[1], count: slots.count)
        let ranked = SetSlots.rank(repeated, slots: [2, 1, 0, 1, 99])
        XCTAssertEqual(ranked.rows.compactMap(\.slot), [2, 1, 0])
        XCTAssertEqual(ranked.analyzed, 3)
        XCTAssertEqual(ranked.rows.map(\.ref), ["sc:1", "sc:1", "sc:1"])
        let next = SetSlots.order(repeated, slots: slots, pins: [3], curve: .wave, rebuild: true)
        XCTAssertEqual(next[3], 3)
        XCTAssertEqual(next.sorted(), slots)
    }

    func testTimedSetUsesExactOrderAndPerOccurrenceSpeed() throws {
        var tracks = slots.map { SetTimeTrack(ref: "sc:\($0)", durationMs: 180_000, analysis: nil, rate: 1) }
        tracks[6] = SetTimeTrack(ref: "sc:9", durationMs: 180_000, analysis: nil, rate: 2)
        let order = [6, 9, 0, 2, 3, 4, 7, 11]
        func build() throws -> TimedSet {
            try XCTUnwrap(SetBuilderTime.build(tracks, curve: .wave, length: .twenty, settings: .defaults,
                                               crossfadeMs: 6000, order: order, preserveOccurrences: true))
        }
        let timed = try build()
        XCTAssertEqual(timed.result.rows.compactMap(\.slot), Array(order.prefix(7)))
        XCTAssertEqual(timed.result.rows.prefix(2).map(\.ref), ["sc:9", "sc:9"])
        XCTAssertEqual(timed.durationMs, 1_134_000)
        tracks[9].available = false
        let after = try build()
        XCTAssertEqual(after.result.rows.compactMap(\.slot), order.filter { $0 != 9 })
        XCTAssertEqual(after.unknown, 0)
        XCTAssertFalse(SetSlots.fits(before: order, after: after.result.rows.compactMap(\.slot), pins: [0]))
    }
}
