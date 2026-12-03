import XCTest
@testable import Sonar

/// Журнал волны в синке (`wave_event`) и «Отправить всё / Получить всё» (`SyncEngine.sendAll` / `takeAll`).
@MainActor
final class WaveEventsTests: XCTestCase {
    private let day = WaveEventLog.dayMs
    private var clock: Int64 = 1_800_000_000_000

    private func makeLog() -> WaveEventLog {
        WaveEventLog(file: tempDirectory().appendingPathComponent("wave_events.json"), deviceId: { "phone" },
                     now: { [unowned self] in self.clock })
    }

    private func engine(_ id: String, library: LibraryStore, log: WaveEventLog) -> SyncEngine {
        SyncEngine(deviceId: id,
                   adapters: [LikesSyncAdapter(library: library, now: { [unowned self] in self.clock }),
                              WaveEventSyncAdapter(log: log)],
                   file: tempDirectory().appendingPathComponent("sync.json"),
                   now: { [unowned self] in self.clock })
    }

    private func library() -> LibraryStore {
        LibraryStore(file: tempDirectory().appendingPathComponent("library.json"))
    }

    func testServedFinishAndReload() throws {
        let file = tempDirectory().appendingPathComponent("wave_events.json")
        let log = WaveEventLog(file: file, deviceId: { "phone" }, now: { [unowned self] in self.clock })
        var changes = 0
        log.onChange = { changes += 1 }
        log.served(sessionId: "s1", mode: "calm", items: [(makeTrack("sc:1", "Артист"), "similar", "sc:0"),
                                                          (makeTrack("ym:2", "B"), "liked", nil)])
        clock += 5000
        log.finish(sessionId: "s1", ref: "sc:1", reward: -0.6, listenedMs: 4200)
        log.finish(sessionId: "other", ref: "ym:2", reward: 1, listenedMs: 1) // чужая сессия — мимо

        XCTAssertEqual(changes, 2)
        let first = try XCTUnwrap(log.events.first { $0.ref == "sc:1" })
        XCTAssertEqual(first.artist, "артист")
        XCTAssertEqual(first.seedRef, "sc:0")
        XCTAssertEqual(first.reward, -0.6)
        XCTAssertEqual(first.listenedMs, 4200)
        XCTAssertEqual(first.endedAt, clock)
        XCTAssertNil(log.events.first { $0.ref == "ym:2" }?.endedAt)
        XCTAssertTrue(first.id.hasPrefix("we_"))

        let again = WaveEventLog(file: file, deviceId: { "phone" }, now: { [unowned self] in self.clock })
        XCTAssertEqual(again.events, log.events, "переживает перезапуск")
    }

    func testOldEventsArePrunedAndNotAccepted() {
        let log = makeLog()
        log.served(sessionId: "s", mode: "own", items: [(makeTrack("sc:1", "A"), "seed", nil)])
        clock += (WaveEventLog.keepDays + 1) * day
        log.merge(WaveEvent(id: "we_old", deviceId: "pc", sessionId: "x", ref: "sc:9", artist: "z", mode: "own",
                            source: "similar", seedRef: nil, servedAt: clock - (WaveEventLog.keepDays + 2) * day))
        XCTAssertTrue(log.events.contains { $0.ref == "sc:1" }, "подрезается при записи / запуске, не при чтении")
        XCTAssertFalse(log.events.contains { $0.id == "we_old" }, "старое с ПК не принимаем")
        log.served(sessionId: "s2", mode: "own", items: [(makeTrack("sc:2", "A"), "seed", nil)])
        XCTAssertEqual(log.events.map(\.ref), ["sc:2"])
    }

    func testMergeKeepsOwnOutcome() {
        let log = makeLog()
        let base = WaveEvent(id: "we_1", deviceId: "pc", sessionId: "s", ref: "sc:1", artist: "a", mode: "own",
                             source: "similar", seedRef: nil, servedAt: clock)
        log.merge(base)
        var finished = base
        finished.reward = 1; finished.listenedMs = 9000; finished.endedAt = clock + 9000
        log.merge(finished)
        var other = base
        other.reward = -1; other.endedAt = clock + 1
        log.merge(other)
        XCTAssertEqual(log.events.count, 1)
        XCTAssertEqual(log.events[0].reward, 1, "исход уже есть — не перезаписываем, как COALESCE на ПК")
    }

