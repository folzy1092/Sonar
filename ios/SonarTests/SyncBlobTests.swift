import XCTest
@testable import Sonar

/// Картинки профиля заглушкой (`$blob`), докачка частями, snapshot страницами, push ≤ 16 КБ, реестр сессий APIClient.

/// Хранилище-заглушка: одни настройки в словаре.
@MainActor
private final class MapAdapter: SyncAdapter {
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

private final class Log: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String] = []
    func add(_ s: String) { lock.lock(); items.append(s); lock.unlock() }
    var all: [String] { lock.lock(); defer { lock.unlock() }; return items }
}

/// Транспорт, который запоминает размеры тел push.
private actor RecordingTransport: SyncTransport {
    private(set) var bodies: [Int] = []
    private(set) var ops = 0

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        struct Body: Encodable { var ops: [SyncOp] }
        bodies.append(try APIClient.encoder.encode(Body(ops: ops)).count)
        self.ops += ops.count
        return SyncPushReply(applied: ops.map(\.opId))
    }

    func pull(since: Int) async throws -> SyncPullReply { SyncPullReply(rev: 0, changes: []) }
    private(set) var playRefs: [String] = []
    func plays(_ plays: [PlayUpload]) async throws -> Int {
        playRefs += plays.map(\.ref)
        return plays.count
    }
}

private let apiBase = URL(string: "https://try-sonar.ru/api")!
private let notFound = Data(#"{"error":{"code":"not_found","message":"нет"}}"#.utf8)

private func query(_ request: URLRequest, _ name: String) -> String? {
    URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == name }?.value
}

@MainActor
final class SyncBlobTests: XCTestCase {
    private let avatarKey = SyncKey("setting", "profile.avatar")

    private func stub(_ sha: String, _ bytes: Int, rev: Int) -> SyncChange {
        SyncChange(type: "setting", key: "profile.avatar", value: .object(["$blob": .string(sha), "bytes": .int(bytes)]), rev: rev)
    }

    /// Тело `value_json` для строки из `n` символов и его sha256.
    private func body(_ n: Int) throws -> (data: Data, sha: String) {
        let data = try JSONEncoder().encode(JSONValue.string(String(repeating: "a", count: n)))
        return (data, SyncEngine.sha256Hex(data))
    }

    // MARK: заглушка

    func testStubGoesToPendingNotToStore() {
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        XCTAssertEqual(engine.apply([stub("abc", 20_000, rev: 5)]), 0)
        XCTAssertTrue(adapter.values.isEmpty, "заглушка в хранилище не попадает")
        XCTAssertEqual(engine.journal.blobs[avatarKey], SyncJournal.BlobRef(sha: "abc", bytes: 20_000, rev: 5))
        XCTAssertEqual(engine.journal.pulledRev, 5, "курсор идёт дальше")
        XCTAssertNil(engine.journal.value(avatarKey), "строка журнала не тронута")
    }

    func testNewVersionDropsOldPending() {
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        engine.apply([stub("abc", 20_000, rev: 5)])
        engine.apply([SyncChange(type: "setting", key: "profile.avatar", value: .string("small"), rev: 6)])
        XCTAssertTrue(engine.journal.blobs.isEmpty)
        XCTAssertEqual(adapter.values["profile.avatar"], .string("small"))
        engine.apply([stub("def", 30_000, rev: 7)])
        engine.apply([stub("ghi", 31_000, rev: 8)])
        XCTAssertEqual(engine.journal.blobs[avatarKey]?.sha, "ghi", "новая заглушка заменяет старую")
    }

    func testPendingSurvivesRestart() throws {
        let file = tempDirectory().appendingPathComponent("sync.json")
        let first = SyncEngine(deviceId: "ios", adapters: [MapAdapter()], file: file)
        first.apply([stub("abc", 20_000, rev: 5)])
        let again = SyncEngine(deviceId: "ios", adapters: [MapAdapter()], file: file)
        XCTAssertEqual(again.journal.blobs[avatarKey]?.sha, "abc")
    }

    // MARK: докачка

