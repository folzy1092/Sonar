import Foundation
import XCTest
@testable import Sonar

final class SingleOutputQueueTimelineTests: XCTestCase {
    typealias Timeline = SingleOutputQueueTimeline

    private func source(_ generation: UInt64, rate: Double = 48_000, channels: Int = 2,
                        frames: Int64 = 480_000, ref: String = "local") -> Timeline.Source {
        .init(ref: ref, generation: generation, frames: frames, sampleRate: rate, channels: channels)
    }

    private func timeline() throws -> Timeline {
        try XCTUnwrap(Timeline(graphRate: 48_000, retirementWindowFrames: 4_800))
    }

    func testPersistentThreeTrackSequenceWithRepeatedRefAndDifferentFormats() throws {
        var t = try timeline()
        let a = try t.start(source(1), at: 0)
        let b = try t.prepare(source(2, rate: 44_100, channels: 1), expectedActive: a)
        XCTAssertEqual(b.node, .b)
        XCTAssertThrowsError(try t.scheduleHandoff(active: a, incoming: b, start: 432_000, end: 480_000))
        try t.markPrepared(b)
        let ab = try t.scheduleHandoff(active: a, incoming: b, start: 432_000, end: 480_000)
        XCTAssertEqual(ab.gains(at: 432_000).incoming, 0)
        XCTAssertEqual(ab.gains(at: 480_000).outgoing, 0)
        XCTAssertNil(try t.advance(to: 479_999))
        let first = try XCTUnwrap(t.advance(to: 480_240))
        XCTAssertEqual(first.active, b)
        XCTAssertEqual(t.position?.mediaFrame, 44_320)
        XCTAssertEqual(t.active, b)
        XCTAssertTrue(t.mayRetire(a))
        XCTAssertFalse(t.mayRetire(b))
        XCTAssertFalse(t.isCurrentCallback(a))
        XCTAssertThrowsError(try t.prepare(source(3), expectedActive: b))
        XCTAssertTrue(t.acknowledgeRetired(a))
        let c = try t.prepare(source(3), mediaFrame: 960, expectedActive: b)
        XCTAssertEqual(a.node, c.node)
        XCTAssertNotEqual(a.epoch, c.epoch)
        XCTAssertEqual(a.graph, b.graph)
        XCTAssertEqual(b.graph, c.graph)
        XCTAssertFalse(t.acknowledgeRetired(a))
        try t.markPrepared(c)
        _ = try t.scheduleHandoff(active: b, incoming: c, start: 912_000, end: 950_000)
        let second = try XCTUnwrap(t.advance(to: 950_000))
        XCTAssertEqual(second.active, c)
        XCTAssertEqual(t.position?.mediaFrame, 38_960)
        XCTAssertFalse(t.mayRetire(a))
        XCTAssertTrue(t.mayRetire(b))
        XCTAssertFalse(t.isCurrentCallback(a))
        XCTAssertEqual(t.active, c)
    }

    func testRateAndPausePreserveMediaPositionWithoutSeek() throws {
        var t = try timeline()
        let a = try t.start(source(1, rate: 44_100), mediaFrame: 441, rate: 1.25, at: 100)
        _ = try t.advance(to: 48_100)
        XCTAssertEqual(t.position?.mediaFrame, 55_566)
        try t.changeRate(0.5, active: a, at: 48_100)
        XCTAssertEqual(t.position?.mediaFrame, 55_566)
        try t.pause(at: 96_100)
        XCTAssertEqual(t.position?.mediaFrame, 77_616)
        XCTAssertThrowsError(try t.advance(to: 120_100))
        try t.resume(at: 144_100, schedulesIntact: true)
        XCTAssertEqual(t.position?.mediaFrame, 77_616)
        _ = try t.advance(to: 192_100)
        XCTAssertEqual(t.position?.mediaFrame, 99_666)
        XCTAssertEqual(t.active, a)
    }

