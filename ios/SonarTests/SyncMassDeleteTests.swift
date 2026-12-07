import XCTest
@testable import Sonar

/// Защита от массового удаления на телефоне: хранилище разом «потеряло» много лайков — это не выбор человека,
/// удаления в журнал не пишутся (как на сервере `sync.MASS_DELETE_*`, только `like`), а лайки возвращаются в хранилище
/// из журнала. Явное «Отправить на сервер» и `SyncEngine.allowMassDelete()` (10 минут) разрешают.

@MainActor
private final class ValueAdapter: SyncAdapter {
    let types: Set<String>
    var values: [String: JSONValue] = [:]

    init(type: String) { types = [type] }

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        Dictionary(uniqueKeysWithValues: values.map { (SyncKey(types.first ?? "", $0.key), $0.value) })
    }

    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool {
        values[change.key] = change.value.isNull ? nil : change.value
        return true
    }
}

/// Транспорт, который запоминает флаг `allowMassDelete` каждого push и сколько в нём удалений.
private actor FlagTransport: SyncTransport {
    private(set) var flags: [Bool] = []
    private(set) var deletions = 0

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        try await push(ops, allowMassDelete: false)
    }

    func push(_ ops: [SyncOp], allowMassDelete: Bool) async throws -> SyncPushReply {
        flags.append(allowMassDelete)
        deletions += ops.filter { $0.value.isNull }.count
        return SyncPushReply(applied: ops.map(\.opId))
    }

    func pull(since: Int) async throws -> SyncPullReply { SyncPullReply(rev: 0, changes: []) }
    func plays(_ plays: [PlayUpload]) async throws -> Int { 0 }
    func snapshot() async throws -> SyncPullReply { SyncPullReply(rev: 0, changes: []) }
}

private func rows(_ type: String, _ range: Range<Int>) -> [SyncKey: JSONValue] {
    Dictionary(uniqueKeysWithValues: range.map { (SyncKey(type, "k\($0)"), JSONValue.object(["n": .int($0)])) })
}

private func merged(_ parts: [SyncKey: JSONValue]...) -> [SyncKey: JSONValue] {
    parts.reduce(into: [:]) { $0.merge($1) { a, _ in a } }
}

/// Журнал, где все `types`-строки из `snapshot` уже отправлены.
private func settled(_ snapshot: [SyncKey: JSONValue], types: Set<String>) -> SyncJournal {
    var journal = SyncJournal()
    journal.record(snapshot, types: types, now: 1)
    journal.markPushed(journal.rev)
    return journal
}

private func deletions(_ journal: SyncJournal) -> Int {
    journal.pendingOps(deviceId: "d", limit: 10_000).ops.filter { $0.value.isNull }.count
}

