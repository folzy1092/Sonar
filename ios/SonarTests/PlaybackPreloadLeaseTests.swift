import XCTest
@testable import Sonar

final class PlaybackPreloadLeaseTests: XCTestCase {
    func testOldCompletionCannotOccupyDeckOrRetireNewRequest() {
        var lease = PlaybackPreloadLease()
        let old = lease.begin()
        lease.invalidate()
        let replacement = lease.begin()
        XCTAssertFalse(lease.owns(old))
        lease.finish(old)
        XCTAssertTrue(lease.owns(replacement))
        lease.finish(replacement)
        XCTAssertFalse(lease.isActive)
    }

    func testRetiredRequestStaysInvalidEvenIfSameTrackBecomesNextAgain() {
        var lease = PlaybackPreloadLease()
        let original = lease.begin()
        lease.invalidate()
        XCTAssertFalse(lease.owns(original))
        let sameTrack = lease.begin()
        XCTAssertTrue(lease.owns(sameTrack))
        XCTAssertFalse(lease.owns(original))
    }
}