    func testPauseDuringOverlapKeepsBothScheduleAnchorsAndGains() throws {
        var t = try timeline()
        let a = try t.start(source(1), at: 0)
        let b = try t.prepare(source(2), expectedActive: a)
        try t.markPrepared(b)
        _ = try t.scheduleHandoff(active: a, incoming: b, start: 400_000, end: 448_000)
        try t.pause(at: 424_000)
        let oldGain = try XCTUnwrap(t.handoff).gains(at: 424_000)
        try t.resume(at: 472_000, schedulesIntact: true)
        let plan = try XCTUnwrap(t.handoff)
        XCTAssertEqual(plan.start, 448_000)
        XCTAssertEqual(plan.end, 496_000)
        XCTAssertEqual(plan.gains(at: 472_000).incoming, oldGain.incoming)
        XCTAssertNotNil(try t.advance(to: 496_000))
        XCTAssertEqual(t.position?.mediaFrame, 48_000)
    }

    func testSeekInvalidatesOldGenerationsAndInterruptedGraphFailsClosed() throws {
        var t = try timeline()
        let a = try t.start(source(1), at: 0)
        let b = try t.prepare(source(2), expectedActive: a)
        try t.markPrepared(b)
        _ = try t.scheduleHandoff(active: a, incoming: b, start: 400_000, end: 480_000)
        try t.pause(at: 420_000)
        let seek = try t.seek(active: a, mediaFrame: 20_000, at: 420_000)
        XCTAssertEqual(seek.invalidate, [a, b])
        XCTAssertEqual(seek.active.node, a.node)
        XCTAssertNotEqual(seek.active.epoch, a.epoch)
        XCTAssertFalse(t.isCurrentCallback(a))
        XCTAssertNil(t.handoff)
        XCTAssertEqual(t.position?.mediaFrame, 20_000)
        XCTAssertThrowsError(try t.resume(at: 430_000, schedulesIntact: false))
        XCTAssertTrue(t.requiresExplicitRecovery)
        XCTAssertFalse(t.isCurrentCallback(seek.active))
        XCTAssertThrowsError(try t.advance(to: 440_000))
        XCTAssertThrowsError(try t.seek(active: seek.active, mediaFrame: 0, at: 440_000))
    }

    func testInvalidAdmissionAndOverdueRetirementNeverGrantReuse() throws {
        var t = try timeline()
        let a = try t.start(source(1), at: 0)
        XCTAssertThrowsError(try t.prepare(source(2, channels: 3), expectedActive: a))
        XCTAssertThrowsError(try t.prepare(source(2), rate: .nan, expectedActive: a))
        let b = try t.prepare(source(2, frames: 48_000), expectedActive: a)
        try t.markPrepared(b)
        XCTAssertThrowsError(try t.scheduleHandoff(active: a, incoming: b, start: 420_000, end: 481_000))
        XCTAssertThrowsError(try t.scheduleHandoff(active: a, incoming: b, start: 400_000, end: 450_000))
        _ = try t.scheduleHandoff(active: a, incoming: b, start: 440_000, end: 480_000)
        _ = try t.advance(to: 480_000)
        _ = try t.advance(to: 485_000)
        XCTAssertTrue(t.retirementOverdue)
        XCTAssertThrowsError(try t.prepare(source(3), expectedActive: b))
        XCTAssertFalse(t.acknowledgeRetired(b))
        XCTAssertEqual(t.active, b)
        XCTAssertTrue(t.acknowledgeRetired(a))
        XCTAssertNoThrow(try t.prepare(source(3), expectedActive: b))
        XCTAssertThrowsError(try t.advance(to: 479_999))
    }

    func testCancelPreloadRequiresExactRetirementAcknowledgment() throws {
        var t = try timeline()
        let a = try t.start(source(1), at: 0)
        let b = try t.prepare(source(2), expectedActive: a)
        let retirement = try t.cancelPrepared(b)
        XCTAssertEqual(retirement.retired, b)
        XCTAssertThrowsError(try t.prepare(source(3), expectedActive: a))
        XCTAssertFalse(t.acknowledgeRetired(a))
        XCTAssertTrue(t.acknowledgeRetired(b))
        let c = try t.prepare(source(3), expectedActive: a)
        XCTAssertEqual(c.node, b.node)
        XCTAssertFalse(t.acknowledgeRetired(b))
        XCTAssertThrowsError(try t.markPrepared(b))
        XCTAssertEqual(t.active, a)
    }
}
