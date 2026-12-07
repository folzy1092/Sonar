import XCTest
@testable import Sonar

/// Защита от массового удаления на телефоне: хранилище разом «потеряло» много строк — это не выбор человека,
/// удаления в журнал не пишутся (как на сервере `sync.MASS_DELETE_*`). Явное «Отправить на сервер» разрешает.

@MainActor
private final class SettingsAdapter: SyncAdapter {
    let types: Set<String> = ["setting"]
    var values: [String: JSONValue] = [:]

    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] {
        Dictionary(uniqueKeysWithValues: values.map { (SyncKey("setting", $0.key), $0.value) })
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

    func testThresholdIsCountedPerType() {
        // лайков пропало 60 из 100 (60 %) — блок; элементов плейлистов 60 из 400 (15 %) — как обычно.
        // Общий счёт (120 из 500) заблокировал бы оба типа.
        let types: Set<String> = ["like", "playlist_item"]
        var journal = settled(merged(rows("like", 0..<100), rows("playlist_item", 0..<400)), types: types)
        let result = journal.reconcile(merged(rows("like", 60..<100), rows("playlist_item", 60..<400)), types: types, now: 2)
        XCTAssertEqual(result.skipped, ["like": 60])
        XCTAssertEqual(result.changed, 60)
        let ops = journal.pendingOps(deviceId: "d", limit: 10_000).ops
        XCTAssertEqual(ops.filter { $0.type == "playlist_item" && $0.value.isNull }.count, 60)
        XCTAssertEqual(ops.filter { $0.type == "like" }.count, 0)
    }

    func testForeignRowsDoNotCount() {
        var journal = settled(rows("like", 0..<100), types: ["like"])
        for i in 0 ..< 80 { journal.store(SyncKey("like", "far\(i)"), value: .object(["n": .int(i)]), foreign: true, now: 1) }
        // 3 пропали — чужие строки не в счёте и не превращаются в удаление
        XCTAssertEqual(journal.record(rows("like", 3..<100), types: ["like"], now: 2), 3)
    }
}

@MainActor
final class SyncMassDeleteEngineTests: XCTestCase {
    private func makeEngine(_ adapter: SettingsAdapter) -> SyncEngine {
        SyncEngine(deviceId: "dev", adapters: [adapter], now: { 1_800_000_000_000 })
    }

    func testScanKeepsDeletionsBackWhenStoreLooksIncomplete() async throws {
        let adapter = SettingsAdapter()
        adapter.values = Dictionary(uniqueKeysWithValues: (0 ..< 100).map { ("k\($0)", JSONValue.int($0)) })
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        adapter.values = Dictionary(uniqueKeysWithValues: (60 ..< 100).map { ("k\($0)", JSONValue.int($0)) }) // «загрузилось неполным»
        let report = try await engine.syncOnce(server)
        XCTAssertEqual(report.pushed, 0)
        let sent = await server.deletions
        XCTAssertEqual(sent, 0, "массовое удаление не ушло")
        let flags = await server.flags
        XCTAssertFalse(flags.contains(true), "обычный обмен флаг не шлёт")
    }

    func testSendAllAllowsMassDeleteAndSendsFlag() async throws {
        let adapter = SettingsAdapter()
        adapter.values = Dictionary(uniqueKeysWithValues: (0 ..< 100).map { ("k\($0)", JSONValue.int($0)) })
        let engine = makeEngine(adapter)
        let server = FlagTransport()
        _ = try await engine.syncOnce(server)
        adapter.values = Dictionary(uniqueKeysWithValues: (60 ..< 100).map { ("k\($0)", JSONValue.int($0)) })
        _ = try await engine.sendAll(server)
        let sent = await server.deletions
        XCTAssertEqual(sent, 60, "человек сам велел — удаления ушли")
        let flags = await server.flags
        XCTAssertEqual(flags.last, true, "push «Отправить на сервер» несёт allow_mass_delete")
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
