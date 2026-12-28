import AVFoundation
import MediaPlayer
import UIKit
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

#if os(iOS)
extension LockScreenClockTests {
    /// Настоящий экземпляр MediaPlayer, без перехвата аппаратных кнопок и
    /// без активации звуковой сессии или замены общего пульта приложения.
    @MainActor
    func testPublishDeckTransferSeekAndPauseIntoIsolatedCenter() throws {
        let session = MPNowPlayingSession(players: [AVPlayer(), AVPlayer()])
        defer { withExtendedLifetime(session) {} }
        let center = session.nowPlayingInfoCenter
        let a = makeTrack("local:a", "A")
        let b = makeTrack("local:b", "B")
        let image = UIGraphicsImageRenderer(size: CGSize(width: 24, height: 24)).image { context in
            UIColor.red.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 24, height: 24))
        }
        let art = NowPlaying.artwork(image)
        func publish(_ track: Track, at elapsed: Double, playing: Bool = true, seek: Double? = nil) throws {
            let heard: Float = track == a ? 1 : 0.935
            let snapshot = PlaybackPresentationSnapshot(transport: .playing, hasOwner: true, failed: false,
                                                        elapsed: elapsed, heardRate: heard, targetRate: 1)
                .selected(autoplay: playing, seeking: seek != nil, fallback: seek ?? 0)
            NowPlaying.publish(track, duration: 200, position: 0, observation: snapshot, defaultRate: 1,
                               artwork: track == a ? art : nil, to: center)
            let info = try XCTUnwrap(center.nowPlayingInfo)
            XCTAssertEqual(info[MPMediaItemPropertyTitle] as? String, track.title)
            let cursor = try XCTUnwrap(info[MPNowPlayingInfoPropertyElapsedPlaybackTime] as? NSNumber)
            XCTAssertEqual(cursor.doubleValue, seek ?? elapsed, accuracy: 0.001)
            let rate = try XCTUnwrap(info[MPNowPlayingInfoPropertyPlaybackRate] as? NSNumber)
            XCTAssertEqual(rate.floatValue, playing && seek == nil ? heard : 0, accuracy: 0.0001)
            XCTAssertEqual(info[MPNowPlayingInfoPropertyDefaultPlaybackRate] as? NSNumber, 1)
            XCTAssertEqual(info[MPMediaItemPropertyArtwork] != nil, track == a)
        }
        try publish(a, at: 143.7)
        try publish(b, at: 21.03)
        try publish(b, at: 21.03, seek: 86.125)
        try publish(b, at: 86.125, playing: false)
        try publish(b, at: 86.125)
    }
}
#endif
