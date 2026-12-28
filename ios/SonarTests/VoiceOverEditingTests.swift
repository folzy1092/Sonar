import XCTest
@testable import Sonar

final class VoiceOverEditingTests: XCTestCase {
    func testFocusAfterSingleAndBatchRemovals() {
        let order = [10, 7, 5, 1, 0]
        XCTAssertEqual(VoiceOverEditing.afterRemoval(order, removing: [7], focused: 7), 5)
        XCTAssertEqual(VoiceOverEditing.afterRemoval(order, removing: [0], focused: 0), 1)
        XCTAssertEqual(VoiceOverEditing.afterRemoval(order, removing: [7, 5], focused: nil), 1)
        XCTAssertEqual(VoiceOverEditing.afterRemoval(order, removing: [7, 1, 0], focused: 1), 5)
        XCTAssertEqual(VoiceOverEditing.afterRemoval(order, removing: [7, 0], focused: 10), 10)
        XCTAssertNil(VoiceOverEditing.afterRemoval(order, removing: Set(order), focused: 1))
    }

    func testEditorRemovesOnlyNamedOccurrenceAndKeepsOtherSelection() {
        let twice = makeTrack("sc:1", "Имя")
        var draft = PlaylistDraft([twice, makeTrack("sc:2", "Имя"), twice])
        draft.toggle(0)
        draft.toggle(2)
        XCTAssertEqual(draft.move(2, by: -1), -1)
        XCTAssertEqual(draft.rows.map(\.index), [0, 2, 1])
        draft.remove([2])
        XCTAssertEqual(draft.rows.map(\.index), [0, 1])
        XCTAssertEqual(draft.selected, [0])
        draft.removeSelection()
        XCTAssertEqual(draft.rows.map(\.index), [1])
        XCTAssertTrue(draft.selected.isEmpty)
    }

    func testQueueUsesLiveSlotNotOldPositionAndProtectsHeldDeck() throws {
        let entry = try XCTUnwrap(QueueUpcomingSelection(queue: 8, order: [9, 7, 2, 5, 4], pos: 0, offset: 0))
        let order = [9, 2, 7, 5, 4]
        XCTAssertNil(entry.offset(queue: 9, order: order, pos: 0))
        XCTAssertNil(entry.offset(queue: 8, order: [9, 2, 5, 4], pos: 0))
        let offset = try XCTUnwrap(entry.offset(queue: 8, order: order, pos: 0))
        XCTAssertEqual(offset, 1)
        func updated(_ offset: Int, _ direction: Int, hold: Bool = true) -> [Int]? {
            guard let action = VoiceOverEditing.step(offset: offset, direction: direction, order: order, pos: 0, hold: hold)
            else { return nil }
            return QueueBatchEdit(queue: 8, order: order, pos: 0, hold: hold,
                                  selected: [order[offset + 1]], action: action)?.updated
        }
        XCTAssertNil(updated(0, 1))
        XCTAssertNil(updated(offset, -1))
        XCTAssertEqual(updated(offset, -1, hold: false), [9, 7, 2, 5, 4])
        XCTAssertEqual(updated(offset, 1), [9, 2, 5, 7, 4])
        XCTAssertEqual(updated(2, 1), [9, 2, 7, 4, 5])
        XCTAssertNil(updated(3, 1))
    }

    func testQueueAccessibilityIdentitySurvivesRemovalAndHandoff() throws {
        let before = [0, 4, 1, 3, 2]
        let rows = QueueUpcomingSelection.rows(queue: 9, order: before, pos: 0)
        let moved = try XCTUnwrap(QueueBatchEdit(queue: 9, order: before, pos: 0, hold: true,
                                                selected: [3], action: .first))
        let now = QueueUpcomingSelection.rows(queue: 9, order: moved.updated, pos: 0)
        XCTAssertEqual(now[1].id, rows[2].id)
        XCTAssertEqual(now[1].offset, 1)
        let deleted = try XCTUnwrap(QueueBatchEdit(queue: 9, order: moved.updated, pos: 0, hold: true,
                                                  selected: [3], action: .remove))
        let next = VoiceOverEditing.afterRemoval(deleted.original, removing: deleted.deleted, focused: 3)
        let after = QueueUpcomingSelection.rows(queue: 9, order: deleted.updated, pos: 1)
        XCTAssertEqual(next, after[0].id.trackIndex)
        XCTAssertEqual(after[0].id, rows[1].id)
        XCTAssertNil(rows[0].id.offset(queue: 9, order: deleted.updated, pos: 1))
        XCTAssertNil(rows[2].id.offset(queue: 9, order: deleted.updated, pos: 1))
        XCTAssertNotEqual(QueueUpcomingSelection.rows(queue: 10, order: deleted.updated, pos: 1)[0].id, after[0].id)
        XCTAssertTrue(QueueUpcomingSelection.rows(queue: 9, order: [], pos: 0).isEmpty)
        XCTAssertTrue(QueueUpcomingSelection.rows(queue: 9, order: deleted.updated, pos: 3).isEmpty)
    }

    func testPrecisionAcrossAllBandsAndDisabledPreviewAndLimit() throws {
        for i in Equalizer.frequencies.indices {
            let raised = try XCTUnwrap(VoiceOverEditing.adjust(Equalizer.flat, band: i, step: 1, enabled: true, busy: false))
            XCTAssertEqual(raised[i], 0.1)
            XCTAssertEqual(Equalizer.parse(Equalizer.encode(raised)), raised)
            XCTAssertEqual(VoiceOverEditing.adjust(raised, band: i, step: -1, enabled: true, busy: false), Equalizer.flat)
            XCTAssertEqual(VoiceOverEditing.adjust(raised, band: i, step: 0, enabled: true, busy: false), Equalizer.flat)
            XCTAssertNil(VoiceOverEditing.adjust(raised, band: i, step: 1, enabled: false, busy: false))
            XCTAssertNil(VoiceOverEditing.adjust(raised, band: i, step: 1, enabled: true, busy: true))
            var extreme = raised
            extreme[i] = 12
            XCTAssertNil(VoiceOverEditing.adjust(extreme, band: i, step: 1, enabled: true, busy: false))
            extreme[i] = -12
            XCTAssertNil(VoiceOverEditing.adjust(extreme, band: i, step: -1, enabled: true, busy: false))
        }
    }
}
