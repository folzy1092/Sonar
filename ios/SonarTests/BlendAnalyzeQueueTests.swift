import Foundation
import XCTest
@testable import Sonar

// Очередь анализа (docs/BLEND.md §4.1) — порт `analyze-queue.test.ts`, менять — в обоих местах: два одновременно,
// «сейчас» раньше вечеринки, без двойного счёта, база раньше расчёта, упавшие не долбим, очистка сбрасывает память.

private struct Fail: Error, CustomStringConvertible {
    let description: String
}

/// Расчёт, который завершается вручную: видно, сколько идёт одновременно и в каком порядке.
@MainActor
private final class Manual {
    var stored: [String: BlendAnalysis]
    private(set) var started: [String] = []
    private(set) var saved: [BlendAnalysis] = []
    private(set) var work: [String: BlendAnalysisWork] = [:]
    private var pending: [String: @MainActor (Result<BlendAnalysis, Error>) -> Void] = [:]

    init(_ stored: [String: BlendAnalysis] = [:]) {
        self.stored = stored
    }

    var deps: BlendAnalyzeDeps {
        BlendAnalyzeDeps(
            load: { [unowned self] refs, _, done in
                done(self.stored.filter { refs.contains($0.key) })
            },
            compute: { [unowned self] ref, work, done in
                self.work[ref] = work
                self.started.append(ref)
                self.pending[ref] = done
            },
            save: { [unowned self] a, _, done in
                self.saved.append(a)
                done()
            }
        )
    }

    func ok(_ ref: String, _ map: BlendAnalysis? = nil) {
        pending.removeValue(forKey: ref)?(.success(map ?? result(ref)))
    }

    func fail(_ ref: String, _ message: String) {
        pending.removeValue(forKey: ref)?(.failure(Fail(description: message)))
    }
}

private func result(_ ref: String, version: Int = blendAnalysisVersion) -> BlendAnalysis {
    var a = BlendFixtures.track(ref)
    a.version = version
    if version >= 2 { a.bars.kicks = a.bars.low.map { _ in 0x1111 } }
    if version == blendAnalysisVersion {
        a.localLufs = Array(repeating: -15, count: Int(ceil(a.durationMs / 1000)))
        a.bars.highAttack = a.bars.low
    }
    return a
}

