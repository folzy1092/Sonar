import XCTest
@testable import Sonar

@MainActor
private final class TempoProbe {
    var live = true
    var analyzed = [String]()
    var checked = [String]()
    var pending: CheckedContinuation<BlendAnalysis?, Never>?
    var timeout: CheckedContinuation<Void, Never>?
}

@MainActor
final class FixedTempoSelectionTests: XCTestCase {
    private func analysis(_ ref: String, _ bpm: Double = 150, level: Double = 0.7) -> BlendAnalysis {
        var a = BlendFixtures.track(ref, bpm: bpm, nBars: 4, energy: level)
        a.bars.low = a.bars.energy
        a.bars.mid = a.bars.energy
        a.bars.onsets = a.bars.energy
        return a
    }

    private func selection(_ a: BlendAnalysis) throws -> FixedTempoSelection {
        try XCTUnwrap(FixedTempoSelection(seed: a, expectedRef: a.ref))
    }

    func testSelectedBRemainsTheOnlyAnchorAndUnstableGridNeedsCloserSound() throws {
        let a = analysis("sc:A", 75)
        XCTAssertNil(FixedTempoSelection(seed: a, expectedRef: "ym:B"))
        let b = try selection(analysis("ym:B"))
        XCTAssertNil(try b.score(selection(a), after: nil, index: 0))
        XCTAssertEqual(b.bpm, 150)
        var weak = analysis("yt:weak", 90)
        weak.gridStable = false
        let fallback = try selection(weak)
        XCTAssertNil(fallback.bpm)
        XCTAssertNotNil(b.score(fallback, after: nil, index: 1))
        XCTAssertNil(try fallback.score(selection(analysis("sc:other", level: 0.5)), after: nil, index: 1))
        weak.bars.low = []
        XCTAssertNil(FixedTempoSelection(seed: weak, expectedRef: weak.ref))
    }

    func testTwoLongQueuesKeepAnchorAcrossSourcesAndRejectGradualDrift() throws {
        for level in [0.1, 0.9] {
            let b = try selection(analysis("sc:B", 145, level: level))
            var tail = try selection(analysis("sc:previous", 151, level: level))
            for index in 0..<100 {
                let source = index.isMultiple(of: 2) ? "sc" : "ym"
                let matching = try selection(analysis("\(source):\(index)", 155, level: level))
                let drift = try selection(analysis("sc:drift", 145, level: level == 0.1 ? 0.36 : 0.64))
                let wrong = try selection(analysis("sc:wrong", 145, level: 1 - level))
                XCTAssertNotNil(b.score(matching, after: tail, index: 2))
                XCTAssertNil(b.score(wrong, after: tail, index: 0))
                XCTAssertNil(b.score(drift, after: tail, index: 1))
                tail = matching
            }
        }
    }

    func testCacheBeatsColdProbesAndBlockedRowsAndStartsWithOneOrTwo() async throws {
        for count in [1, 2] {
            let state = TempoProbe()
            let seed = try selection(analysis("sc:B"))
            let rows = ["cold", "blocked", "sc:B", "a", "a", "b"].map { makeTrack($0, "A") }
            let cache = ["a": analysis("a", 149), "b": analysis("b", 150)]
            let refill = FixedTempoRefill(firstRemaining: rows, selection: seed, cached: { cache[$0] },
                analyze: { state.analyzed.append($0.ref); return nil }) { _ in [] }
            let result = await refill.initial(stillCurrent: { true }, eligible: { $0.ref != "blocked" }) {
                state.checked.append($0.ref)
                return count == 2 || $0.ref == "b"
            }
            XCTAssertEqual(result?.map(\.ref), count == 1 ? ["b"] : ["b", "a"])
            XCTAssertEqual(state.checked, ["b", "a"])
            XCTAssertEqual(state.analyzed, [])
        }
    }

