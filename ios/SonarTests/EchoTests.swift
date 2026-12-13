import XCTest
@testable import Sonar

/// Р6 «Эхо»: токены и математика колец и изобат (`DesignSystem/Echo.swift`).
@MainActor
final class EchoTests: XCTestCase {
    func testSeedStableAndDistinct() {
        XCTAssertEqual(Echo.seed(for: nil), 0, "нет трека — зерно 0")
        XCTAssertEqual(Echo.seed(for: "a"), 0xaf63_dc4c_8601_ec8c, "FNV-1a 64, известное значение")
        XCTAssertEqual(Echo.seed(for: "foobar"), 0x8594_4171_f739_67e8, "FNV-1a 64, известное значение")
        XCTAssertEqual(Echo.seed(for: "sc:123"), Echo.seed(for: "sc:123"))
        XCTAssertNotEqual(Echo.seed(for: "sc:123"), Echo.seed(for: "sc:124"))
        XCTAssertNotEqual(Echo.seed(for: "sc:123"), 0)
    }

    func testIsobathDeterministicAndInsideFrame() {
        let w = 390.0, h = 844.0
        for seed in [UInt64(0), Echo.seed(for: "sc:1"), Echo.seed(for: "ym:42"), UInt64.max] {
            for i in 0..<Echo.isobathCount {
                let a = Echo.isobath(seed: seed, index: i, width: w, height: h)
                let b = Echo.isobath(seed: seed, index: i, width: w, height: h)
                XCTAssertEqual(a, b, "одно зерно — одна линия")
                XCTAssertEqual(a.count, Echo.isobathSegments + 1)
                XCTAssertEqual(a.first?.x ?? -1, 0, accuracy: 1e-9)
                XCTAssertEqual(a.last?.x ?? -1, w, accuracy: 1e-9)
                for p in a {
                    XCTAssertTrue(p.x >= 0 && p.x <= w)
                    XCTAssertTrue(p.y >= 0 && p.y <= h)
                    let base = h * (Echo.isobathTop + Echo.isobathStep * Double(i))
                    XCTAssertLessThanOrEqual(abs(p.y - base), h * Echo.isobathAmplitude + 1e-9, "отклонение ≤ 6 % высоты")
                }
            }
        }
    }

    func testIsobathShapeDependsOnSeed() {
        let a = Echo.isobath(seed: 1, index: 0, width: 300, height: 600)
        let b = Echo.isobath(seed: 2, index: 0, width: 300, height: 600)
        XCTAssertNotEqual(a, b)
    }

    func testIsobathsNeverCross() {
        for seed in [UInt64(0), 7, Echo.seed(for: "yt:abc"), Echo.seed(for: "sp:xyz"), UInt64.max] {
            let lines = (0..<Echo.isobathCount).map { Echo.isobath(seed: seed, index: $0, width: 390, height: 844) }
            for i in 0..<(lines.count - 1) {
                for s in 0..<lines[i].count {
                    XCTAssertLessThan(lines[i][s].y, lines[i + 1][s].y, "линии \(i) и \(i + 1) пересеклись, seed \(seed)")
                }
            }
        }
    }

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
