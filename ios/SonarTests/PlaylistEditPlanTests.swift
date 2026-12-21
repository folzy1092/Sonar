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
}
