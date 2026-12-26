import XCTest
@testable import Sonar

/// Перед возвратом результата синтетический транспорт меняет вход на главном потоке.
private actor ListeningTransport: SyncTransport {
    enum Step: Sendable { case push, plays, pull, snapshot }
    private let step: Step?
    private let change: @MainActor @Sendable () -> Void
    private(set) var refs = [String]()

    init(_ step: Step? = nil, change: @escaping @MainActor @Sendable () -> Void = {}) {
        self.step = step
        self.change = change
    }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        if step == .push { await change() }
        return SyncPushReply(applied: ops.map(\.opId))
    }

    func plays(_ plays: [PlayUpload]) async throws -> Int {
        refs += plays.map(\.ref)
        if step == .plays { await change() }
        return plays.count
    }

    func pull(since: Int) async throws -> SyncPullReply {
        if step == .pull { await change() }
        return SyncPullReply(rev: 99, changes: [])
    }

    func snapshot() async throws -> SyncPullReply {
        if step == .snapshot { await change() }
        return SyncPullReply(rev: 99, changes: [])
    }
}

@MainActor
private final class ListeningAdapter: SyncAdapter {
    let types: Set<String> = ["like"]
    func snapshot(journal: SyncJournal) -> [SyncKey: JSONValue] { [SyncKey("like", "sc:a"): .bool(true)] }
    func apply(_ change: SyncChange, journal: SyncJournal) -> Bool { true }
}

@MainActor
private final class ListeningDevice {
    let a = ListeningOwner.account(String(repeating: "a", count: 64))
    let b = ListeningOwner.account(String(repeating: "b", count: 64))
    var owner: ListeningOwner = .guest
    var epoch = 0
    var serverRevision: UInt64 = 0
    let root = tempDirectory()
    lazy var log = PlayLog(file: root.appendingPathComponent("plays.json"), owner: { [unowned self] in self.owner })
    var reads = 0

    func makeEngine() -> SyncEngine {
        SyncEngine(deviceId: "phone", adapters: [ListeningAdapter()], file: root.appendingPathComponent("sync.json"),
                   plays: { [unowned self] since in
                       self.reads += 1
                       return PlayUpload.from(self.log.rows, since: since, now: Date(timeIntervalSince1970: 100_000))
                   },
                   session: { [unowned self] in
                       let stamp = AccountStore.SessionStamp(epoch: self.epoch, serverRevision: self.serverRevision,
                                                             base: URL(string: "https://one.invalid/api"), enabled: true)
                       return ListeningSession(owner: self.owner, stamp: stamp)
                   })
    }

    func listen(_ ref: String, _ seconds: TimeInterval) {
        log.started(makeTrack(ref, "Synthetic"), at: Date(timeIntervalSince1970: seconds), listenedMs: 30_000)
    }
}

@MainActor
final class PlayUploadOwnerTests: XCTestCase {
    func testOwnerCursorSurvivesLogoutAndGuestNeverUploads() async throws {
        let device = ListeningDevice()
        defer { try? FileManager.default.removeItem(at: device.root) }
        try Data(#"{"playsUploadedAt":99999999}"#.utf8).write(to: device.root.appendingPathComponent("sync.json"))
        let engine = device.makeEngine()
        let server = ListeningTransport()
        device.owner = device.a
        device.listen("sc:a", 30)
        _ = try await engine.syncOnce(server)
        XCTAssertEqual(engine.journal.playsCursor(device.a.accountKey), 30_000)
        engine.reset()
        device.owner = .guest
        device.listen("sc:guest", 35)
        let reads = device.reads
        _ = try await engine.syncOnce(server)
        device.owner = .unverified
        _ = try await engine.syncOnce(server)
        XCTAssertEqual(device.reads, reads)
        device.owner = device.b
        device.listen("sc:b", 10)
        _ = try await engine.syncOnce(server)
        engine.reset()
        let restart = device.makeEngine()
        device.owner = device.a
        device.listen("sc:next", 90)
        _ = try await restart.syncOnce(server)
        let sent = await server.refs
        XCTAssertEqual(sent, ["sc:a", "sc:b", "sc:next"])
        XCTAssertEqual(restart.journal.playsCursor(device.b.accountKey), 10_000)
        XCTAssertEqual(restart.journal.playsCursor(device.a.accountKey), 90_000)
    }

    func testExchangeChecksOwnerBeforeLoadingPlaysAndAfterEveryReply() async throws {
        for step in [ListeningTransport.Step.push, .snapshot, .plays, .pull] {
            let device = ListeningDevice()
            defer { try? FileManager.default.removeItem(at: device.root) }
            device.owner = device.b
            device.listen("sc:b", 2)
            device.owner = device.a
            device.listen("sc:a", 3)
            let engine = device.makeEngine()
            let server = ListeningTransport(step) { device.owner = device.b }
            do {
                if step == .snapshot { _ = try await engine.sendAll(server) }
                else { _ = try await engine.syncOnce(server) }
                XCTFail("Должен быть отброшен ответ \(step)")
            } catch is CancellationError {}
            let sent = await server.refs
            XCTAssertEqual(sent, step == .push || step == .snapshot ? [] : ["sc:a"])
            if step == .push || step == .snapshot { XCTAssertEqual(device.reads, 0) }
            XCTAssertEqual(engine.journal.playsCursor(device.a.accountKey), step == .pull ? 3000 : 0)
            XCTAssertEqual(engine.journal.playsCursor(device.b.accountKey), 0)
            XCTAssertEqual(engine.journal.pulledRev, 0)
        }
    }

    func testLateAcknowledgementAfterABAIsRetriedWithoutAdvancingCursor() async throws {
        for byServer in [false, true] {
            let device = ListeningDevice()
            defer { try? FileManager.default.removeItem(at: device.root) }
            device.owner = device.a
            device.listen("sc:a", 3)
            let engine = device.makeEngine()
            let server = ListeningTransport(.plays) {
                if byServer { device.serverRevision += 2 }
                else { device.epoch += 2 }
            }
            do {
                _ = try await engine.syncOnce(server)
                XCTFail("Ответ прежней сессии")
            } catch is CancellationError {}
            XCTAssertEqual(engine.journal.playsCursor(device.a.accountKey), 0)
            let retry = ListeningTransport()
            _ = try await engine.syncOnce(retry)
            _ = try await engine.syncOnce(retry)
            let sent = await retry.refs
            XCTAssertEqual(sent, ["sc:a"])
        }
    }
}
