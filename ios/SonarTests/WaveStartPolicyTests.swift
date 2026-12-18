import XCTest
@testable import Sonar

// Старт Sonar Mix: что делать, когда подбор оборван отменой (зеркало cancelOutcome в Android WaveDriverTest.kt).
// Баг: нажал Mix, пока грузится, поменял язык / жанр / стиль — MyWave бросил устаревшую порцию, и Mix тихо погас.
final class WaveStartPolicyTests: XCTestCase {
    func testLiveTaskWithRestartsLeftRestarts() {
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: WaveStartPolicy.maxRestarts), .restart)
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: 1), .restart)
    }

    func testLiveTaskWithoutRestartsLeftFails() {
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: 0), .failed)
    }

    func testCancelledTaskIsSilentAtAnyBudget() {
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: true, restartsLeft: WaveStartPolicy.maxRestarts), .silent)
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: true, restartsLeft: 0), .silent)
    }

    func testAccountChangeIsSilentNotRestart() {
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: WaveStartPolicy.maxRestarts, accountChanged: true), .silent)
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: 0, accountChanged: true), .silent)
        XCTAssertEqual(WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: 1, accountChanged: false), .restart)
    }

    func testRestartLimitIsThree() {
        XCTAssertEqual(WaveStartPolicy.maxRestarts, 3)
        var left = WaveStartPolicy.maxRestarts
        var restarts = 0
        while WaveStartPolicy.cancelOutcome(taskCancelled: false, restartsLeft: left) == .restart {
            left -= 1
            restarts += 1
        }
        XCTAssertEqual(restarts, 3)
    }
}
