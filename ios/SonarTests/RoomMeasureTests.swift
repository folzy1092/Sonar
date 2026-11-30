import XCTest
@testable import Sonar

/// Замер синхронизации комнат: где ПК, итог и порог 500 мс.
final class RoomMeasureTests: XCTestCase {
    func testPcPositionAddsElapsedAndHalfRTT() {
        let state = RemoteState(track: nil, positionMs: 10_000, durationMs: 200_000, playing: true)
        let t0 = Date(timeIntervalSince1970: 1000)
        XCTAssertEqual(RoomMeasure.pcPosition(state, receivedAt: t0, now: t0.addingTimeInterval(2), rttMs: 40), 12.02, accuracy: 0.0001)
        let paused = RemoteState(track: nil, positionMs: 10_000, durationMs: 200_000, playing: false)
        XCTAssertEqual(RoomMeasure.pcPosition(paused, receivedAt: t0, now: t0.addingTimeInterval(5), rttMs: 40), 10, accuracy: 0.0001)
    }

    func testSummarySkipsWarmupAndJudges() {
        let samples = (0 ..< 20).map { RoomMeasure.Sample(at: TimeInterval($0), driftMs: $0 < 5 ? 3000 : Double($0 % 2 == 0 ? 120 : -80)) }
        let s = RoomMeasure.summary(samples)!
        XCTAssertEqual(s.count, 15)
        XCTAssertTrue(s.ok)
        XCTAssertEqual(s.maxAbsMs, 120)
        let far = RoomMeasure.summary((0 ..< 20).map { RoomMeasure.Sample(at: TimeInterval($0), driftMs: 900) })!
        XCTAssertFalse(far.ok)
        XCTAssertNil(RoomMeasure.summary([RoomMeasure.Sample(at: 1, driftMs: 5)]))
    }

    func testJumpingDriftIsNotHiddenByMedianNearZero() {
        // то +800, то −800: медиана со знаком около нуля, но комнате так нельзя
        let s = RoomMeasure.summary((0 ..< 20).map { RoomMeasure.Sample(at: TimeInterval($0 + 5), driftMs: $0 % 2 == 0 ? 800 : -800) })!
        XCTAssertEqual(s.medianAbsMs, 800)
        XCTAssertFalse(s.ok)
        XCTAssertEqual(s.spreadMs, 800)
    }

    func testSteadyOffsetHasSmallSpread() {
        let s = RoomMeasure.summary((0 ..< 10).map { RoomMeasure.Sample(at: TimeInterval($0 + 5), driftMs: 300 + Double($0 % 2) * 20) })!
        XCTAssertEqual(s.spreadMs, 10, accuracy: 0.001)
        XCTAssertTrue(s.ok)
    }

    func testReportNamesSource() {
        let s = RoomMeasure.Summary(count: 50, medianMs: 180.4, medianAbsMs: 190, spreadMs: 40, p90AbsMs: 320, maxAbsMs: 610, ok: true)
        let line = RoomMeasure.report(ref: "sc:1", title: "zombie", rttMs: 12, summary: s)
        XCTAssertTrue(line.hasPrefix("SoundCloud (HLS)"))
        XCTAssertTrue(line.contains("медиана 180 мс"))
    }
}