    func testSecondPickMustAlsoMatchFirstPick() async throws {
        let seed = try selection(analysis("sc:B", 120))
        let pool = [makeTrack("a", "A"), makeTrack("b", "B")]
        let cache = ["a": analysis("a", 98), "b": analysis("b", 148)]
        let refill = FixedTempoRefill(firstRemaining: pool, selection: seed, cached: { cache[$0] }) { _ in [] }
        let result = await refill.initial(stillCurrent: { true }, eligible: { _ in true }, prepare: { _ in true })
        XCTAssertEqual(result?.map(\.ref), ["a"])
    }

    func testCancellationTimeoutAndQueueChangeRejectUncooperativeReply() async throws {
        for reason in ["cancel", "timeout", "replacement"] {
            let state = TempoProbe()
            let seed = try selection(analysis("sc:B"))
            let refill = FixedTempoRefill(firstRemaining: [makeTrack("sc:1", "A")], selection: seed,
                analyze: { _ in await withCheckedContinuation { state.pending = $0 } },
                waitBudget: { await withCheckedContinuation { state.timeout = $0 } }) { _ in [] }
            let first = Task { @MainActor in
                await refill.initial(stillCurrent: { state.live }, eligible: { _ in true }) {
                    state.checked.append($0.ref)
                    return true
                }
            }
            for _ in 0..<1_000 where state.pending == nil || state.timeout == nil { await Task.yield() }
            guard state.pending != nil, state.timeout != nil else {
                first.cancel()
                state.pending?.resume(returning: nil)
                state.timeout?.resume()
                return XCTFail("Не начался анализ или не создан таймер")
            }
            if reason == "timeout" { state.timeout?.resume() }
            if reason == "cancel" { first.cancel() }
            if reason == "replacement" {
                state.live = false
                state.pending?.resume(returning: analysis("sc:1"))
            }
            let result = await first.value
            XCTAssertNil(result)
            if reason != "timeout" { state.timeout?.resume() }
            if reason != "replacement" { state.pending?.resume(returning: analysis("sc:1")) }
            await Task.yield()
            XCTAssertTrue(refill.takeReady(left: 0) { _ in true }.isEmpty)
            XCTAssertTrue(state.checked.isEmpty)
        }
    }

    func testFirstReadyIsReturnedEvenWhenSecondTransportStalls() async throws {
        let seed = try selection(analysis("sc:B"))
        let rows = [makeTrack("a", "A"), makeTrack("b", "B")]
        let cache = ["a": analysis("a"), "b": analysis("b")]
        let state = TempoProbe()
        let refill = FixedTempoRefill(firstRemaining: rows, selection: seed, cached: { cache[$0] }) { _ in [] }
        let result = await refill.initial(stillCurrent: { true }, eligible: { _ in true }) { track in
            if track.ref == "b" {
                await withCheckedContinuation { state.timeout = $0 }
            }
            return true
        }
        XCTAssertEqual(result?.map(\.ref), ["a"])
        XCTAssertNotNil(state.timeout)
        state.timeout?.resume()
        await Task.yield()
        XCTAssertTrue(refill.takeReady(left: 0) { _ in true }.isEmpty)
    }

    func testColdPortionCapsProbesAndBackgroundReadyIsRecheckedAtCommit() async throws {
        let state = TempoProbe()
        let seed = try selection(analysis("sc:B"))
        let rows = (1...20).map { makeTrack("sc:\($0)", "A") }
        let limited = FixedTempoRefill(firstRemaining: rows, selection: seed, analyze: {
            state.analyzed.append($0.ref)
            return nil
        }) { _ in [] }
        let result = await limited.initial(stillCurrent: { true }, eligible: { _ in true }, prepare: { _ in true })
        XCTAssertEqual(result, [])
        XCTAssertEqual(state.analyzed.count, 12)
        let one = analysis("sc:1")
        let refill = FixedTempoRefill(firstRemaining: [rows[0]], selection: seed, analyze: { _ in one }) { _ in [] }
        let search = try XCTUnwrap(refill.startSearch(left: 1, stillCurrent: { state.live }, eligible: { _ in true }) { _ in true })
        await search.value
        state.live = false
        XCTAssertTrue(refill.takeReady(left: 1) { _ in true }.isEmpty)
    }
}
