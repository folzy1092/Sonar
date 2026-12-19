import XCTest
@testable import Sonar

// Управляемый ответ сервиса: игнорирует Task.cancel(), как поздний ответ провайдера.
// Ни таймеров, ни предположений о том, какая задача успела первой.
@MainActor
private final class ReplyGate {
    private var open = false
    private var waiting: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        if open { return }
        await withCheckedContinuation { waiting.append($0) }
    }
    func signal() {
        open = true
        let all = waiting; waiting = []
        all.forEach { $0.resume() }
    }
}

@MainActor
final class PlaybackModeStartTests: XCTestCase {
    private final class PlayerState {
        var queue = ["исходная"]
        var notice: String?
        var cancelled: [String] = []
    }

    private func permutation(old: PlaybackModeStart.Kind, new: PlaybackModeStart.Kind, fails: Bool) async {
        let owner = PlaybackModeStart(), player = PlayerState()
        let oldPending = ReplyGate(), oldDone = ReplyGate(), releaseOld = ReplyGate()
        let newPending = ReplyGate(), newDone = ReplyGate(), releaseNew = ReplyGate()
        owner.begin(old) { t in
            oldPending.signal(); await releaseOld.wait()
            if Task.isCancelled { player.cancelled.append("старый") }
            if owner.finish(t) {
                player.queue = ["старый"]
                player.notice = "устарело"
            }
            oldDone.signal()
        }
        await oldPending.wait()
        owner.begin(new) { t in
            newPending.signal(); await releaseNew.wait()
            if owner.finish(t) {
                if fails { player.notice = "сбой нового" }
                else { player.queue = ["новый"]; player.notice = "готово" }
            }
            newDone.signal()
        }
        await newPending.wait()
        XCTAssertEqual(player.queue, ["исходная"])
        releaseNew.signal(); await newDone.wait()
        releaseOld.signal(); await oldDone.wait()
        XCTAssertEqual(player.queue, fails ? ["исходная"] : ["новый"])
        XCTAssertEqual(player.notice, fails ? "сбой нового" : "готово")
        XCTAssertEqual(player.cancelled, ["старый"])
    }

    func testLateMixCannotReplaceTempo() async { await permutation(old: .wave, new: .tempo, fails: false) }
    func testLateTempoCannotReplaceMix() async { await permutation(old: .tempo, new: .wave, fails: false) }
    func testFailedTempoPreservesPlayingQueueAndLateMixStaysCancelled() async {
        await permutation(old: .wave, new: .tempo, fails: true)
    }
    func testFailedMixPreservesPlayingQueueAndLateTempoStaysCancelled() async {
        await permutation(old: .tempo, new: .wave, fails: true)
    }
    func testStaleCompletionDoesNotCancelNewerPendingStart() async {
        let owner = PlaybackModeStart(), opened = ReplyGate(), oldDone = ReplyGate(), oldReply = ReplyGate()
        let newStarted = ReplyGate(), newReply = ReplyGate(), newDone = ReplyGate()
        owner.begin(.wave) { t in
            opened.signal(); await oldReply.wait()
            XCTAssertFalse(owner.finish(t))
            oldDone.signal()
        }
        await opened.wait()
        owner.begin(.tempo) { t in
            newStarted.signal(); await newReply.wait()
            XCTAssertTrue(owner.owns(t)); XCTAssertFalse(Task.isCancelled)
            newDone.signal()
        }
        await newStarted.wait()
        owner.cancel(.wave)
        oldReply.signal(); await oldDone.wait()
        newReply.signal(); await newDone.wait()
    }
}

// Тот же MyWave, что и у плеера, с задержанным ответом каталога и настоящим журналом в памяти.
@MainActor
final class StagedWaveTests: XCTestCase {
    private func fixture() -> (MyWave, FakeSource, WaveEventLog, Track, Track) {
        let source = FakeSource(), dir = tempDirectory()
        let log = WaveEventLog(file: nil, deviceId: { "fixture" })
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        let history = PlayHistory(file: dir.appendingPathComponent("history.json"))
        let old = makeTrack("sc:old", "Старый"), next = makeTrack("sc:next", "Новый")
        source.similarByRef[old.ref] = (0 ..< 20).map { makeTrack("sc:a\($0)", "A\($0)", plays: 10_000) }
        return (MyWave(source: source, library: library, history: history, log: log, random: { 0 }), source, log, old, next)
    }

    func testFailedStagedWaveDoesNotReplaceActiveSessionOrItsTopUp() async throws {
        let (active, source, log, old, next) = fixture()
        let first = try await active.start(seed: old)
        let activeID = active.sessionId, reasons = active.reasons
        let requested = ReplyGate(), release = ReplyGate()
        source.beforeSimilar = { ref in
            guard ref == next.ref else { return }
            await requested.signal()
            await release.wait()
        }
        let candidate = active.stagingStart()
        let pending = Task { try await candidate.start(seed: next) }
        await requested.wait()
        guard active.session.seed?.ref == old.ref else {
            release.signal()
            _ = await pending.result
            return XCTFail("Подбор сменил сид уже играющей волны")
        }
        XCTAssertEqual(active.sessionId, activeID)
        XCTAssertEqual(active.reasons, reasons)
        let more = await Task { try await active.more() }.result
        release.signal()
        let fresh = try more.get()
        XCTAssertFalse(fresh.isEmpty)
        XCTAssertTrue(Set(fresh.map(\.ref)).isDisjoint(with: first.map(\.ref)))
        do {
            _ = try await pending.value
            XCTFail("У нового сида нет результатов")
        } catch { XCTAssertTrue(error is ServiceError) }
        XCTAssertEqual(active.sessionId, activeID)
        XCTAssertTrue(log.events.allSatisfy { $0.sessionId == activeID })
    }

    func testOnlyCommittedCandidateWritesTheFirstPortionAndSeed() async throws {
        let (active, _, log, old, _) = fixture()
        let candidate = active.stagingStart()
        let tracks = try await candidate.start(seed: old)
        XCTAssertFalse(tracks.isEmpty)
        XCTAssertTrue(log.events.isEmpty)
        candidate.commitStagedStart()
        candidate.commitStagedStart()
        XCTAssertEqual(Set(log.events.map(\.ref)), Set(tracks.map(\.ref)))
        XCTAssertEqual(log.events.filter { $0.source == "seed" }.count, 1)
        XCTAssertTrue(log.events.allSatisfy { $0.sessionId == candidate.sessionId })
        XCTAssertTrue(active.reasons.isEmpty)
    }

    func testObsoleteTopUpDoesNotOfferOrLogItsPortion() async throws {
        let (active, source, log, old, _) = fixture()
        _ = try await active.start(seed: old)
        let served = active.session.served, recorded = log.events.count
        let requested = ReplyGate(), release = ReplyGate()
        source.beforeSimilar = { _ in
            await requested.signal()
            await release.wait()
        }
        let valid = PlayerQueueRevision()
        let pending = Task { try await active.more { valid.current } }
        await requested.wait()
        valid.current = false
        release.signal()
        do {
            _ = try await pending.value
            XCTFail("Порция относится к прежней очереди")
        } catch { XCTAssertTrue(error is CancellationError) }
        XCTAssertEqual(active.session.served, served)
        XCTAssertEqual(log.events.count, recorded)
    }

    private final class PlayerQueueRevision { var current = true }
}
