import XCTest
@testable import Sonar

final class PlaylistEditPlanTests: XCTestCase {
    private func resolved(_ base: [String], _ draft: [String], _ live: [String]) -> [String] {
        PlaylistEditPlan.merge(base: base, draft: draft, current: live)?.indexes.map { live[$0] } ?? live
    }

    func testDoneWithoutEditsDoesNotWriteAfterIncomingTrack() {
        XCTAssertNil(PlaylistEditPlan.merge(base: ["A", "B"], draft: ["A", "B"], current: ["A", "C", "B"]))
    }

    func testRemovalKeepsAdditionsAndOtherDevicesOrder() {
        XCTAssertEqual(resolved(["A", "B", "C"], ["A", "C"], ["C", "B", "D", "A"]), ["C", "D", "A"])
    }

    func testRemoteRemovalIsNotResurrected() {
        XCTAssertEqual(resolved(["A", "B", "C"], ["C", "B", "A"], ["A", "D", "C"]), ["C", "D", "A"])
    }

    func testReorderOnlyTouchesSurvivingSlots() {
        XCTAssertEqual(resolved(["A", "B", "C"], ["B", "C", "A"], ["X", "C", "Y", "A", "B", "Z"]), ["X", "B", "Y", "C", "A", "Z"])
    }

    func testDistinctOccurrenceAndMetadataPositionsSurvive() {
        let plan = PlaylistEditPlan.merge(base: ["A", "B", "C"], draft: ["C", "B", "A"], current: ["B", "A", "C", "B"])
        XCTAssertEqual(plan?.indexes, [2, 0, 1, 3]) // the new B keeps its current row, not metadata from the draft
        XCTAssertEqual(plan?.removedRefs, [])
        XCTAssertEqual(resolved(["A", "B", "B"], ["B", "B"], ["A", "B", "B"]), ["B", "B"])
    }

    func testRemovalDoesNotRemoveNewOccurrenceOfSameRef() {
        let plan = PlaylistEditPlan.merge(base: ["A", "B"], draft: ["B"], current: ["A", "B", "A"])
        XCTAssertEqual(plan?.indexes, [1, 2])
        XCTAssertEqual(plan?.removedCount, 1)
        XCTAssertEqual(plan?.removedRefs, []) // still liked: date and ref membership remain
    }

    func testDeleteAllLeavesOnlyArrivalsAndCountsOnlyActualRemovedRefs() {
        let plan = PlaylistEditPlan.merge(base: ["A", "B"], draft: [], current: ["B", "C"])
        XCTAssertEqual(plan?.indexes, [1]); XCTAssertEqual(plan?.removedRefs, ["B"]); XCTAssertEqual(plan?.removedCount, 1)
    }

    func testServerAlreadyAppliedUserChange() {
        XCTAssertNil(PlaylistEditPlan.merge(base: ["A", "B"], draft: ["B"], current: ["X", "B"]))
    }

    func testSelectRemoveAndMoveRepeatByOriginalPosition() throws {
        let a = makeTrack("sc:1", "A", title: "Один")
        let again = makeTrack(a.ref, "A", title: "Два")
        let base = [a, makeTrack("sc:2", "X"), again, makeTrack("sc:3", "Y")]
        var draft = PlaylistDraft(base)
        draft.toggle(0)
        XCTAssertEqual(draft.chosen, [a])
        draft.removeSelection()
        let removal = try XCTUnwrap(draft.merge(current: base))
        XCTAssertEqual(removal.indexes, [1, 2, 3])
        XCTAssertEqual(removal.removedIndices, [0])
        XCTAssertTrue(removal.removedRefs.isEmpty)
        XCTAssertEqual(draft.move(2, by: -5), -1)
        XCTAssertEqual(draft.merge(current: base)?.indexes, [2, 1, 3])
        draft.toggleAll()
        XCTAssertEqual(draft.selected, [1, 2, 3])
        XCTAssertEqual(draft.chosen, [again, base[1], base[3]])
        draft.toggleAll()
        XCTAssertTrue(draft.selected.isEmpty)
        draft = PlaylistDraft(base)
        XCTAssertEqual(draft.move(2, by: -2), -2)
        XCTAssertEqual(draft.move(0, by: 1), 1)
        XCTAssertEqual(draft.merge(current: base)?.indexes, [2, 1, 0, 3])
    }

    func testConcurrentReorderAndMetadataChangesKeepTheRightCard() throws {
        let a = makeTrack("sc:1", "A", title: "Один")
        let again = makeTrack(a.ref, "A", title: "Два")
        let b = makeTrack("sc:2", "B")
        let fresh = makeTrack("sc:3", "C")
        var draft = PlaylistDraft([a, b, again])
        draft.toggle(0)
        draft.removeSelection()
        var updated = again
        updated.plays = 42
        let current = [fresh, updated, b, a]
        let plan = try XCTUnwrap(draft.merge(current: current))
        XCTAssertEqual(plan.removedIndices, [3])
        XCTAssertEqual(plan.indexes.map { current[$0] }, [fresh, updated, b])
        XCTAssertNil(draft.merge(current: [fresh, again, b]))
    }

    func testAdjacentTwinsAndAlreadyRemovedRow() {
        let a = makeTrack("sc:1", "A")
        let b = makeTrack("sc:2", "B")
        var draft = PlaylistDraft([a, a, a, b])
        draft.toggle(0)
        draft.toggle(2)
        draft.removeSelection()
        XCTAssertEqual(draft.merge(current: [a, a, a, b])?.removedIndices, [0, 2])
        XCTAssertNil(draft.merge(current: [a, b]))
        XCTAssertEqual(draft.merge(current: [a, a, b])?.removedCount, 1)
        XCTAssertNil(PlaylistEditPlan.merge(base: [a, b], order: [1, 1], current: [a, b]))
        XCTAssertNil(PlaylistEditPlan.merge(base: [a, b], order: [3], current: [a, b]))
    }
}
