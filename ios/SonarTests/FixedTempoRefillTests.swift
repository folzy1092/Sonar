import XCTest
@testable import Sonar

@MainActor
private final class TempoRefillGate {
    private var opened = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        if opened { return }
        await withCheckedContinuation { waiters.append($0) }
    }

    func open() {
        opened = true
        let previous = waiters
        waiters = []
        previous.forEach { $0.resume() }
    }
}

@MainActor
private final class TempoRefillFixture {
    var calls = 0
    var checks = 0
    var now: TimeInterval = 100
}

@MainActor
final class FixedTempoRefillTests: XCTestCase {
    private func tracks(_ range: ClosedRange<Int>) -> [Track] {
        range.map { makeTrack("sc:\($0)", "A\($0)") }
    }

    func testSpareCandidatesPrecedeNetworkAndTrackDoesNotRepeat() async throws {
        let fixture = TempoRefillFixture()
        let next = tracks(2 ... 4)
        let refill = FixedTempoRefill(firstRemaining: tracks(1 ... 2)) { _ in
            fixture.calls += 1
            return next
        }
        XCTAssertNil(refill.startSearch(left: 3, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        let first = try XCTUnwrap(refill.startSearch(left: 2, stillCurrent: { true }, eligible: { _ in true }) {
            $0.ref == "sc:2"
        })
        await first.value
        XCTAssertEqual(refill.takeReady(left: 2) { _ in true }.map(\.ref), ["sc:2"])
        XCTAssertEqual(fixture.calls, 0)
        let second = try XCTUnwrap(refill.startSearch(left: 1, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        await second.value
        XCTAssertEqual(refill.takeReady(left: 1) { _ in true }.map(\.ref), ["sc:3", "sc:4"])
        XCTAssertEqual(fixture.calls, 1)
    }

    func testCancellationDiscardsLateAnswerAndOwnerCannotReuseBuffer() async throws {
        let asked = TempoRefillGate(), reply = TempoRefillGate()
        let available = tracks(1 ... 2)
        let refill = FixedTempoRefill(firstRemaining: []) { _ in
            asked.open()
            await reply.wait() // как поздний callback каталога, не прерывается по Task.cancel()
            return available
        }
        let old = try XCTUnwrap(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        await asked.wait()
        refill.cancel()
        reply.open()
        await old.value
        XCTAssertTrue(refill.takeReady(left: 0) { _ in true }.isEmpty)
        XCTAssertNil(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
    }

    func testBudgetExposesPartialResultWithoutStartingAnotherProviderCall() async throws {
        let budget = TempoRefillGate(), asked = TempoRefillGate(), reply = TempoRefillGate()
        let refill = FixedTempoRefill(firstRemaining: tracks(1 ... 3), waitBudget: { await budget.wait() }) { _ in [] }
        let work = try XCTUnwrap(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) {
            if $0.ref == "sc:2" {
                asked.open()
                await reply.wait()
            }
            return true
        })
        let deadline = try XCTUnwrap(refill.deadline)
        await asked.wait()
        budget.open()
        await deadline.value
        XCTAssertFalse(refill.isSearching)
        XCTAssertEqual(refill.takeReady(left: 0) { _ in true }.map(\.ref), ["sc:1"])
        XCTAssertNil(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        reply.open()
        await work.value
        XCTAssertTrue(refill.takeReady(left: 0) { _ in true }.isEmpty)
    }

    func testTenMatchesKeepTheSeedCharacterAtNaturalSpeed() async throws {
        for beat in [0.12, 0.88] {
            func profile(_ bpm: Double, _ weight: Double) throws -> TempoSound {
                var a = BlendFixtures.track("sc:seed", bpm: bpm)
                a.bars = BlendBars(energy: [0.7], low: [weight], mid: [1-weight], onsets: [weight])
                return try XCTUnwrap(TempoSound(a))
            }
            let seed = try profile(145, beat)
            var current = try profile(151, beat)
            let refill = FixedTempoRefill(firstRemaining: tracks(1 ... 12)) { _ in [] }
            var heard = Set<String>()
            for i in 0 ..< 10 {
                let candidate = try profile(155 + Double(i % 2), beat)
                XCTAssertNil(seed.rank(try profile(145, 1-beat), current: current))
                XCTAssertNil(seed.rank(try profile(75, beat), current: current))
                XCTAssertNotNil(seed.rank(try profile(0, beat), current: current))
                let latest = current
                let task = try XCTUnwrap(refill.startSearch(left: 2, stillCurrent: { true }, eligible: { _ in true }) { _ in
                    seed.rank(candidate, current: latest) != nil
                })
                await task.value
                let match = try XCTUnwrap(refill.takeReady(left: 2) { _ in true }.first)
                XCTAssertTrue(heard.insert(match.ref).inserted)
                current = candidate
            }
        }
    }

    func testSparsePoolCapsWorkAndBacksOffAndCommitRechecksEligibility() async throws {
        let fixture = TempoRefillFixture()
        let pool = tracks(1 ... 10)
        let refill = FixedTempoRefill(firstRemaining: [], clock: { fixture.now }) { _ in pool }
        let sparse = try XCTUnwrap(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in
            fixture.checks += 1
            return false
        })
        await sparse.value
        XCTAssertEqual(fixture.checks, 8)
        fixture.now = 119
        XCTAssertNil(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        fixture.now = 120
        let retry = try XCTUnwrap(refill.startSearch(left: 0, stillCurrent: { true }, eligible: { _ in true }) { _ in true })
        await retry.value
        XCTAssertEqual(refill.takeReady(left: 0) { $0.ref != "sc:9" }.map(\.ref), ["sc:10"])
    }
}
