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

    func testSeparateRepeatsWithoutMovingStartsBoundariesOrUnknownTail() {
        let repeated = [input[0], input[0], input[1], input[2], input[3], input[3], input[4],
                        SetInput(ref: "tail", bpm: nil, key: nil, loudness: nil)]
        let slots = Array(repeated.indices)
        let order = SetSlots.order(repeated, slots: slots, pins: [3], curve: .flat, rebuild: false)
        // До закрепления обмен задел бы последний стык. После него такой же промежуток свободен.
        XCTAssertEqual(order, [0, 1, 2, 3, 4, 6, 5, 7])
        let result = SetSlots.rank(repeated, slots: order)
        XCTAssertEqual(result.rows.compactMap(\.slot), order)
        XCTAssertEqual(result.rows.map(\.ref), order.map { repeated[$0].ref })
        XCTAssertEqual(result.jumps, 0)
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

    func testDraftIgnoresOldResponseAndRestoresPositionsOnShorterTarget() throws {
        var draft = SetDraft()
        let tracks = input.map { SetTimeTrack(ref: $0.ref, durationMs: 180_000, analysis: nil, rate: 1) }
        func build(_ job: SetDraft.Forecast) throws -> TimedSet {
            try XCTUnwrap(SetBuilderTime.build(tracks, curve: job.curve, length: job.length, settings: .defaults,
                                               crossfadeMs: 6000, order: job.order, preserveOccurrences: true))
        }
        XCTAssertNil(draft.select(nil, curve: .wave, length: .fortyFive))
        let initial = try XCTUnwrap(draft.select(input, curve: .wave, length: .fortyFive))
        draft.accept(try build(initial), for: initial)
        let previous = try XCTUnwrap(draft.result)
        for slot in [0, 4, 8, 12] { draft.toggle(slot) }
        let obsolete = try XCTUnwrap(draft.select(input, curve: .fall, length: .twenty))
        let rejected = try XCTUnwrap(draft.select(input, curve: .rise, length: .twenty))
        XCTAssertNil(draft.result)
        XCTAssertFalse(draft.canRebuild)
        draft.toggle(8)
        XCTAssertEqual(draft.pins, [0, 4, 8, 12])
        XCTAssertEqual(draft.visible, previous)
        draft.accept(try build(obsolete), for: obsolete)
        XCTAssertTrue(draft.calculating)
        draft.accept(try build(rejected), for: rejected)
        XCTAssertEqual(draft.result, previous)
        XCTAssertEqual(draft.length, .fortyFive)
        XCTAssertEqual(draft.curve, .wave)
        XCTAssertTrue(draft.pinsDoNotFit)
        draft.toggle(8)
        draft.toggle(12)
        XCTAssertFalse(draft.pinsDoNotFit)
        let accepted = try XCTUnwrap(draft.select(input, curve: .wave, length: .twenty, rebuild: true))
        draft.accept(try build(accepted), for: accepted)
        let positions = try XCTUnwrap(draft.result).rows.compactMap(\.slot)
        XCTAssertEqual(positions.count, 6)
        XCTAssertTrue(SetSlots.fits(before: slots, after: positions, pins: draft.pins))
        draft.toggle(12)
        XCTAssertEqual(draft.pins, [0, 4])
        let final = try XCTUnwrap(draft.select(input, curve: .rise, length: .fortyFive))
        draft.accept(try build(final), for: final)
        let restored = try XCTUnwrap(draft.result).rows.compactMap(\.slot)
        XCTAssertEqual(restored.sorted(), slots)
        XCTAssertTrue(SetSlots.fits(before: slots, after: restored, pins: draft.pins))
    }
}
