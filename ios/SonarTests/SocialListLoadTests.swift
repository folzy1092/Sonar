import XCTest
@testable import Sonar

final class SocialListLoadTests: XCTestCase {
    func testConnectedSocketDoesNotReplaceMissingInitialSnapshot() {
        var list = SocialListLoad()
        XCTAssertTrue(list.needsPoll(connected: true))
        let first = list.begin()
        list.finish(first, success: false)
        XCTAssertTrue(list.failed)
        XCTAssertFalse(list.loaded)
        XCTAssertTrue(list.needsPoll(connected: true))
        let retry = list.begin()
        list.finish(retry, success: true)
        XCTAssertFalse(list.failed)
        XCTAssertTrue(list.loaded)
        XCTAssertFalse(list.needsPoll(connected: true))
        XCTAssertTrue(list.needsPoll(connected: false))
    }

    func testRefreshFailureKeepsTheLastGoodSnapshot() {
        var list = SocialListLoad()
        let first = list.begin()
        list.finish(first, success: true)
        let refresh = list.begin()
        list.finish(refresh, success: false)
        XCTAssertTrue(list.loaded)
        XCTAssertFalse(list.failed)
    }

    func testFirstSuccessIsNotStarvedByAnotherRead() {
        var list = SocialListLoad()
        let first = list.begin()
        let second = list.begin()
        XCTAssertTrue(list.finish(first, success: true))
        XCTAssertTrue(list.loaded)
        list.finish(second, success: false)
        XCTAssertTrue(list.loaded)
        XCTAssertFalse(list.failed)
    }

    func testOverlappingReadsAndAccountChangeDiscardOldCompletion() {
        var list = SocialListLoad()
        let slow = list.begin()
        let fresh = list.begin()
        list.finish(fresh, success: true)
        XCTAssertFalse(list.finish(slow, success: false))
        XCTAssertTrue(list.loaded)
        let oldAccount = list.begin()
        list.reset()
        XCTAssertFalse(list.finish(oldAccount, success: true))
        XCTAssertFalse(list.loaded)
        XCTAssertFalse(list.failed)
    }
}