@MainActor
final class BlendAnalyzeQueueTests: XCTestCase {
    func testTwoAtOnceAndNowBeforeParty() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps)
        q.request("p1", from: .builder)
        q.request("p2", from: .builder)
        q.request("p3", from: .builder)
        q.request("n1", from: .editor)
        XCTAssertEqual(m.started, ["p1", "p2"])
        m.ok("p1")
        XCTAssertEqual(m.started, ["p1", "p2", "n1"])
        XCTAssertEqual(q.stats(), .init(ready: 1, waiting: 1, running: 2, failed: 0, computed: 1))
    }

    func testSameTrackOnceAndPartyPromotedToNow() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps, concurrency: 1)
        q.request("a")
        q.request("p", from: .builder)
        q.request("b", from: .builder)
        var got: [BlendAnalysis?] = []
        q.request("b", from: .editor) { got.append($0) }
        q.request("b", from: .builder) { got.append($0) }
        m.ok("a")
        XCTAssertEqual(m.started, ["a", "b"])
        m.ok("b")
        XCTAssertEqual(got.count, 2)
        XCTAssertEqual(got[0]?.ref, "b")
        XCTAssertEqual(got[0], got[1])
        XCTAssertEqual(m.started, ["a", "b", "p"])
    }

    func testStoredSameVersionSkipsComputeOldVersionRecomputes() {
        let m = Manual(["a": result("a"), "old": result("old", version: blendAnalysisVersion - 1)])
        let q = BlendAnalyzeQueue(deps: m.deps)
        var hit: BlendAnalysis?
        q.request("a") { hit = $0 }
        XCTAssertEqual(hit?.ref, "a")
        XCTAssertTrue(m.started.isEmpty)
        var fresh: BlendAnalysis?
        q.request("old") { fresh = $0 }
        XCTAssertEqual(q.peek("old")?.version, blendAnalysisVersion - 1)
        XCTAssertTrue(q.pending("old"))
        XCTAssertNil(fresh)
        m.ok("old")
        XCTAssertEqual(fresh?.version, blendAnalysisVersion)
        XCTAssertEqual(m.saved, [result("old")])
        XCTAssertEqual(q.peek("old"), result("old"))
    }

    func testFailureRememberedUntilForget() {
        let m = Manual()
        var changes = 0
        let q = BlendAnalyzeQueue(deps: m.deps) { changes += 1 }
        var first: BlendAnalysis? = result("sentinel")
        q.request("x") { first = $0 }
        m.fail("x", "offline")
        XCTAssertNil(first)
        XCTAssertEqual(q.failure("x"), "offline")
        XCTAssertEqual(q.state("x"), .failed)
        var again: BlendAnalysis? = result("sentinel")
        q.request("x") { again = $0 }
        XCTAssertNil(again)
        XCTAssertEqual(m.started.count, 1)
        q.forgetFailures()
        XCTAssertNil(q.failure("x"))
        q.request("x")
        XCTAssertEqual(m.started.count, 2)
        XCTAssertGreaterThan(changes, 0)
    }

    func testWarmKeepsLegacyUntilRequestedUpgradeSucceeds() {
        let m = Manual(["a": result("a"), "old": result("old", version: blendAnalysisVersion - 1)])
        let q = BlendAnalyzeQueue(deps: m.deps)
        var warmed = false
        q.warm(["a", "old", "none"]) { warmed = true }
        XCTAssertTrue(warmed)
        XCTAssertNotNil(q.peek("a"))
        XCTAssertEqual(q.peek("old")?.version, blendAnalysisVersion - 1)
        XCTAssertTrue(m.started.isEmpty)
        var results = [Int?]()
        q.request("old", from: .builder) { results.append($0?.version) }
        q.request("old") { results.append($0?.version) }
        XCTAssertEqual(m.started, ["old"])
        m.fail("old", "offline")
        q.request("old") { results.append($0?.version) }
        XCTAssertEqual(results, [2, 2, 2])
        XCTAssertEqual(q.peek("old")?.version, blendAnalysisVersion - 1)
        XCTAssertEqual(m.started, ["old"])
        q.forgetFailures()
        q.request("old")
        m.ok("old")
        q.request("old")
        XCTAssertEqual(q.peek("old")?.version, blendAnalysisVersion)
        XCTAssertEqual(m.started, ["old", "old"])
        XCTAssertEqual(m.saved, [result("old")])
    }

    func testMalformedOrForeignMapsNeverEnterMemoryOrReplaceLegacy() {
        var broken = result("broken")
        broken.bars.kicks = nil
        let m = Manual(["x": result("other"), "broken": broken, "old": result("old", version: 1)])
        let q = BlendAnalyzeQueue(deps: m.deps)
        q.warm(["x", "broken"])
        for ref in ["x", "broken"] {
            q.request(ref)
            XCTAssertNil(q.peek(ref))
            m.ok(ref, m.stored[ref])
            XCTAssertNil(q.peek(ref))
            XCTAssertEqual(q.state(ref), .failed)
        }
        q.request("old")
        m.ok("old", result("old", version: 1))
        XCTAssertEqual(q.peek("old")?.version, 1)
        XCTAssertTrue(m.saved.isEmpty)
        XCTAssertEqual(q.stats().computed, 0)
    }

    func testLateWarmCannotOverwriteNewerComputation() {
        let m = Manual()
        var delayed: (@MainActor ([String: BlendAnalysis]) -> Void)?
        var deps = m.deps
        deps.load = { refs, _, done in
            if refs.count > 1 { delayed = done } else { done([:]) }
        }
        let q = BlendAnalyzeQueue(deps: deps)
        q.warm(["x", "y"])
        q.request("x")
        m.ok("x")
        delayed?(["x": result("x", version: 1), "z": result("z")])
        XCTAssertEqual(q.peek("x")?.version, blendAnalysisVersion)
        XCTAssertNil(q.peek("z"))
    }

    func testResetDropsWaitersAndRunningWritesNothing() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps, concurrency: 1)
        var running: BlendAnalysis? = result("sentinel")
        var waiting: BlendAnalysis? = result("sentinel")
        q.request("a") { running = $0 }
        q.request("b") { waiting = $0 }
        q.reset()
        XCTAssertNil(waiting)
        m.ok("a")
        XCTAssertNil(running)
        XCTAssertNil(q.peek("a"))
        XCTAssertTrue(m.saved.isEmpty)
        XCTAssertFalse(q.pending("a"))
    }

    func testHundredReplacementsCoalesceAndKeepOnlyFinalPair() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps, concurrency: 10)
        q.follow("a", next: "b0")
        for i in 1...100 {
            q.follow("a", next: "b\(i)")
            q.follow("a", next: "b\(i)")
            XCTAssertEqual(q.stats().waiting, 1)
            XCTAssertEqual(q.stats().running, 2)
        }
        XCTAssertEqual(m.started, ["a", "b0"])
        XCTAssertEqual(m.work["a"]?.cancelled, false)
        XCTAssertEqual(m.work["b0"]?.cancelled, true)
        m.ok("b0")
        XCTAssertEqual(m.started, ["a", "b0", "b100"])
        XCTAssertNil(q.peek("b0"))
        m.ok("a")
        m.ok("b100")
        XCTAssertEqual(m.saved.map(\.ref), ["a", "b100"])
        XCTAssertEqual(q.stats(), .init(ready: 2, waiting: 0, running: 0, failed: 0, computed: 2))
    }

    func testCancelledRefCannotRejoinEvenWhenSecondSlotIsFree() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps)
        q.follow("a", next: "a")
        let first = m.work["a"]
        q.follow("b", next: nil)
        q.follow("a", next: nil)
        m.fail("b", "cancelled")
        XCTAssertNil(q.failure("b"))
        XCTAssertEqual(m.started, ["a", "b"])
        XCTAssertEqual(q.activeRefs, ["a"])
        XCTAssertEqual(first?.cancelled, true)
        m.ok("a")
        XCTAssertEqual(m.started, ["a", "b", "a"])
        XCTAssertNil(q.peek("a"))
        XCTAssertTrue(m.saved.isEmpty)
        XCTAssertFalse(first === m.work["a"])
        m.ok("a")
        XCTAssertEqual(m.saved, [result("a")])
    }

    func testEditorAndSetKeepIndependentOwnership() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps)
        q.follow("a", next: "b")
        var got = [String?]()
        q.request("a") { got.append($0?.ref) }
        q.request("b", from: .builder) { got.append($0?.ref) }
        q.request("b", from: .party)
        q.follow(nil, next: nil)
        q.cancel(["a", "b"], from: .builder)
        XCTAssertEqual(got, [nil])
        XCTAssertEqual(m.work["a"]?.cancelled, false)
        XCTAssertEqual(m.work["b"]?.cancelled, false)
        q.cancel(["b"], from: .party)
        XCTAssertEqual(m.work["b"]?.cancelled, true)
        m.ok("a")
        m.ok("b")
        XCTAssertEqual(got, [nil, "a"])
        XCTAssertEqual(m.saved.map(\.ref), ["a"])
    }

    func testConstrainedDeviceRunsOneJobAndPruneDoesNotStartNewPair() {
        let m = Manual()
        var deps = m.deps
        deps.limited = { true }
        let q = BlendAnalyzeQueue(deps: deps)
        q.follow("a", next: "b")
        q.request("c", from: .builder)
        XCTAssertEqual(m.started, ["a"])
        q.follow("a", next: "d", requestNew: false)
        XCTAssertFalse(q.pending("b"))
        XCTAssertFalse(q.pending("d"))
        q.follow("a", next: "d")
        m.ok("a")
        XCTAssertEqual(m.started, ["a", "d"])
        m.ok("d")
        XCTAssertEqual(m.started, ["a", "d", "c"])
    }

    func testStitchUsesASlotUntilFileCloses() {
        let m = Manual()
        let q = BlendAnalyzeQueue(deps: m.deps)
        XCTAssertTrue(q.beginPrefetch("stitch"))
        XCTAssertFalse(q.beginPrefetch("other"))
        q.follow("a", next: "b")
        XCTAssertEqual(m.started, ["a"])
        XCTAssertEqual(q.activeRefs, ["a", "stitch"])
        q.endPrefetch()
        XCTAssertEqual(m.started, ["a", "b"])
        var deps = m.deps
        deps.limited = { true }
        XCTAssertFalse(BlendAnalyzeQueue(deps: deps).beginPrefetch("other"))
    }

    func testInputAndSaveCancelledBeforeSlotIsReused() {
        let m = Manual()
        var deps = m.deps
        var loaded: (@MainActor ([String: BlendAnalysis]) -> Void)?
        var input: Task<Void, Never>?
        var saved: (@MainActor () -> Void)?
        var write: BlendAnalysisWork?
        deps.load = { refs, work, done in
            if refs == ["a"] {
                work.task = Task { try? await Task.sleep(for: .seconds(10)) }
                input = work.task
                loaded = done
            } else { done([:]) }
        }
        deps.save = { _, work, done in
            write = work
            saved = done
        }
        let q = BlendAnalyzeQueue(deps: deps, concurrency: 1)
        q.follow("a", next: nil)
        q.follow("b", next: nil)
        XCTAssertEqual(input?.isCancelled, true)
        XCTAssertTrue(m.started.isEmpty)
        loaded?(["a": result("a")])
        XCTAssertNil(q.peek("a"))
        XCTAssertEqual(m.started, ["b"])
        m.ok("b")
        q.follow("c", next: nil)
        XCTAssertEqual(write?.cancelled, true)
        XCTAssertEqual(m.started, ["b"])
        saved?()
        XCTAssertEqual(m.started, ["b", "c"])
        XCTAssertNil(q.peek("b"))
        XCTAssertNil(q.failure("b"))
        XCTAssertEqual(q.stats().computed, 0)
    }
}
