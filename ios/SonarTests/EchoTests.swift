import XCTest
@testable import Sonar

/// Р6 «Эхо»: токены и математика колец (`DesignSystem/Echo.swift`).
@MainActor
final class EchoTests: XCTestCase {
    func testRingPhaseRangeAndOffset() {
        for time in [-5.3, -0.0001, 0, 0.7, 2.4, 100.123, 8e8] {
            for i in 0..<Echo.ringCount {
                let t = Echo.ringPhase(time: time, index: i)
                XCTAssertTrue(t >= 0 && t < 1, "фаза \(t) вне [0, 1), time \(time)")
            }
        }
        XCTAssertEqual(Echo.ringPhase(time: 0, index: 0), 0, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringPhase(time: 0, index: 1), 1.0 / 3, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringPhase(time: 0, index: 2), 2.0 / 3, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringPhase(time: Echo.ringPeriod / 2, index: 0), 0.5, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringPhase(time: Echo.ringPeriod, index: 0), 0, accuracy: 1e-9, "полный период")
    }

    func testRingCurves() {
        XCTAssertEqual(Echo.ringScale(0), 1.0, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringScale(1), 1.2, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringOpacity(0), 0.35, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringOpacity(0.5), 0.175, accuracy: 1e-12)
        XCTAssertEqual(Echo.ringOpacity(1), 0, accuracy: 1e-12)
    }

    func testEchoCurves() {
        XCTAssertEqual(Echo.echoOpacity(0), 0.9, accuracy: 1e-12)
        XCTAssertEqual(Echo.echoOpacity(1), 0, accuracy: 1e-12)
        XCTAssertEqual(Echo.echoScale(0), 1, accuracy: 1e-12)
        XCTAssertEqual(Echo.echoScale(1), 2.2, accuracy: 1e-12)
        XCTAssertEqual(Echo.echoOpacity(2), 0, accuracy: 1e-12, "за пределами — зажато")
    }

    func testClockFreezesOnPauseAndResumesWithoutJump() {
        var clock = EchoClock(playing: true, now: 1000)
        XCTAssertEqual(clock.time(now: 1003), 1003 - 0, accuracy: 1e-9)
        clock.set(playing: false, now: 1010)
        let frozen = clock.time(now: 1010)
        XCTAssertEqual(clock.time(now: 1050), frozen, accuracy: 1e-9, "на паузе время стоит")
        clock.set(playing: true, now: 1100)
        XCTAssertEqual(clock.time(now: 1100), frozen, accuracy: 1e-9, "после паузы — с того же места")
        XCTAssertEqual(clock.time(now: 1102), frozen + 2, accuracy: 1e-9)
    }

    func testClockStartsPaused() {
        var clock = EchoClock(playing: false, now: 500)
        XCTAssertEqual(clock.time(now: 900), 500, accuracy: 1e-9)
        clock.set(playing: false, now: 950)
        XCTAssertEqual(clock.time(now: 990), 500, accuracy: 1e-9, "повторная пауза время не двигает")
    }
}
