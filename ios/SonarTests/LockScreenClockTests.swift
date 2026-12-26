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


    func testNeutralBackendSnapshotDoesNotAdvanceUnknownOrFailedClock() {
        for transport in [PlaybackPresentationSnapshot.Transport.unknown, .paused, .buffering] {
            let observation = PlaybackPresentationSnapshot(transport: transport, hasOwner: true,
                failed: false, elapsed: 12, heardRate: 1.083, targetRate: 1)
            XCTAssertEqual(LockScreenClock.state(observation: observation).rate, 0)
            XCTAssertEqual(observation.displayPosition(fallback: 2), 12)
        }
        let stale = PlaybackPresentationSnapshot(transport: .playing, hasOwner: false, failed: false,
            elapsed: 30, heardRate: 1, targetRate: 1)
        XCTAssertEqual(LockScreenClock.state(observation: stale), .init(rate: 0, playbackState: .paused))
    }

    func testNeutralRunningClockUsesMeasuredRateNotGoal() {
        let observation = PlaybackPresentationSnapshot(transport: .playing, hasOwner: true,
            failed: false, elapsed: 12, heardRate: 0.935, targetRate: 1)
        XCTAssertEqual(LockScreenClock.state(observation: observation).rate, Double(Float(0.935)))
        XCTAssertEqual(observation.targetRate, 1)
        let bad = PlaybackPresentationSnapshot(transport: .playing, hasOwner: true,
            failed: false, elapsed: .nan, heardRate: 1, targetRate: 1)
        XCTAssertEqual(LockScreenClock.state(observation: bad).rate, 0)
        XCTAssertEqual(bad.displayPosition(fallback: 7), 7)
    }
}