    func testBlobFetchedByTwoRangesAndApplied() async throws {
        let (data, sha) = try body(20_000)
        let log = Log()
        let fetch: APIClient.Fetch = { request in
            XCTAssertTrue(request.url!.path.hasSuffix("/sync/blob/\(sha)"))
            let range = request.value(forHTTPHeaderField: "Range") ?? ""
            log.add(range)
            let parts = range.dropFirst("bytes=".count).split(separator: "-").compactMap { Int($0) }
            guard parts.count == 2 else { return (data, 200) }
            return (data.subdata(in: parts[0] ..< min(parts[1] + 1, data.count)), 206)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        // заглушка с поздней страницы «Получить всё»: курсор там стоит ниже её rev
        engine.apply([stub(sha, data.count, rev: 3)], moveCursor: false)

        let done = await engine.fetchBlobs(transport)

        XCTAssertEqual(done, 1)
        XCTAssertEqual(engine.journal.pulledRev, 0, "докачка курсор pull не двигает")
        XCTAssertEqual(log.all, ["bytes=0-12287", "bytes=12288-\(data.count - 1)"])
        XCTAssertEqual(adapter.values["profile.avatar"], .string(String(repeating: "a", count: 20_000)))
        XCTAssertTrue(engine.journal.blobs.isEmpty)
    }

    func testSmallBlobIsOneRequestWithoutRange() async throws {
        let (data, sha) = try body(100)
        let log = Log()
        let fetch: APIClient.Fetch = { request in
            log.add(request.value(forHTTPHeaderField: "Range") ?? "-")
            return (data, 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let blob = try await transport.blobPart(sha, range: nil)
        XCTAssertEqual(blob, data)
        XCTAssertEqual(log.all, ["-"])
    }

    func testWrongHashKeepsPendingThenDropsAfterThree() async throws {
        let (data, _) = try body(100)
        let fetch: APIClient.Fetch = { _ in (data, 200) }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        engine.apply([stub("deadbeef", data.count, rev: 3)])
        for attempt in 1 ... 2 {
            let done = await engine.fetchBlobs(transport)
            XCTAssertEqual(done, 0)
            XCTAssertEqual(engine.journal.blobs.count, 1, "попытка \(attempt): битое тело не применяем, ждём")
        }
        await engine.fetchBlobs(transport)
        XCTAssertTrue(engine.journal.blobs.isEmpty, "третий несход — ожидание снято")
        XCTAssertTrue(adapter.values.isEmpty)
    }

    /// Обрыв посередине: накопленное лежит в `.part`, следующий раз качает с места обрыва; каждый кусок — до 3 попыток.
    func testResumesFromPartFileAfterBreak() async throws {
        let (data, sha) = try body(30_000)
        final class Flag: @unchecked Sendable { var down = false }
        let flag = Flag()
        let log = Log()
        let fetch: APIClient.Fetch = { request in
            let range = request.value(forHTTPHeaderField: "Range") ?? ""
            log.add(range)
            let parts = range.dropFirst("bytes=".count).split(separator: "-").compactMap { Int($0) }
            if flag.down, parts[0] > 0 { throw URLError(.networkConnectionLost) }
            return (data.subdata(in: parts[0] ..< min(parts[1] + 1, data.count)), 206)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        let dir = tempDirectory()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: dir)
        engine.apply([stub(sha, data.count, rev: 3)])

        flag.down = true
        let first = await engine.fetchBlobs(transport)
        XCTAssertEqual(first, 0)
        XCTAssertEqual(log.all, ["bytes=0-12287", "bytes=12288-24575", "bytes=12288-24575", "bytes=12288-24575"],
                       "второй кусок — три попытки")
        XCTAssertEqual(try Data(contentsOf: dir.appendingPathComponent("\(sha).part")).count, 12_288)

        flag.down = false
        let second = await engine.fetchBlobs(transport)
        XCTAssertEqual(second, 1)
        XCTAssertEqual(Array(log.all.dropFirst(4)), ["bytes=12288-24575", "bytes=24576-\(data.count - 1)"], "первый кусок заново не качали")
        XCTAssertEqual(adapter.values["profile.avatar"], .string(String(repeating: "a", count: 30_000)))
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("\(sha).part").path), ".part убран")
    }

    func testFailedBlobDoesNotStopTheNext() async throws {
        let (data, sha) = try body(100)
        let fetch: APIClient.Fetch = { request in
            if request.url!.path.hasSuffix("/bad") { throw URLError(.timedOut) }
            return (data, 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        engine.apply([
            stub("bad", 100, rev: 3), // profile.avatar — первая по порядку, падает
            SyncChange(type: "setting", key: "profile.banner",
                       value: .object(["$blob": .string(sha), "bytes": .int(data.count)]), rev: 4),
        ])
        let done = await engine.fetchBlobs(transport)
        XCTAssertEqual(done, 1)
        XCTAssertEqual(adapter.values["profile.banner"], .string(String(repeating: "a", count: 100)))
        XCTAssertEqual(engine.journal.blobs.keys.map(\.key), ["profile.avatar"], "упавшая осталась")
    }

    func testNetworkErrorKeepsAnd404Removes() async throws {
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        engine.apply([stub("abc", 100, rev: 3)])

        let down = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: { _ in throw URLError(.timedOut) }))
        let first = await engine.fetchBlobs(down)
        XCTAssertEqual(first, 0)
        XCTAssertEqual(engine.journal.blobs.count, 1, "ошибка сети — остаётся")

        let gone = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: { _ in (notFound, 404) }))
        let second = await engine.fetchBlobs(gone)
        XCTAssertEqual(second, 0)
        XCTAssertTrue(engine.journal.blobs.isEmpty, "404 — на сервере её уже нет")
    }

    // MARK: snapshot страницами

    /// Смена сессии происходит внутри ожидаемого запроса. Транспорт всё равно отдаёт ответ старой сессии.
    private func staleSnapshot(later: Bool, status: Int) async throws {
        let file = tempDirectory().appendingPathComponent("sync.json")
        let adapter = MapAdapter()
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], file: file)
        adapter.values["mine"] = .int(1)
        engine.scan()
        engine.markPushed(engine.journal.rev)
        let fetch: APIClient.Fetch = { request in
            if later && query(request, "after") == "0" {
                return (Data(#"{"rev":5,"changes":[{"type":"setting","key":"a","value":1,"rev":1}],"next":1,"more":true}"#.utf8), 200)
            }
            await MainActor.run {
                engine.reset()
                adapter.values = ["new": .int(7)]
                engine.scan()
            }
            if status == 401 { return (Data(#"{"error":{"code":"unauthorized","message":"expired"}}"#.utf8), 401) }
            return (Data(#"{"rev":8,"changes":[{"type":"setting","key":"old","value":2,"rev":8}],"next":8,"more":false}"#.utf8), 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, fetch: fetch))
        do {
            _ = try await engine.takeAll(transport)
            XCTFail("Запоздавшая страница не должна примениться")
        } catch is CancellationError {}
        XCTAssertEqual(adapter.values, ["new": .int(7)])
        XCTAssertEqual(engine.journal.pulledRev, 0)
        XCTAssertEqual(engine.pendingOps().ops.map(\.key), ["new"])
        let disk = try JSONDecoder().decode(SyncJournal.self, from: Data(contentsOf: file))
        XCTAssertEqual(disk, engine.journal)
    }

    func testTakeAllRejectsFirstPageAfterSignOut() async throws {
        try await staleSnapshot(later: false, status: 200)
    }

    func testTakeAllRejectsSecondPageWithoutRollingBackNewSession() async throws {
        try await staleSnapshot(later: true, status: 200)
    }

    func testTakeAllOldUnauthorizedIsCancellationNotSessionEnd() async throws {
        try await staleSnapshot(later: true, status: 401)
    }

    func testCancelledFirstSnapshotDoesNotWriteJournal() async throws {
        let file = tempDirectory().appendingPathComponent("sync.json")
        let adapter = MapAdapter()
        adapter.values["mine"] = .int(7)
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], file: file)
        let fetch: APIClient.Fetch = { _ in
            withUnsafeCurrentTask { $0?.cancel() }
            return (Data(#"{"rev":1,"changes":[]}"#.utf8), 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, fetch: fetch))
        let task = Task { try await engine.takeAll(transport) }
        do {
            _ = try await task.value
            XCTFail("Отмена не должна заменять медиатеку")
        } catch is CancellationError {}
        XCTAssertEqual(adapter.values, ["mine": .int(7)])
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    func testIntermediateSnapshotKeepsBothCursorsOnDisk() async throws {
        let file = tempDirectory().appendingPathComponent("sync.json")
        let adapter = MapAdapter()
        adapter.values["mine"] = .int(1)
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], file: file)
        let fetch: APIClient.Fetch = { request in
            switch query(request, "after") {
            case "0":
                return (Data(#"{"rev":2,"changes":[{"type":"setting","key":"a","value":1,"rev":1}],"next":1,"more":true}"#.utf8), 200)
            case "1":
                return (Data(#"{"rev":5,"changes":[{"type":"setting","key":"b","value":2,"rev":4}],"next":4,"more":true}"#.utf8), 200)
            default:
                let disk = try JSONDecoder().decode(SyncJournal.self, from: Data(contentsOf: file))
                XCTAssertEqual(disk.pushedRev, 0)
                XCTAssertEqual(disk.pulledRev, 0)
                XCTAssertEqual(disk.pendingCount, 1)
                return (Data(#"{"rev":5,"changes":[],"more":false}"#.utf8), 200)
            }
        }
        _ = try await engine.takeAll(HTTPSyncTransport(client: APIClient(base: apiBase, fetch: fetch)))
        XCTAssertEqual(engine.journal.pulledRev, 2)
        XCTAssertEqual(engine.journal.pendingCount, 0)
    }

    func testTakeAllCollectsTwoSnapshotPages() async throws {
        let log = Log()
        let fetch: APIClient.Fetch = { request in
            XCTAssertEqual(query(request, "max_bytes"), "32768")
            XCTAssertEqual(query(request, "blobs"), "1")
            let after = query(request, "after") ?? ""
            log.add(after)
            switch after {
            case "0":
                return (Data(#"{"rev":5,"changes":[{"type":"setting","key":"a","value":1,"rev":1},{"type":"setting","key":"b","value":2,"rev":2}],"next":2,"more":true}"#.utf8), 200)
            case "2":
                return (Data(#"{"rev":9,"changes":[{"type":"setting","key":"c","value":3,"rev":9}],"next":9,"more":false}"#.utf8), 200)
            default:
                return (notFound, 404)
            }
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        adapter.values["stale"] = .int(0) // на сервере нет — «Получить» её уберёт
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())

        let applied = try await engine.takeAll(transport)

        XCTAssertEqual(log.all, ["0", "2"])
        XCTAssertEqual(adapter.values, ["a": .int(1), "b": .int(2), "c": .int(3)])
        XCTAssertEqual(applied, 4, "три пришедших и одно удалённое")
        XCTAssertEqual(engine.journal.pulledRev, 5, "курсор — rev первой страницы: удаление между страницами придёт следующим pull")
    }

    func testSnapshotWithoutPagingFieldsIsOnePage() async throws {
        let fetch: APIClient.Fetch = { _ in (Data(#"{"rev":4,"changes":[{"type":"setting","key":"a","value":1,"rev":4}]}"#.utf8), 200) }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let all = try await transport.snapshot()
        XCTAssertEqual(all.changes.map(\.key), ["a"])
        XCTAssertEqual(all.rev, 4)
    }

    // MARK: push ≤ 16 КБ

    private func op(_ i: Int, size: Int) -> SyncOp {
        SyncOp(opId: "d:setting:k\(i):\(i)", type: "setting", key: "k\(i)", value: .string(String(repeating: "x", count: size)),
               clientTs: 1, rev: i)
    }

    func testChunksStayUnderLimitAndKeepOrder() throws {
        let ops = (1 ... 100).map { op($0, size: 500) }
        let parts = SyncEngine.chunks(ops)
        XCTAssertGreaterThan(parts.count, 1)
        XCTAssertEqual(parts.flatMap { $0 }.map(\.rev), ops.map(\.rev))
        struct Body: Encodable { var ops: [SyncOp] }
        for part in parts {
            XCTAssertLessThanOrEqual(try APIClient.encoder.encode(Body(ops: part)).count, SyncEngine.pushBytes)
        }
    }

    func testHugeOpGoesAlone() {
        let ops = [op(1, size: 100), op(2, size: 20_000), op(3, size: 100)]
        let parts = SyncEngine.chunks(ops)
        XCTAssertEqual(parts.map { $0.map(\.rev) }, [[1], [2], [3]])
    }

    func testSyncOnceSplitsPushAndMovesCursor() async throws {
        let adapter = MapAdapter()
        for i in 0 ..< 60 { adapter.values["k\(i)"] = .string(String(repeating: "y", count: 1000)) }
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        let transport = RecordingTransport()

        let report = try await engine.syncOnce(transport)

        let bodies = await transport.bodies
        let sent = await transport.ops
        XCTAssertEqual(report.pushed, 60)
        XCTAssertEqual(sent, 60)
        XCTAssertGreaterThan(bodies.count, 1)
        XCTAssertTrue(bodies.allSatisfy { $0 <= SyncEngine.pushBytes }, "\(bodies)")
        XCTAssertTrue(engine.pendingOps().ops.isEmpty, "всё отправлено, курсор на конце")
    }

    // MARK: прослушивания при резке

    /// Пары прослушиваний с одной меткой `playedAt` не разрываются между пачками — иначе второе пропадёт.
    func testPlaysCutNeverSplitsSameTimestamp() async throws {
        let filler = String(repeating: "c", count: 2000)
        // по 7 штук в пачку; пары (6,7), (8,9)… делят метку, и граница 7 попадает ровно в пару
        let all = (0 ..< 20).map { PlayUpload(ref: "sc:\($0)", playedAt: Int64(1000 + ($0 / 2) * 10), listenedMs: 1, context: filler) }
        let engine = SyncEngine(deviceId: "ios", adapters: [MapAdapter()], blobDir: tempDirectory(),
                                plays: { since in all.filter { $0.playedAt > since } })
        let transport = RecordingTransport()
        let report = try await engine.syncOnce(transport)
        let refs = await transport.playRefs
        XCTAssertEqual(report.plays, 20)
        XCTAssertEqual(Set(refs), Set(all.map(\.ref)), "ни одно прослушивание не потерялось")
        XCTAssertEqual(refs.count, 20, "и не отправлено дважды")
    }

    func testPlaysCutKeepsSeriesStartingAtSecondItem() async throws {
        let filler = String(repeating: "c", count: 2000)
        // по 7 в пачку; серия с одной меткой — с индекса 1 по 7, граница пачки внутри неё
        let all = (0 ..< 20).map { i -> PlayUpload in
            let at: Int64 = i == 0 ? 1000 : i <= 7 ? 2000 : 3000 + Int64(i) * 10
            return PlayUpload(ref: "sc:\(i)", playedAt: at, listenedMs: 1, context: filler)
        }
        let engine = SyncEngine(deviceId: "ios", adapters: [MapAdapter()], blobDir: tempDirectory(),
                                plays: { since in all.filter { $0.playedAt > since } })
        let transport = RecordingTransport()
        _ = try await engine.syncOnce(transport)
        let refs = await transport.playRefs
        XCTAssertEqual(Set(refs), Set(all.map(\.ref)), "серия со второго элемента пачки не теряется")
        XCTAssertEqual(refs.count, 20)
    }

    // MARK: страницы снимка

    func testTakeAllErrorOnLaterPageRestoresPushedCursor() async throws {
        let fetch: APIClient.Fetch = { request in
            if query(request, "after") == "0" {
                return (Data(#"{"rev":5,"changes":[{"type":"setting","key":"a","value":1,"rev":1}],"next":1,"more":true}"#.utf8), 200)
            }
            throw URLError(.timedOut)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let adapter = MapAdapter()
        adapter.values["mine"] = .int(7)
        let engine = SyncEngine(deviceId: "ios", adapters: [adapter], blobDir: tempDirectory())
        engine.scan()
        XCTAssertEqual(engine.pendingOps().ops.count, 1)

        do {
            _ = try await engine.takeAll(transport)
            XCTFail("страница 2 не пришла — ошибка")
        } catch {}
        XCTAssertEqual(engine.pendingOps().ops.map(\.key), ["mine"], "своё неотправленное не забыто")
        XCTAssertEqual(engine.journal.pulledRev, 0, "курсор pull как был")
    }

    func testStuckPagingThrows() async throws {
        let fetch: APIClient.Fetch = { _ in
            (Data(#"{"rev":5,"changes":[],"next":0,"more":true}"#.utf8), 200)
        }
        let transport = HTTPSyncTransport(client: APIClient(base: apiBase, token: "t", fetch: fetch))
        let engine = SyncEngine(deviceId: "ios", adapters: [MapAdapter()], blobDir: tempDirectory())
        do {
            _ = try await engine.takeAll(transport)
            XCTFail("more без сдвига курсора — ошибка, не конец")
        } catch {
            XCTAssertEqual(error as? SyncError, .badPaging)
        }
        do {
            _ = try await transport.snapshot()
            XCTFail("и для snapshot()")
        } catch {
            XCTAssertEqual(error as? SyncError, .badPaging)
        }
    }

    // MARK: битый collections.json

    func testDegradedPlaylistStoreDoesNotOverwriteFile() throws {
        let file = tempDirectory().appendingPathComponent("collections.json")
        let broken = Data("не json".utf8)
        try broken.write(to: file)
        let store = PlaylistStore(file: file)
        XCTAssertTrue(store.degraded)
        _ = store.create(name: "Новый")
        XCTAssertEqual(store.playlists.count, 1, "правка живёт в памяти")
        XCTAssertEqual(try Data(contentsOf: file), broken, "файл не затёрт")
        XCTAssertTrue(store.degraded, "признак держится до конца запуска")
    }

    // MARK: реестр сессий

    func testCancelAllRemovesOurSession() {
        let id = APIClient.LiveSessions.add(URLSession(configuration: .ephemeral))
        XCTAssertTrue(APIClient.LiveSessions.contains(id))
        APIClient.cancelAll()
        XCTAssertFalse(APIClient.LiveSessions.contains(id))
    }

    func testFinishedRequestLeavesRegistry() {
        let session = URLSession(configuration: .ephemeral)
        let id = APIClient.LiveSessions.add(session)
        APIClient.LiveSessions.remove(id)
        session.finishTasksAndInvalidate()
        XCTAssertFalse(APIClient.LiveSessions.contains(id))
    }
}
