import Foundation
import XCTest
@testable import Sonar

final class PlayerMatteFooterTests: XCTestCase {
    func testSignalFrequencyAndContainerAreIndependentOfQuality() {
        XCTAssertNil(PlayerPlaybackQualityLabel.frequency(.nan))
        XCTAssertNil(PlayerPlaybackQualityLabel.frequency(0))
        XCTAssertEqual(PlayerPlaybackQualityLabel.frequency(44_100), 44_100)
        XCTAssertEqual(PlayerPlaybackQualityLabel.container("M4A"), "MP4")
        XCTAssertNil(PlayerPlaybackQualityLabel.container("m3u8"))
        XCTAssertNil(PlayerPlaybackQualityLabel.container("unknown"))
    }

    func testBlendCueTracksOnlyTheUpcomingPair() {
        func time(_ phase: BlendPhase, from: String = "a", to: String = "b", cue: Double = 175000) -> Double? {
            PlayerBlendCue.time(phase: phase, current: "a", next: "b", from: from, to: to, cueMs: cue,
                                position: 62, duration: 180)
        }
        XCTAssertEqual(time(.planned), 175)
        XCTAssertEqual(time(.prerolling, cue: 170000), 170)
        XCTAssertNil(time(.planned, from: "old"))
        XCTAssertNil(time(.planned, to: "moved"))
        XCTAssertNil(time(.planned, cue: 62000))
        XCTAssertNil(time(.planned, cue: 180000))
        XCTAssertNil(time(.planned, cue: .nan))
        for phase in [BlendPhase.idle, .running, .promoting, .fallback] { XCTAssertNil(time(phase)) }
    }

    func testCompactNormalWidthKeepsQueueBetweenTimeLabels() {
        let arrange = PlayerFooterGeometry.arrange(width: 320 - 2 * 24, leading: 25, trailing: 32)
        XCTAssertEqual(arrange, .init(inline: true, queueWidth: 192))
    }

    func testAsymmetricTimesReserveTheLargerWidthOnBothSides() {
        XCTAssertEqual(PlayerFooterGeometry.idealWidth(leading: 20, trailing: 50), 304)
        XCTAssertFalse(PlayerFooterGeometry.arrange(width: 303, leading: 20, trailing: 50).inline)
        XCTAssertTrue(PlayerFooterGeometry.arrange(width: 304, leading: 50, trailing: 20).inline)
    }

    func testLargeTypeAndNarrowWidthStackWithoutWideningTimingRow() {
        let accessible = PlayerFooterGeometry.arrange(width: 320 - 2 * 24, leading: 73, trailing: 76)
        XCTAssertEqual(accessible, .init(inline: false, queueWidth: 272))
        let narrow = PlayerFooterGeometry.arrange(width: 160, leading: 41, trailing: 39)
        XCTAssertEqual(narrow, .init(inline: false, queueWidth: 160))
    }

    func testQueueUsesSpareSpaceWithoutMovingOrTouchingTimes() {
        let gap = PlayerFooterGeometry.columnGap
        for width in [CGFloat(272), 320, 345, 393, 600] {
            for leading in [CGFloat(20), 32, 60] {
                for trailing in [CGFloat(20), 32, 70] {
                    let result = PlayerFooterGeometry.arrange(width: width, leading: leading, trailing: trailing)
                    XCTAssertLessThanOrEqual(result.queueWidth, width)
                    XCTAssertLessThanOrEqual(result.queueWidth, 280)
                    if result.inline {
                        XCTAssertEqual(result.queueWidth, min(280, width - 2 * max(leading, trailing) - 2 * gap))
                        XCTAssertGreaterThanOrEqual((width - result.queueWidth) / 2, max(leading, trailing) + gap)
                    }
                }
            }
        }
        XCTAssertEqual(PlayerFooterGeometry.arrange(width: 345, leading: 25, trailing: 32).queueWidth, 265)
        XCTAssertEqual(PlayerFooterGeometry.arrange(width: 600, leading: 25, trailing: 32).queueWidth, 280)
    }

    func testTimingButtonDoesNotClaimTheOverflowingSliderTouchArea() {
        let defaultTrack = CGFloat(4)
        let sliderTouch = CGFloat(24)
        XCTAssertGreaterThanOrEqual(PlayerFooterGeometry.nextRowTopGap, (sliderTouch - defaultTrack) / 2)
    }

    func testLyricsSpaceTracksActuallyMeasuredFooterHeight() {
        XCTAssertEqual(PlayerFooterGeometry.bottomGrowth(height: 16, baseHeight: 16, baseGap: 7, hasNext: false), 0)
        XCTAssertEqual(PlayerFooterGeometry.bottomGrowth(height: 44, baseHeight: 16, baseGap: 7, hasNext: true), 32)
        XCTAssertEqual(PlayerFooterGeometry.bottomGrowth(height: 80, baseHeight: 16, baseGap: 7, hasNext: true), 68)
    }

    func testNextPreviewFollowsNaturalQueueWithoutInventingATrack() {
        let next = PlayerNextFooterSelection.position
        XCTAssertEqual(next(0, 3, .off, false), 1)
        XCTAssertEqual(next(2, 3, .all, false), 0)
        XCTAssertNil(next(2, 3, .off, false))
        XCTAssertNil(next(0, 3, .one, false))
        XCTAssertNil(next(0, 3, .off, true))
        XCTAssertNil(next(0, 1, .all, false))
        XCTAssertNil(next(0, 0, .off, false))
    }

    func testPlaybackQualityIgnoresTransportAndUnknownBitrate() {
        for unknown in [nil, "", "HLS", "HLS · SoundCloud", "Офлайн", "     "] as [String?] {
            XCTAssertNil(PlayerPlaybackQualityLabel.display(unknown))
        }
        XCTAssertEqual(PlayerPlaybackQualityLabel.display("AAC 256 · SoundCloud"), "AAC 256")
        XCTAssertEqual(PlayerPlaybackQualityLabel.display("MP3 0"), "MP3")
        XCTAssertEqual(PlayerPlaybackQualityLabel.display("FLAC"), "FLAC")
        XCTAssertEqual(PlayerPlaybackQualityLabel.display(" opus 160 "), "OPUS 160")
    }
}
