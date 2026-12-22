import XCTest
@testable import Sonar

final class PlaybackResumeTests: XCTestCase {
    func testPlayWhileResolvingReusesRequestIncludingAfterPause() {
        var intent = PlaybackLoadIntent.paused
        for _ in 0..<10 {
            XCTAssertEqual(intent.requestPlay(hasItem: false, isLoading: true), .waitForLoad)
            XCTAssertTrue(intent.autoplay)
        }
        intent = .paused
        XCTAssertFalse(intent.autoplay, "завершение запроса уважает последнюю паузу")
    }

    func testRestoredIdleTrackNeedsOneRequestThenWaits() {
        var intent = PlaybackLoadIntent.paused
        XCTAssertEqual(intent.requestPlay(hasItem: false, isLoading: false), .startLoad)
        XCTAssertEqual(intent.requestPlay(hasItem: false, isLoading: true), .waitForLoad)
        XCTAssertTrue(intent.autoplay)
    }

    func testAttachedItemResumesWithoutLookingUpAnotherSource() {
        var intent = PlaybackLoadIntent.paused
        for loading in [false, true] {
            XCTAssertEqual(intent.requestPlay(hasItem: true, isLoading: loading), .playItem)
            XCTAssertTrue(intent.autoplay)
        }
    }
}
