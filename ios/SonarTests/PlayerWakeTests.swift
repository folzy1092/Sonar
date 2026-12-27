import SwiftUI
import XCTest
@testable import Sonar

final class PlayerWakeTests: XCTestCase {
    private let start = Date(timeIntervalSinceReferenceDate: 120_000)

    func testNoFutureTicksInBackgroundAndRebaseOnWake() {
        for interval in [0.5, 1.0, 60.0] {
            let stopped = ScreenTicks(active: false, interval: interval)
            XCTAssertEqual(Array(stopped.entries(from: start, mode: .normal)), [start])
            XCTAssertEqual(Array(stopped.entries(from: start, mode: .lowFrequency)), [start])
            let running = ScreenTicks(active: true, interval: interval)
            let horizon = start.addingTimeInterval(1800)
            XCTAssertEqual(running.entries(from: start, mode: .normal).prefix { $0 < horizon }.count, Int(1800 / interval))
            let resumed = running.entries(from: horizon, mode: .normal)
            XCTAssertEqual(Array(resumed.prefix(2)), [horizon, horizon.addingTimeInterval(interval)])
        }
        let unaligned = ScreenTicks(active: true, interval: 60)
        XCTAssertEqual(Array(unaligned.entries(from: start.addingTimeInterval(58), mode: .normal).prefix(2)),
                       [start, start.addingTimeInterval(60)])
    }

    func testHalfHourDeadlineNoPollingBeforeFade() throws {
        let timer = SleepTimer(.minutes(30), now: start)
        var clock = start
        var wakes = 0
        while !timer.isDue(now: clock) && wakes < 4000 {
            let delay = try XCTUnwrap(PlayerFadeSchedule.delay(changing: false, sleep: timer, now: clock,
                                                               position: 50, duration: 90))
            if wakes == 0 { XCTAssertEqual(delay, 1770) }
            else { XCTAssertEqual(delay, 0.05) }
            clock = clock.addingTimeInterval(delay)
            wakes += 1
        }
        XCTAssertTrue((601...602).contains(wakes))
        XCTAssertTrue(timer.isDue(now: clock))
        XCTAssertLessThan(clock.timeIntervalSince(start), 1800.051)
        XCTAssertEqual(timer.factor(now: clock, position: 50, duration: 90), 0)
        XCTAssertEqual(PlayerFadeSchedule.delay(changing: true, sleep: timer, now: start,
                                                 position: 50, duration: 90), 0.05)
        XCTAssertEqual(PlayerFadeSchedule.delay(changing: false, sleep: timer, now: clock,
                                                 position: 50, duration: 90), 0.05)
        XCTAssertNil(PlayerFadeSchedule.delay(changing: false, sleep: nil, now: start, position: 0, duration: 0))
    }

    func testTrackEndUsesDeckTicksAndReevaluatesAfterSeek() {
        let timer = SleepTimer(.endOfTrack)
        func delay(_ position: Double, _ duration: Double) -> Double? {
            PlayerFadeSchedule.delay(changing: false, sleep: timer, now: start, position: position, duration: duration)
        }
        XCTAssertNil(delay(0, 0))
        XCTAssertNil(delay(0, 1800))
        XCTAssertEqual(delay(1798, 1800), 0.05)
        XCTAssertNil(delay(90, 1800))
        for duration in [9.0, 180.0, 1800.0] {
            for rate in [0.5, 1.0, 2.0] {
                for tick in [0.25, 0.10] {
                    var armed = false
                    for pos in stride(from: 0, to: duration, by: tick * rate) {
                        if timer.factor(now: start, position: pos, duration: duration) < 1 {
                            XCTAssertTrue(armed, "duration \(duration), rate \(rate), tick \(tick)")
                        }
                        armed = delay(pos, duration) != nil
                    }
                }
            }
        }
    }

    @MainActor
    func testSuspendedLyricsResumeFromNewDeckTime() {
        let clock = SmoothClock()
        clock.sync(position: 30, playing: true, rate: 1.25, at: start)
        clock.suspend()
        let active = start.addingTimeInterval(1800)
        XCTAssertEqual(clock.time(at: active), 30)
        clock.sync(position: 4, playing: true, rate: 0.5, at: active)
        XCTAssertEqual(clock.time(at: active.addingTimeInterval(2)), 5)
    }
}