    func testEventsTravelToOtherDevice() async throws {
        let server = MemorySyncServer()
        let logA = makeLog(), logB = makeLog()
        let a = engine("a", library: library(), log: logA), b = engine("b", library: library(), log: logB)
        logA.served(sessionId: "s", mode: "night", items: [(makeTrack("sc:1", "A"), "similar", "sc:0")])
        logA.finish(sessionId: "s", ref: "sc:1", reward: 1, listenedMs: 180_000)
        _ = try await a.syncOnce(server)
        _ = try await b.syncOnce(server)
        XCTAssertEqual(logB.events.map(\.ref), ["sc:1"])
        XCTAssertEqual(logB.events.first?.mode, "night")
        XCTAssertEqual(logB.events.first?.listenedMs, 180_000)
        let stored = await server.value("wave_event", logA.events[0].id)
        let value = try XCTUnwrap(stored)
        XCTAssertEqual(value["device_id"].string, "phone")
        XCTAssertEqual(value["seed_ref"].string, "sc:0")
        XCTAssertTrue(value["id"].isNull, "id — ключ, в значении его нет (как у ПК)")
    }

    func testExpiredRowLeavesJournalWithoutDeletion() async throws {
        let server = MemorySyncServer()
        let log = makeLog()
        let a = engine("a", library: library(), log: log)
        log.served(sessionId: "s", mode: "own", items: [(makeTrack("sc:1", "A"), "seed", nil)])
        _ = try await a.syncOnce(server)
        let id = log.events[0].id
        clock += (WaveEventLog.keepDays + 1) * day
        let report = try await a.syncOnce(server)
        XCTAssertEqual(report.pushed, 0, "старое уходит из журнала молча, без удаления на сервере")
        XCTAssertNil(a.journal.value("wave_event", id))
        let kept = await server.value("wave_event", id)
        XCTAssertNotNil(kept, "на ПК своя глубина — 180 дней")
    }

    func testSendAllMakesServerLikePhoneButKeepsForeignRows() async throws {
        let server = MemorySyncServer()
        let libA = library(), libB = library()
        let a = engine("a", library: libA, log: makeLog()), b = engine("b", library: libB, log: makeLog())
        libB.toggleLike(makeTrack("sc:x", "X"))
        _ = try await b.syncOnce(server)
        _ = try await server.push([SyncOp(opId: "pc:playlist:pl_1:1", type: "playlist", key: "pl_1",
                                          value: .object(["name": .string("ночь")]), clientTs: 1, rev: 1)])
        _ = try await a.syncOnce(server)
        libA.toggleLike(makeTrack("sc:x", "X")) // убрал на телефоне, но обычный синк ещё не прошёл
        libA.toggleLike(makeTrack("sc:y", "Y"))
        // лайк, который телефон ни разу не тянул (поставили на ПК после последнего обмена), — остаётся
        _ = try await server.push([SyncOp(opId: "pc:like:sc:w:1", type: "like", key: "sc:w",
                                          value: .object(["kind": .string("track"), "track": .encode(makeTrack("sc:w", "W"))]),
                                          clientTs: 2, rev: 2)])

        clock += 1000
        _ = try await a.sendAll(server)

        let x = await server.value("like", "sc:x"), y = await server.value("like", "sc:y")
        let w = await server.value("like", "sc:w")
        let playlist = await server.value("playlist", "pl_1")
        XCTAssertEqual(x?.isNull, true, "чего нет на телефоне — удалено на сервере")
        XCTAssertEqual(w?.isNull, false, "чего телефон не видел — не трогаем")
        XCTAssertNotNil(y.flatMap { $0.isNull ? nil : $0 })
        XCTAssertEqual(playlist?["name"].string, "ночь", "чужой тип не трогаем")
        _ = try await b.syncOnce(server)
        XCTAssertEqual(Set(libB.liked.map(\.ref)), ["sc:y", "sc:w"])
    }

    func testTakeAllDropsPendingAndLocalOnlyRows() async throws {
        let server = MemorySyncServer()
        let libA = library(), libB = library()
        let a = engine("a", library: libA, log: makeLog()), b = engine("b", library: libB, log: makeLog())
        libA.toggleLike(makeTrack("sc:old", "O"))
        _ = try await a.syncOnce(server)
        libB.toggleLike(makeTrack("sc:x", "X"))
        _ = try await b.syncOnce(server)
        _ = try await b.syncOnce(server)
        libB.toggleLike(makeTrack("sc:old", "O")) // убрал на другом устройстве
        _ = try await b.syncOnce(server)
        libA.toggleLike(makeTrack("sc:z", "Z")) // неотправленное на телефоне

        _ = try await a.takeAll(server)
        XCTAssertEqual(Set(libA.liked.map(\.ref)), ["sc:x"])
        let report = try await a.syncOnce(server)
        XCTAssertEqual(report.pushed, 0, "после «Получить» отправлять нечего")
        let z = await server.value("like", "sc:z")
        XCTAssertNil(z)
    }
}
