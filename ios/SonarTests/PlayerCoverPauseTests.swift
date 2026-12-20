import XCTest
@testable import Sonar

final class PlayerCoverPauseTests: XCTestCase {
    private let key = CoverPlaybackPress.Key(ref: "sc:1", generation: 1)
    private let now = ContinuousClock.now

    func testTouchUpCommitsOnlyOnceWithoutATimer() {
        var press = CoverPlaybackPress(key: key, x: 10, y: 30, timestamp: 2)
        XCTAssertEqual(press.sample(x: 11, y: 31, timestamp: 2.09, key: key, ended: false), .waiting)
        XCTAssertEqual(press.sample(x: 11, y: 31, timestamp: 2.1, key: key, ended: true), .tap(key))
        XCTAssertEqual(press.sample(x: 11, y: 31, timestamp: 2.11, key: key, ended: true), .reject)
    }

    func testMovedTouchCannotTurnIntoATapAfterReturning() {
        for (x, y) in [(9.0, 0.0), (0.0, 9.0), (6.0, 6.0)] {
            var press = CoverPlaybackPress(key: key, x: 0, y: 0, timestamp: 2)
            XCTAssertEqual(press.sample(x: x, y: y, timestamp: 2.05, key: key, ended: false), .reject)
            XCTAssertEqual(press.sample(x: 0, y: 0, timestamp: 2.1, key: key, ended: true), .reject)
        }
    }

    func testHoldCancelAndOldGenerationCannotCommit() {
        var hold = CoverPlaybackPress(key: key, x: 0, y: 0, timestamp: 2)
        XCTAssertEqual(hold.sample(x: 0, y: 0, timestamp: 2.5, key: key, ended: true), .reject)
        var cancelled = CoverPlaybackPress(key: key, x: 0, y: 0, timestamp: 2)
        cancelled.cancel()
        XCTAssertEqual(cancelled.sample(x: 0, y: 0, timestamp: 2.1, key: key, ended: true), .reject)
        for current in [nil, .init(ref: key.ref, generation: 2), .init(ref: "sc:2", generation: 1)] as [CoverPlaybackPress.Key?] {
            var old = CoverPlaybackPress(key: key, x: 0, y: 0, timestamp: 2)
            XCTAssertEqual(old.sample(x: 0, y: 0, timestamp: 2.1, key: current, ended: true), .reject)
        }
    }

    func testDefaultReleaseTogglesImmediatelyAndDoesNotScheduleAnything() {
        var sequence = CoverTapSequence()
        sequence.begin(at: now)
        XCTAssertEqual(sequence.release(at: now, double: false, triple: false), .perform(.toggle))
        XCTAssertNil(sequence.deadline)
        XCTAssertEqual(sequence.release(at: now, double: false, triple: false), .none)
    }

    func testExplicitGesturesResolveOneCommandWithoutTransientToggle() {
        var two = CoverTapSequence()
        two.begin(at: now)
        let deadline = now.advanced(by: CoverTapSequence.window)
        XCTAssertEqual(two.release(at: now, double: true, triple: false), .wait(deadline))
        two.begin(at: now.advanced(by: .milliseconds(100)))
        XCTAssertEqual(two.release(at: now.advanced(by: .milliseconds(200)), double: true, triple: false), .perform(.double))
        XCTAssertEqual(two.expire(at: deadline, double: true, triple: false), .none)

        var three = CoverTapSequence()
        for i in 0..<3 {
            let time = now.advanced(by: .milliseconds(i * 100))
            three.begin(at: time)
            XCTAssertEqual(three.release(at: time, double: true, triple: true), i < 2 ? .wait(deadline) : .perform(.triple))
        }
    }

    func testAStartedDragOrHoldCannotFallThroughToAPendingSingleTap() {
        var sequence = CoverTapSequence()
        sequence.begin(at: now)
        let deadline = now.advanced(by: CoverTapSequence.window)
        XCTAssertEqual(sequence.release(at: now, double: true, triple: true), .wait(deadline))
        sequence.begin(at: now.advanced(by: .milliseconds(300)))
        XCTAssertEqual(sequence.expire(at: deadline, double: true, triple: true), .none, "палец еще на обложке")
        sequence.cancel()
        XCTAssertEqual(sequence.expire(at: deadline, double: true, triple: true), .none)
        XCTAssertEqual(sequence.release(at: deadline, double: true, triple: true), .none)
    }

    func testConfiguredSingleCanExpireAndStaleDeadlineDoesNotRunTwice() {
        var sequence = CoverTapSequence()
        sequence.begin(at: now)
        let deadline = now.advanced(by: CoverTapSequence.window)
        XCTAssertEqual(sequence.release(at: now, double: false, triple: true), .wait(deadline))
        XCTAssertEqual(sequence.expire(at: deadline, double: false, triple: true), .perform(.toggle))
        sequence.begin(at: deadline)
        XCTAssertEqual(sequence.release(at: deadline, double: false, triple: true), .wait(deadline.advanced(by: CoverTapSequence.window)))
        XCTAssertEqual(sequence.expire(at: deadline, double: false, triple: true), .none)
    }
}
