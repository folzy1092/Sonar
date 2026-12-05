import AVFoundation
import MediaPlayer
import XCTest
@testable import Sonar

final class LockScreenClockTests: XCTestCase {
    func testPlayingRunsAtRate() {
        let s = LockScreenClock.state(status: .playing, failed: false, rate: 1.25)
        XCTAssertEqual(s, .init(rate: 1.25, playbackState: .playing))
    }

    func testWaitingKeepsClockStill() {
        let s = LockScreenClock.state(status: .waitingToPlayAtSpecifiedRate, failed: false, rate: 1)
        XCTAssertEqual(s.rate, 0, "трек грузится — полоса не бежит")
        XCTAssertEqual(s.playbackState, .playing, "кнопка как в плеере")
    }

    func testFailedIsPaused() {
        let s = LockScreenClock.state(status: .waitingToPlayAtSpecifiedRate, failed: true, rate: 1)
        XCTAssertEqual(s, .init(rate: 0, playbackState: .paused))
    }

    func testPaused() {
        XCTAssertEqual(LockScreenClock.state(status: .paused, failed: false, rate: 1), .init(rate: 0, playbackState: .paused))
    }
}
