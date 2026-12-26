import XCTest
@testable import Sonar

final class PlaybackRenderAccessTests: XCTestCase {
    typealias Facts = PlaybackRenderAccess.Facts
    private func facts(account: String? = "A", dev: Bool = true, room: Bool = false,
                       remote: Bool = false, allowed: Bool = true) -> Facts {
        .init(accountID: account, verifiedDev: dev, inRoom: room, remoteActive: remote, buildAllowed: allowed)
    }

    func testAsyncAdmissionRequiresExactVerifiedAccountAndCurrentEnvironment() {
        let before = facts()
        XCTAssertTrue(before.permits(account: "A"))
        // These are independently sampled AFTER a suspended prepare.
        for changed in [facts(account: nil), facts(account: "B"), facts(dev: false),
                        facts(room: true), facts(remote: true), facts(allowed: false)] {
            XCTAssertFalse(changed.permits(account: "A"))
        }
        XCTAssertFalse(facts(account: "").permits())
        XCTAssertTrue(facts().permits(account: "A"))
    }

    func testRemoteActivationRevokesUnresolvedLocalIntentAndPreservesRoomPending() {
        let pause = PlaybackRenderAccess.pausesOnRemoteActivation
        XCTAssertTrue(pause(false, true, false, false))
        XCTAssertTrue(pause(false, false, true, false))
        XCTAssertTrue(pause(true, false, false, false))
        XCTAssertFalse(pause(false, false, false, false))
        XCTAssertFalse(pause(false, true, false, true))
        XCTAssertTrue(pause(true, false, false, true)) // existing room pause contract
        XCTAssertTrue(PlaybackRenderAccess.blocksLocalStart(remoteActive: true, inRoom: false))
        XCTAssertFalse(PlaybackRenderAccess.blocksLocalStart(remoteActive: true, inRoom: true))
    }
}