final class SyncMassDeleteJournalTests: XCTestCase {
    func testMassDisappearanceIsNotRecorded() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        let changed = journal.record(rows("like", 60..<100), types: ["like"], now: 2)
        XCTAssertEqual(changed, 0)
        XCTAssertTrue(journal.pendingOps(deviceId: "d", limit: 10_000).ops.isEmpty, "удаления не поставлены в очередь")
        XCTAssertEqual(journal.value("like", "k0"), .object(["n": .int(0)]), "строки журнала остались как были")
    }

    func testReconcileReportsSkippedType() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        let result = journal.reconcile(rows("like", 60..<100), types: ["like"], now: 2)
        XCTAssertEqual(result.changed, 0)
        XCTAssertEqual(result.skipped, ["like": 60])
    }

    func testFewDeletionsStayLikeBefore() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        let changed = journal.record(rows("like", 3..<100), types: ["like"], now: 2)
        XCTAssertEqual(changed, 3)
        XCTAssertEqual(deletions(journal), 3)
        XCTAssertTrue(journal.value("like", "k0")?.isNull == true)
    }

    func testExactlyMinimumIsStillDeleted() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        // 50 из 100: доля больше 20 %, но не больше `massDeleteMin`
        XCTAssertEqual(journal.record(rows("like", 50..<100), types: ["like"], now: 2), 50)
        XCTAssertEqual(deletions(journal), 50)
    }

    func testLargeLibraryBelowShareIsDeleted() {
        // 60 из 1000 — больше минимума, но меньше 20 %: обычная чистка
        var journal = settled(rows("like", 0..<1000), types: ["like"])
        XCTAssertEqual(journal.record(rows("like", 60..<1000), types: ["like"], now: 2), 60)
        XCTAssertEqual(deletions(journal), 60)
    }

    func testAllowMassDeleteRecordsEverything() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        let changed = journal.record(rows("like", 60..<100), types: ["like"], now: 2, allowMassDelete: true)
        XCTAssertEqual(changed, 60)
        XCTAssertEqual(deletions(journal), 60)
        XCTAssertEqual(journal.reconcile([:], types: ["like"], now: 3, allowMassDelete: true).skipped, [:])
    }

    func testOnlyLikesAreProtected() {
        // лайков пропало 60 из 100 — блок; элементов плейлиста 80 из 100 — как обычно, у них защиты нет
        let types: Set<String> = ["like", "playlist_item"]
        var journal = settled(merged(rows("like", 0..<100), rows("playlist_item", 0..<100)), types: types)
        let result = journal.reconcile(merged(rows("like", 60..<100), rows("playlist_item", 80..<100)), types: types, now: 2)
        XCTAssertEqual(result.skipped, ["like": 60])
        XCTAssertEqual(result.changed, 80)
        XCTAssertEqual(result.blocked.count, 60)
        XCTAssertTrue(result.blocked.allSatisfy { $0.type == "like" })
        let ops = journal.pendingOps(deviceId: "d", limit: 10_000).ops
        XCTAssertEqual(ops.filter { $0.type == "playlist_item" && $0.value.isNull }.count, 80)
        XCTAssertEqual(ops.filter { $0.type == "like" }.count, 0)
    }

    func testMassDisappearanceOfOtherTypesIsRecorded() {
        var journal = settled(rows("setting", 0..<100), types: ["setting"])
        let result = journal.reconcile([:], types: ["setting"], now: 2)
        XCTAssertEqual(result.changed, 100)
        XCTAssertEqual(result.skipped, [:])
        XCTAssertEqual(result.blocked, [])
    }

    func testForeignRowsDoNotCount() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        for i in 0 ..< 80 { journal.store(SyncKey("like", "far\(i)"), value: .object(["n": .int(i)]), foreign: true, now: 1) }
        // 3 пропали — чужие строки не в счёте и не превращаются в удаление
        XCTAssertEqual(journal.record(rows("like", 3..<100), types: ["like"], now: 2), 3)
    }
}

/// Время движка, которое тест двигает сам. Без `@MainActor`: `private let clock = TestClock()` в `@MainActor`-тесте
/// иначе — изолированное значение по умолчанию (SE-0411) в неизолированном контексте `XCTestCase`.
private final class TestClock {
    var ms: Int64 = 1_800_000_000_000
}

/// Сервер, который подтвердил всё, но на pull возвращает живой лайк с большим `rev` (кто-то вернул его с другого устройства).
private actor ResurrectingTransport: SyncTransport {
    let revived: SyncChange
    init(revived: SyncChange) { self.revived = revived }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply { SyncPushReply(applied: ops.map(\.opId)) }
    func pull(since: Int) async throws -> SyncPullReply { SyncPullReply(rev: revived.rev, changes: [revived]) }
    func plays(_ plays: [PlayUpload]) async throws -> Int { 0 }
    func snapshot() async throws -> SyncPullReply { SyncPullReply(rev: 0, changes: []) }
}

@MainActor
final class SyncMassDeleteEngineTests: XCTestCase {
    private let clock = TestClock()

    private func makeEngine(_ adapter: SyncAdapter) -> SyncEngine {
        SyncEngine(deviceId: "dev", adapters: [adapter], now: { [clock] in clock.ms })
    }

    private func values(_ range: Range<Int>) -> [String: JSONValue] {
        Dictionary(uniqueKeysWithValues: range.map { ("k\($0)", JSONValue.int($0)) })
    }

    // (а) лайки возвращаются в хранилище, дальше одиночные удаления уходят
    func testBlockedLikesComeBackToStoreAndNextSingleUnlikeIsSent() async throws {
        let library = LibraryStore(file: tempDirectory().appendingPathComponent("library.json"))
        let engine = makeEngine(LikesSyncAdapter(library: library, now: { 1_800_000_000_000 }))
        for i in (0 ..< 100).reversed() { library.toggleLike(makeTrack("sc:\(i)", "A")) }
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)

