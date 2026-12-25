import XCTest
@testable import Sonar

final class SingleOutputRateTrajectoryTests: XCTestCase {
    func testReportedRatesIntegrateAndRoundTripContinuously() throws {
        for startRate in [0.935, 1.083, 0.962, 1, 0.25, 4] {
            let curve = try SingleOutputRateTrajectory(outputStart: 48_000, duration: 96_000,
                                                       mediaStart: 240_000, from: startRate, to: 1)
            XCTAssertEqual(curve.rate(at: 47_999), startRate)
            XCTAssertEqual(curve.rate(at: 48_000), startRate)
            XCTAssertEqual(curve.rate(at: 96_000), (startRate + 1) / 2, accuracy: 1e-12)
            XCTAssertEqual(curve.rate(at: 144_000), 1)
            XCTAssertEqual(curve.rate(at: 144_001), 1)
            XCTAssertEqual(curve.mediaEnd, 240_000 + 96_000 * (startRate + 1) / 2, accuracy: 1e-9)
            var previous = try curve.mediaFrame(at: 0)
            for i in stride(from: Int64(480), through: 192_000, by: 480) {
                let m = try curve.mediaFrame(at: i)
                XCTAssertGreaterThan(m, previous)
                XCTAssertEqual(try curve.outputFrame(at: m), Double(i), accuracy: 1e-7)
                // Trapezoidal integral of the *sample-based* rate (boundaries align to this grid).
                XCTAssertEqual(m - previous, 240 * (curve.rate(at: i - 480) + curve.rate(at: i)), accuracy: 1e-7)
                previous = m
            }
        }
    }

    func testNextRampKeepsExactAnchorNoPositionJump() throws {
        let a = try SingleOutputRateTrajectory(outputStart: 10_000, duration: 24_000,
                                               mediaStart: 8_000, from: 0.935, to: 1)
        let b = try SingleOutputRateTrajectory(outputStart: a.outputEnd, duration: 24_000,
                                               mediaStart: a.mediaEnd, from: a.to, to: 1.083)
        XCTAssertEqual(try a.mediaFrame(at: a.outputEnd), try b.mediaFrame(at: a.outputEnd))
        XCTAssertEqual(a.rate(at: a.outputEnd), b.rate(at: a.outputEnd))
        XCTAssertGreaterThan(try b.mediaFrame(at: a.outputEnd + 1), a.mediaEnd)
    }

    func testRejectsInvalidOrUnrepresentableClockAndRate() throws {
        for invalid in [Double.nan, .infinity, -1, 0, 0.24, 4.1] {
            XCTAssertThrowsError(try SingleOutputRateTrajectory(outputStart: 0, duration: 1,
                                                                mediaStart: 0, from: invalid, to: 1))
        }
        XCTAssertThrowsError(try SingleOutputRateTrajectory(outputStart: 0, duration: 0,
                                                            mediaStart: 0, from: 1, to: 1))
        XCTAssertThrowsError(try SingleOutputRateTrajectory(outputStart: .max, duration: 1,
                                                            mediaStart: 0, from: 1, to: 1))
        let curve = try SingleOutputRateTrajectory(outputStart: 500, duration: 100,
                                                   mediaStart: 0, from: 1, to: 1)
        XCTAssertThrowsError(try curve.mediaFrame(at: 499)) // before source start
        XCTAssertThrowsError(try curve.mediaFrame(at: .max))
        XCTAssertThrowsError(try curve.outputFrame(at: .nan))
    }
}
