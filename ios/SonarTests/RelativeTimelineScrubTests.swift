import XCTest
@testable import Sonar

final class RelativeTimelineScrubTests: XCTestCase {
    private let key = RelativeTimelineScrub.Key(ref: "song", generation: 1)

    private func start(at x: Double, position: Double = 60) throws -> RelativeTimelineScrub {
        try XCTUnwrap(.init(playback: .init(key: key, position: position, duration: 120),
                            width: 240, x: x, y: 10, timestamp: 100))
    }

    func testStartingLeftOfThumbDoesNotJumpAndUsesSignedTranslation() throws {
        var scrub = try start(at: 20)
        XCTAssertEqual(scrub.sample(x: 20, y: 10, timestamp: 100, key: key, ended: false), .none)
        XCTAssertEqual(scrub.sample(x: 40, y: 10, timestamp: 100.1, key: key, ended: false), .preview(70))
        XCTAssertEqual(scrub.sample(x: 50, y: 10, timestamp: 100.2, key: key, ended: true), .commit(75))
        XCTAssertEqual(scrub.sample(x: 80, y: 10, timestamp: 100.3, key: key, ended: true), .none)
    }

    func testStartingRightOfThumbAndDraggingLeftUsesSameOrigin() throws {
        var scrub = try start(at: 200)
        XCTAssertEqual(scrub.sample(x: 180, y: 12, timestamp: 100.1, key: key, ended: false), .preview(50))
        XCTAssertEqual(scrub.sample(x: 170, y: 12, timestamp: 100.2, key: key, ended: true), .commit(45))
    }

    func testFineScrubUsesOnlyNewMovementAndCommitsOnce() throws {
        var scrub = try start(at: 20)
        XCTAssertEqual(scrub.sample(x: 40, y: 10, timestamp: 100.1, key: key, ended: false), .preview(70))
        XCTAssertEqual(scrub.sample(x: 40, y: -22, timestamp: 100.2, key: key, ended: false), .preview(70))
        XCTAssertEqual(scrub.sample(x: 80, y: -22, timestamp: 100.3, key: key, ended: false), .preview(75))
        XCTAssertEqual(scrub.sample(x: 60, y: 86, timestamp: 100.4, key: key, ended: false), .preview(74))
        XCTAssertEqual(scrub.sample(x: 60, y: 10, timestamp: 100.5, key: key, ended: true), .commit(74))
        XCTAssertEqual(scrub.sample(x: 90, y: 10, timestamp: 100.6, key: key, ended: true), .none)
    }

    func testClampDoesNotMoveOrigin() throws {
        var scrub = try start(at: 80, position: 5)
        XCTAssertEqual(scrub.sample(x: 0, y: 10, timestamp: 100.1, key: key, ended: false), .preview(0))
        XCTAssertEqual(scrub.sample(x: 100, y: 10, timestamp: 100.2, key: key, ended: false), .preview(15))
        XCTAssertEqual(scrub.sample(x: 1000, y: 10, timestamp: 100.3, key: key, ended: true), .commit(120))
    }

    func testTapSeeksToItsAbsoluteLocationExactlyOnce() throws {
        var scrub = try start(at: 180)
        XCTAssertEqual(scrub.sample(x: 180, y: 10, timestamp: 100.1, key: key, ended: true), .commit(90))
        XCTAssertEqual(scrub.sample(x: 180, y: 10, timestamp: 100.2, key: key, ended: true), .none)
    }

    func testMotionlessHoldIsNotATap() throws {
        var scrub = try start(at: 180)
        XCTAssertEqual(scrub.sample(x: 180, y: 10, timestamp: 100.5, key: key, ended: true), .reject)
    }

    func testVerticalGestureNeverSeeksEvenIfLaterMovedAcrossTheBar() throws {
        var scrub = try start(at: 180)
        XCTAssertEqual(scrub.sample(x: 182, y: 25, timestamp: 100.1, key: key, ended: false), .reject)
        XCTAssertEqual(scrub.sample(x: 240, y: 10, timestamp: 100.2, key: key, ended: true), .none)
    }

    func testCancelDiscardsPreviewAndRelease() throws {
        var scrub = try start(at: 180)
        XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.1, key: key, ended: false), .preview(50))
        XCTAssertEqual(scrub.cancel(), .reject)
        XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.2, key: key, ended: true), .none)
    }

    func testReleaseCannotSeekNextTrackOrANewGenerationOfTheSameRef() throws {
        for next: RelativeTimelineScrub.Key? in [.init(ref: "next", generation: 2), .init(ref: "song", generation: 2), nil] {
            var scrub = try start(at: 180)
            XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.1, key: key, ended: false), .preview(50))
            XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.2, key: next, ended: true), .reject)
        }
    }

    func testOldReleaseCannotSeekSameRemoteTrackAfterReconnecting() throws {
        let old = RelativeTimelineScrub.Key(ref: "song", generation: 1, connectionEpoch: 5)
        let reconnected = RelativeTimelineScrub.Key(ref: "song", generation: 1, connectionEpoch: 7)
        var scrub = try XCTUnwrap(RelativeTimelineScrub(
            playback: .init(key: old, position: 60, duration: 120),
            width: 240, x: 180, y: 10, timestamp: 100
        ))
        XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.1, key: old, ended: false), .preview(50))
        XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.2, key: reconnected, ended: true), .reject)
        XCTAssertEqual(scrub.sample(x: 160, y: 10, timestamp: 100.3, key: old, ended: true), .none)
    }

    func testUnusableDurationOrWidthCannotStart() {
        let playback = RelativeTimelineScrub.Playback(key: key, position: 0, duration: 120)
        XCTAssertNil(RelativeTimelineScrub(playback: playback, width: 0, x: 0, y: 0, timestamp: 0))
        XCTAssertNil(RelativeTimelineScrub(playback: .init(key: key, position: 0, duration: .nan),
                                          width: 100, x: 0, y: 0, timestamp: 0))
    }
}