        library.removeLiked(Set((0 ..< 60).map { "sc:\($0)" })) // «загрузилось неполным»
        XCTAssertEqual(library.liked.count, 40)
        let report = try await engine.syncOnce(server)
        XCTAssertEqual(report.pushed, 0)
        let sent = await server.deletions
        XCTAssertEqual(sent, 0, "массовое удаление не ушло")
        XCTAssertEqual(library.liked.count, 100, "лайки вернулись в хранилище из журнала")
        XCTAssertEqual(engine.scan(), 0, "журнал и хранилище снова совпадают — следующий scan пропажи не видит")
        let flags = await server.flags
        XCTAssertFalse(flags.contains(true), "обычный обмен флаг не шлёт")

        library.toggleLike(makeTrack("sc:5", "A")) // одиночное снятие
        _ = try await engine.syncOnce(server)
        let after = await server.deletions
        XCTAssertEqual(after, 1, "защита разовая: одиночное удаление лайка ушло")
        XCTAssertEqual(library.liked.count, 99)
    }

    // (а-2) заблокированные лайки возвращаются одним вызовом `applySynced` — одна запись базы, не по штуке
    func testBlockedLikesComeBackInSingleStoreWrite() async throws {
        let library = LibraryStore(file: tempDirectory().appendingPathComponent("library.json"))
        let engine = makeEngine(LikesSyncAdapter(library: library, now: { 1_800_000_000_000 }))
        for i in (0 ..< 100).reversed() { library.toggleLike(makeTrack("sc:\(i)", "A")) }
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        let before = library.liked.map(\.ref)

        library.removeLiked(Set((0 ..< 60).map { "sc:\($0)" }))
        var writes = 0
        library.onChange = { writes += 1 } // каждое `applySynced` = один `save()` = один вызов
        _ = try await engine.syncOnce(server)
        library.onChange = nil
        XCTAssertEqual(writes, 1, "60 лайков вернулись одной записью хранилища")
        XCTAssertEqual(Set(library.liked.map(\.ref)), Set(before), "вернулись все")
        XCTAssertEqual(library.liked.map(\.ref), before, "и в прежнем порядке")
    }

    // (б) защита — только у like
    func testMassDeleteOfPlaylistItemsIsSentWithoutBlock() async throws {
        let adapter = ValueAdapter(type: "playlist_item")
        adapter.values = values(0 ..< 100)
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        adapter.values = values(80 ..< 100) // удалили плейлист на 80 треков
        let report = try await engine.syncOnce(server)
        XCTAssertEqual(report.pushed, 80)
        let sent = await server.deletions
        XCTAssertEqual(sent, 80)
        XCTAssertEqual(adapter.values.count, 20, "ничего не возвращалось")
    }

    // (в) явное массовое действие: окно 10 минут
    func testAllowMassDeleteOpensTenMinuteWindow() async throws {
        let adapter = ValueAdapter(type: "like")
        adapter.values = values(0 ..< 100)
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)

        engine.allowMassDelete()
        adapter.values = values(60 ..< 100)
        clock.ms += 9 * 60 * 1000 // окно ещё открыто
        _ = try await engine.syncOnce(server)
        var sent = await server.deletions
        XCTAssertEqual(sent, 60, "в окне удаления лайков ушли")
        var flags = await server.flags
        XCTAssertEqual(flags.last, true, "push в окне несёт allow_mass_delete")

        // после окна — снова блок
        clock.ms += 2 * 60 * 1000
        adapter.values = values(60 ..< 160)
        _ = try await engine.syncOnce(server)
        adapter.values = values(120 ..< 160)
        _ = try await engine.syncOnce(server)
        sent = await server.deletions
        XCTAssertEqual(sent, 60, "после окна массовое удаление снова не уходит")
        XCTAssertEqual(adapter.values.count, 100, "и лайки вернулись")
        flags = await server.flags
        XCTAssertEqual(flags.last, false)
    }

    // (г) сервер подтвердил удаление, но на pull вернул живой лайк с большим rev — он снова в хранилище
    func testServerReturningLiveLikeAfterConfirmedDeleteLandsInStore() async throws {
        let library = LibraryStore(file: tempDirectory().appendingPathComponent("library.json"))
        let engine = makeEngine(LikesSyncAdapter(library: library, now: { 1_800_000_000_000 }))
        let track = makeTrack("sc:1", "A")
        library.toggleLike(track)
        _ = try await engine.syncOnce(FlagTransport())
        library.toggleLike(track) // снят
        XCTAssertFalse(library.isLiked(track))

        let value = JSONValue.object(["kind": .string("track"), "added_at": .int(1_800_000_000), "track": .encode(track)])
        let revived = SyncChange(type: "like", key: "sc:1", value: value, rev: 1000)
        _ = try await engine.syncOnce(ResurrectingTransport(revived: revived))
        XCTAssertTrue(library.isLiked(track), "живой лайк с большим rev победил подтверждённое удаление")
    }

    func testScanKeepsDeletionsBackWhenStoreLooksIncomplete() async throws {
        let adapter = ValueAdapter(type: "like")
        adapter.values = values(0 ..< 100)
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        adapter.values = values(60 ..< 100) // «загрузилось неполным»
        let report = try await engine.syncOnce(server)
        XCTAssertEqual(report.pushed, 0)
        let sent = await server.deletions
        XCTAssertEqual(sent, 0, "массовое удаление не ушло")
        let flags = await server.flags
        XCTAssertFalse(flags.contains(true), "обычный обмен флаг не шлёт")
    }

    func testSendAllAllowsMassDeleteAndSendsFlag() async throws {
        let adapter = ValueAdapter(type: "like")
        adapter.values = values(0 ..< 100)
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        adapter.values = values(60 ..< 100)
        _ = try await engine.sendAll(server)
        let sent = await server.deletions
        XCTAssertEqual(sent, 60, "человек сам велел — удаления ушли")
        let flags = await server.flags
        XCTAssertEqual(flags.last, true, "push «Отправить на сервер» несёт allow_mass_delete")
    }

    func testChunksReserveRoomForMassDeleteFlag() throws {
        // тело с флагом: `{"ops":[` + `]}` + `,"allow_mass_delete":true` — запас обязан покрывать эту часть
        struct Body: Encodable {
            var ops: [SyncOp]
            var allowMassDelete = true
            enum CodingKeys: String, CodingKey { case ops; case allowMassDelete = "allow_mass_delete" }
        }
        let envelope = try APIClient.encoder.encode(Body(ops: [])).count
        XCTAssertGreaterThanOrEqual(SyncEngine.pushEnvelopeBytes, envelope, "запас не короче служебной части тела с флагом")

        // операции одного размера, лимит подобран так, что при старом запасе 16 пачка из 10 штук даёт тело на 18 байт
        // больше лимита, а с нынешним запасом — укладывается
        let ops = (100 ..< 150).map { SyncOp(opId: "d:like:k\($0):\($0)", type: "like", key: "k\($0)", value: .null, clientTs: 1, rev: $0) }
        let size = try APIClient.encoder.encode(ops[0]).count + 1
        let limit = 16 + 10 * size
        let parts = SyncEngine.chunks(ops, maxBytes: limit)
        XCTAssertGreaterThan(parts.count, 1)
        for part in parts {
            XCTAssertLessThanOrEqual(try APIClient.encoder.encode(Body(ops: part)).count, limit)
        }
    }
}

final class SyncMassDeleteTransportTests: XCTestCase {
    private let base = URL(string: "https://try-sonar.ru/api")!

    private func body(allow: Bool) async throws -> [String: Any] {
        let captured = Captured()
        let fetch: APIClient.Fetch = { request in
            captured.set(request.httpBody ?? Data())
            return (Data(#"{"applied":["a"]}"#.utf8), 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: base, token: "t", fetch: fetch))
        let op = SyncOp(opId: "a", type: "like", key: "sc:1", value: .null, clientTs: 1, rev: 1)
        _ = try await transport.push([op], allowMassDelete: allow)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: captured.data) as? [String: Any])
    }

    func testHTTPPushWritesFlagOnlyWhenAsked() async throws {
        let plain = try await body(allow: false)
        XCTAssertNil(plain["allow_mass_delete"], "обычный push поля не пишет")
        let explicit = try await body(allow: true)
        XCTAssertEqual(explicit["allow_mass_delete"] as? Bool, true)
    }
}

private final class Captured: @unchecked Sendable {
    private let lock = NSLock()
    private var stored = Data()
    func set(_ data: Data) { lock.lock(); stored = data; lock.unlock() }
    var data: Data { lock.lock(); defer { lock.unlock() }; return stored }
}
