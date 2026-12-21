import XCTest
@testable import Sonar

final class PlaybackPreloadLeaseTests: XCTestCase {
    func testOldCompletionCannotOccupyDeckOrRetireNewRequest() {
        var lease = PlaybackPreloadLease()
        let old = lease.begin(position: 1, ref: "b")
        lease.invalidate()
        let replacement = lease.begin(position: 1, ref: "c")
        XCTAssertFalse(lease.owns(old))
        lease.finish(old)
        XCTAssertTrue(lease.owns(replacement))
        lease.finish(replacement)
        XCTAssertFalse(lease.isActive)
    }

    func testRetiredRequestStaysInvalidEvenIfSameTrackBecomesNextAgain() {
        var lease = PlaybackPreloadLease()
        let original = lease.begin(position: 1, ref: "b")
        lease.invalidate()
        XCTAssertFalse(lease.owns(original))
        let sameTrack = lease.begin(position: 1, ref: "b")
        XCTAssertTrue(lease.owns(sameTrack))
        XCTAssertFalse(lease.owns(original))
    }

    func testBothPositionAndRefMustSurviveAQueueEdit() {
        var lease = PlaybackPreloadLease()
        let ticket = lease.begin(position: 1, ref: "b")
        lease.invalidateUnless { $0 == 1 && $1 == "b" }
        XCTAssertTrue(lease.owns(ticket))
        lease.invalidateUnless { $0 == 2 && $1 == "b" }
        XCTAssertFalse(lease.owns(ticket))
        let next = lease.begin(position: 1, ref: "c")
        lease.invalidateUnless { $0 == 1 && $1 == "b" }
        XCTAssertFalse(lease.owns(next))
    }

    func testAppendingAtRepeatAllTailFreesSlotBeforeOldWrapRequestReturns() {
        var order = [0, 1]
        let refs = ["a", "b", "c"], pos = 1
        var lease = PlaybackPreloadLease()
        let old = lease.begin(position: 0, ref: "a")
        func nextMatches(_ index: Int, _ ref: String) -> Bool {
            QueueMath.nextPos(pos, length: order.count, repeat: .all, manual: false) == index && refs[order[index]] == ref
        }
        lease.invalidateUnless(nextMatches)
        XCTAssertTrue(lease.owns(old))
        order.append(2)
        lease.invalidateUnless(nextMatches)
        XCTAssertFalse(lease.isActive)
        let replacement = lease.begin(position: 2, ref: "c")
        lease.finish(old)
        XCTAssertTrue(lease.owns(replacement))
    }
}
