import XCTest
@testable import Sonar

final class PlaybackRenderAccessTests: XCTestCase {
    typealias Facts = PlaybackRenderAccess.Facts
    private func facts(account: String? = "A", dev: Bool = true, room: Bool = false,
                       remote: Bool = false, allowed: Bool = true) -> Facts {
        .init(accountID: account, verifiedDev: dev, inRoom: room, remoteActive: remote, buildAllowed: allowed)
    }

    func testLocalPairStaysBoundToOccurrencesWhilePreparing() throws {
        // Вхождения 1 и 2 — один и тот же трек. Смена B на его дубль, удаление B,
        // замена всей очереди и выключение перекрытия должны вернуть A обычному транспорту.
        func pair(_ order: [Int], position: Int = 0, queue: Int = 5, overlap: Double = 3,
                  recap: Bool = false, timer: Bool = false, mode: RepeatMode = .off) -> PlaybackRenderAccess.LocalPair? {
            .init(queue: queue, order: order, position: position, trackCount: 4,
                  naturalNext: QueueMath.nextPos(position, length: order.count, repeat: mode, manual: false),
                  overlap: overlap, recap: recap, sleepAtEnd: timer)
        }
        let before = try XCTUnwrap(pair([0, 1, 2, 3]))
        XCTAssertEqual(pair([0, 1, 3, 2]), before)
        XCTAssertEqual(pair([3, 0, 1, 2], position: 1), before)
        XCTAssertNotEqual(pair([0, 2, 1, 3]), before)
        XCTAssertNotEqual(pair([0, 1, 2, 3], queue: 6), before)
        XCTAssertNotNil(pair([1, 2]))
        XCTAssertNil(pair([0]))
        XCTAssertNil(pair([0, 0]))
        XCTAssertNil(pair([0, 4]))
        XCTAssertNil(pair([0, 1], mode: .one))
        XCTAssertNil(pair([0, 1], position: 1, mode: .all))
        XCTAssertNil(pair([0, 1], overlap: 0))
        XCTAssertNil(pair([0, 1], overlap: .infinity))
        XCTAssertNil(pair([0, 1], recap: true))
        XCTAssertNil(pair([0, 1], timer: true))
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
