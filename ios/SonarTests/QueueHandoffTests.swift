import XCTest
@testable import Sonar

/// Зеркало ПК `windows/src/lib/queue-handoff.test.ts`.
final class QueueHandoffTests: XCTestCase {
    private func card(_ ref: String, _ title: String? = nil) -> Track {
        Track(ref: ref, title: title ?? ref, artist: "", artists: [], album: nil, durationMs: 0,
              coverURL: nil, url: nil, explicit: false, available: true)
    }

    func testTakesWindowAndCountsTheRest() {
        let plan = QueueHandoff.plan(ref: "sc:2", queue: ["sc:1", "sc:2", "sc:3"], queueIndex: 1, queueTotal: 340)
        XCTAssertEqual(plan, .init(refs: ["sc:1", "sc:2", "sc:3"], index: 1, more: 337))
    }

    func testOldClientWithoutTotalHasNothingMore() {
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:1", queue: ["sc:1", "sc:2"], queueIndex: 0, queueTotal: nil).more, 0)
    }

    func testBrokenWindowFallsBackToCurrentTrack() {
        let one = QueueHandoff.Plan(refs: ["sc:9"], index: 0, more: 0)
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:9", queue: nil, queueIndex: nil, queueTotal: nil), one)
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:9", queue: ["sc:1", "sc:2"], queueIndex: 1, queueTotal: 50), one)
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:9", queue: ["sc:9"], queueIndex: 3, queueTotal: nil), one)
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:9", queue: ["sc:9"], queueIndex: -1, queueTotal: nil), one)
        XCTAssertEqual(QueueHandoff.plan(ref: "sc:9", queue: ["sc:9", ""], queueIndex: 0, queueTotal: nil), one)
    }

    func testNeverTakesMoreThanServerWindow() {
        let queue = (0 ..< 500).map { "sc:\($0)" }
        let plan = QueueHandoff.plan(ref: "sc:0", queue: queue, queueIndex: 0, queueTotal: 500)
        XCTAssertEqual(plan.refs.count, QueueHandoff.max)
        XCTAssertEqual(plan.more, 300)
    }

    func testMissingAsksOnlyUntitledSupportedRefsOnce() {
        let plan = QueueHandoff.Plan(refs: ["sc:1", "sc:2", "ym:3", "local:x", "sc:2"], index: 0, more: 0)
        XCTAssertEqual(QueueHandoff.missingRefs(plan, titled: ["sc:1"]), ["sc:2", "ym:3"])
    }

    func testMissingStartsFromCurrentTrack() {
        let plan = QueueHandoff.Plan(refs: ["sc:1", "sc:2", "sc:3", "sc:4"], index: 2, more: 0)
        XCTAssertEqual(QueueHandoff.missingRefs(plan, titled: []), ["sc:3", "sc:4", "sc:1", "sc:2"])
    }

    func testAssembleKeepsOrderAndRecomputesIndex() {
        let plan = QueueHandoff.Plan(refs: ["sc:1", "sc:2", "sc:3", "sc:4"], index: 2, more: 0)
        let cards = ["sc:1": card("sc:1"), "sc:2": card("sc:2", ""), "sc:3": card("sc:3", "cached"), "sc:4": card("sc:4")]
        let got = QueueHandoff.assemble(plan, cards: cards, current: card("sc:3", "from state"))
        XCTAssertEqual(got.tracks.map(\.title), ["sc:1", "cached", "sc:4"])
        XCTAssertEqual(got.index, 1)
    }

    func testCurrentTrackStaysWithoutCard() {
        let plan = QueueHandoff.Plan(refs: ["sc:1", "sc:2"], index: 1, more: 0)
        let got = QueueHandoff.assemble(plan, cards: [:], current: card("sc:2", "from state"))
        XCTAssertEqual(got.tracks.map(\.title), ["from state"])
        XCTAssertEqual(got.index, 0)
    }
}
