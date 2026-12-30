import XCTest
@testable import Sonar

/// Телефон с плейлистами: свой `PlaylistStore` в temp и движок синка поверх него.
@MainActor
private final class Phone {
    let dir: URL
    let store: PlaylistStore
    var clock: Int64 = 1_800_000_000_000
    private(set) var engine: SyncEngine!

    init(_ id: String, dir: URL = tempDirectory(), playlists: Bool = true,
         listeningSession: @escaping @MainActor () -> ListeningSession = { fixtureListeningSession() }) {
        self.dir = dir
        store = PlaylistStore(file: dir.appendingPathComponent("collections.json"), listeningSession: listeningSession)
        store.now = { [unowned self] in Int(self.clock) }
        let now = { [unowned self] in self.clock }
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        var adapters: [SyncAdapter] = [LikesSyncAdapter(library: library, now: now)]
        if playlists { adapters.append(PlaylistSyncAdapter(store: store, now: now)) }
        engine = SyncEngine(deviceId: id, adapters: adapters, file: dir.appendingPathComponent("sync.json"), now: now)
    }

    func tick(_ ms: Int64 = 10) { clock += ms }

    @discardableResult
    func sync(_ server: SyncTransport) async throws -> SyncReport {
        try await engine.syncOnce(server)
    }

    var refs: [String] { store.playlists.first?.tracks.map(\.ref) ?? [] }
}

/// Проверяем формат на диске независимо от приватных типов PlaylistStore.
private struct StoredCollections: Decodable {
    struct Backup: Codable, Equatable {
        let id: UUID
        let owner: String
        let kind: String
        let savedAt: Int
        let list: SonarPlaylist
    }
    let versions: [Backup]
}

/// Плейлист так, как его шлёт ПК (`store/sync.rs` `pending_ops`): элементы с дробной позицией и карточкой трека.
private enum PC {
    static func playlist(_ id: String, name: String, op: String = "1", ts: Int64 = 1_700_000_000_000) -> SyncOp {
        SyncOp(opId: "pc:playlist:\(id):\(op)", type: "playlist", key: id,
               value: .object(["name": .string(name), "hidden": .bool(false), "source_ref": .null,
                               "created_at": .int(Int(ts)), "updated_at": .int(Int(ts))]),
               clientTs: ts, rev: 0)
    }

    static func item(_ n: Int, in playlist: String, position: Double? = nil, op: String = "1") -> SyncOp {
        let track = makeTrack("sc:\(n)", "Artist \(n % 7)")
        return SyncOp(opId: "pc:playlist_item:pi_pc\(n):\(op)", type: "playlist_item", key: "pi_pc\(n)",
                      value: .object(["playlist_id": .string(playlist), "ref": .string(track.ref),
                                      "position": .double(position ?? Double(n)), "added_at": .int(1_700_000_000_000),
                                      "track": .encode(track)]),
                      clientTs: 1_700_000_000_000, rev: 0)
    }

    static func gone(_ type: String, _ key: String, op: String) -> SyncOp {
        SyncOp(opId: "pc:\(type):\(key):\(op)", type: type, key: key, value: .null, clientTs: 1_700_000_000_000, rev: 0)
    }
}

@MainActor
final class PlaylistSyncTests: XCTestCase {
    func testBigPCPlaylistArrivesInOrderEvenWhenItemsComeFirst() async throws {
        let server = MemorySyncServer()
        // элементы раньше плейлиста и не по порядку позиций — pull идёт по rev, а не по смыслу
        let items = (0 ..< 450).reversed().map { PC.item($0, in: "pl_pc") }
        _ = try await server.push(items)
        _ = try await server.push([PC.playlist("pl_pc", name: "Ночь")])

        let phone = Phone("ios")
        let report = try await phone.sync(server)
        XCTAssertEqual(phone.store.playlists.count, 1)
        let playlist = try XCTUnwrap(phone.store.playlist("pl_pc"))
        XCTAssertEqual(playlist.name, "Ночь")
        XCTAssertEqual(playlist.tracks.map(\.ref), (0 ..< 450).map { "sc:\($0)" })
        XCTAssertEqual(report.pulled, 451)

        let again = try await phone.sync(server)
        XCTAssertEqual(again.pushed, 0, "пришедшее не уехало обратно эхом")
        XCTAssertEqual(phone.engine.journal.pendingCount, 0)

        // перезапуск: журнал и плейлисты из файлов, своих изменений нет
        let reopened = Phone("ios", dir: phone.dir)
        XCTAssertEqual(reopened.refs.count, 450)
        XCTAssertEqual(reopened.engine.scan(), 0, "числа в журнале пережили запись в файл")
    }

    func testItemsWaitForTheirPlaylistAcrossPulls() async throws {
        let server = MemorySyncServer()
        _ = try await server.push((0 ..< 3).map { PC.item($0, in: "pl_late") })
        let phone = Phone("ios")
        try await phone.sync(server)
        XCTAssertTrue(phone.store.playlists.isEmpty, "без самого плейлиста показывать нечего")
        let waiting = try await phone.sync(server)
        XCTAssertEqual(waiting.pushed, 0, "ждущие элементы не превратились в удаления")

        _ = try await server.push([PC.playlist("pl_late", name: "Позже")])
        try await phone.sync(server)
        XCTAssertEqual(phone.refs, ["sc:0", "sc:1", "sc:2"])
        let quiet = try await phone.sync(server)
        XCTAssertEqual(quiet.pushed, 0)
    }

    func testPhoneEditsGoBackAsFewRows() async throws {
        let server = MemorySyncServer()
        _ = try await server.push([PC.playlist("pl_pc", name: "Ночь")] + (0 ..< 400).map { PC.item($0, in: "pl_pc") })
        let phone = Phone("ios")
        try await phone.sync(server)

        phone.tick()
        phone.store.remove(["sc:5"], from: "pl_pc")
        var order = phone.refs
        let moved = order.remove(at: 300)
        order.insert(moved, at: 10)
        phone.store.setOrder(order, in: "pl_pc")
        let report = try await phone.sync(server)
        XCTAssertEqual(report.pushed, 3, "плейлист (updated_at), удалённый и перенесённый элемент — не все 400")

        let removed = await server.value("playlist_item", "pi_pc5")
        XCTAssertEqual(removed, .null)
        let position = await server.value("playlist_item", "pi_pc301")?["position"].number
        XCTAssertEqual(try XCTUnwrap(position), 10.5, accuracy: 0.001, "sc:301 встал между sc:10 и sc:11")

        // второй телефон видит тот же порядок
        let other = Phone("ios-b")
        try await other.sync(server)
        XCTAssertEqual(other.refs, order)
    }

    func testPlaylistMadeOnPhoneReachesServerInPCFormat() async throws {
        let server = MemorySyncServer()
        let phone = Phone("ios")
        let id = try XCTUnwrap(phone.store.create(name: "С телефона", tracks: [makeTrack("ym:1", "A"), makeTrack("sc:2", "B")]))
        try await phone.sync(server)

        let playlist = await server.value("playlist", id)
        XCTAssertEqual(playlist?["name"].string, "С телефона")
        let first = PlaylistOrder.itemId(playlist: id, ref: "ym:1")
        let stored = await server.value("playlist_item", first)
        let item = try XCTUnwrap(stored)
        XCTAssertEqual(item["playlist_id"].string, id)
        XCTAssertEqual(item["ref"].string, "ym:1")
        XCTAssertEqual(item["position"].number, 0)
        XCTAssertEqual(item["track"].decode(Track.self)?.ref, "ym:1", "карточка — чтобы ПК показал трек без сети")

        phone.tick()
        phone.store.add([makeTrack("sc:3", "C")], to: id, atStart: true)
        let added1 = try await phone.sync(server)
        XCTAssertEqual(added1.pushed, 2, "новый элемент и updated_at плейлиста")
        let added = await server.value("playlist_item", PlaylistOrder.itemId(playlist: id, ref: "sc:3"))
        XCTAssertEqual(added?["position"].number, -1, "в начало — перед первым, как add_to_playlist на ПК")
    }

    func testDeletesBothWays() async throws {
        let server = MemorySyncServer()
        _ = try await server.push([PC.playlist("pl_a", name: "A"), PC.playlist("pl_b", name: "B")]
            + (0 ..< 3).map { PC.item($0, in: "pl_a") } + (10 ..< 12).map { PC.item($0, in: "pl_b") })
        let phone = Phone("ios")
        try await phone.sync(server)
        XCTAssertEqual(phone.store.playlists.count, 2)

        // ПК удалил плейлист и один элемент другого
        _ = try await server.push([PC.gone("playlist", "pl_b", op: "2"), PC.gone("playlist_item", "pi_pc1", op: "2")])
        try await phone.sync(server)
        XCTAssertNil(phone.store.playlist("pl_b"))
        XCTAssertEqual(phone.store.playlist("pl_a")?.tracks.map(\.ref), ["sc:0", "sc:2"])

        // телефон удалил плейлист — уходят плейлист и его элементы
        phone.tick()
        phone.store.delete("pl_a")
        try await phone.sync(server)
        let gone = await server.value("playlist", "pl_a")
        XCTAssertEqual(gone, .null)
        let item = await server.value("playlist_item", "pi_pc0")
        XCTAssertEqual(item, .null)
    }

    func testQ18FreeBoundaryAfterReconnect() throws {
        guard let path = ProcessInfo.processInfo.environment["SONAR_Q18_DIR"] else {
            throw XCTSkip("SVC-02 требует выгрузку test_t18_clients_reconnect_at_free_boundary")
        }
        let dir = URL(fileURLWithPath: path)
        let phone = Phone("ios")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        for phase in ["before", "after"] {
            let changes = try JSONDecoder().decode([SyncChange].self, from: Data(contentsOf: dir.appendingPathComponent("\(phase)-rows.json")))
            let expected = try JSONDecoder().decode([String].self, from: Data(contentsOf: dir.appendingPathComponent("\(phase)-ids.json")))
            let active = Phone("ios", dir: phone.dir)
            active.engine.apply(changes)
            let reopened = Phone("ios", dir: phone.dir)
            let list = try XCTUnwrap(reopened.store.playlist("pl_1"))
            let ids = PlaylistItemIDs.keys(list)
            if ids != expected {
                return XCTFail("\(phase) разные ключи, получено \(ids.count), первое расхождение \(zip(ids, expected).prefix(while: ==).count)")
            }
            let allowed = try XCTUnwrap(list.allowedIndices(limit: 500))
            XCTAssertEqual(allowed, Set(0..<500))
            let access = PlaylistAccess(ids: ids, limit: 500)
            XCTAssertEqual(ids.reversed().filter { access.allows($0) }, Array(expected.prefix(500).reversed()))
            XCTAssertTrue(ids[phase == "before" ? 500 : 499].hasSuffix("_r2"))
            XCTAssertEqual(reopened.engine.scan(), 0)
            XCTAssertTrue(reopened.engine.pendingOps().ops.isEmpty)
        }
    }

    func testTrial15OfflineDeletionSurvivesRestartAndExchange() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../docs/fixtures/trial15.json")
        let original = try JSONDecoder().decode([SyncChange].self, from: Data(contentsOf: file))
        let folder = ProcessInfo.processInfo.environment["SONAR_TRIAL15_DIR"].map { URL(fileURLWithPath: $0) }
        let replies = folder?.appendingPathComponent("answers.json")
        let answers = try replies.flatMap { url in
            FileManager.default.fileExists(atPath: url.path)
                ? try JSONDecoder().decode([[SyncChange]].self, from: Data(contentsOf: url)) : nil
        } ?? []
        for answer in answers.isEmpty ? [[]] : answers {
            let phone = Phone("ios")
            phone.engine.apply(original)
            XCTAssertEqual(phone.refs, ["sc:1", "sc:2", "sc:1"])
            let track = try XCTUnwrap(phone.store.playlist("pl_1")?.tracks.first)
            phone.tick()
            XCTAssertEqual(phone.store.removeAt([PlaylistSpot(index: 0, track: track)], from: "pl_1").count, 1)
            phone.engine.scan()
            let plan = phone.engine.pendingOps()
            let items = plan.ops.filter { $0.type == "playlist_item" }
            XCTAssertEqual(items.map(\.key), [original[1].key])
            XCTAssertEqual(items.first?.value, .null)
            let retry = Phone("ios", dir: phone.dir)
            retry.engine.scan()
            XCTAssertEqual(plan.ops, retry.engine.pendingOps().ops)
            if let folder {
                try JSONEncoder().encode(plan.ops).write(to: folder.appendingPathComponent("ios.json"))
            }
            if !answer.isEmpty {
                retry.engine.markPushed(plan.upto)
                retry.engine.apply(answer)
                XCTAssertEqual(retry.refs, ["sc:1", "sc:2", "sc:3"])
                XCTAssertEqual(retry.engine.scan(), 0)
                XCTAssertTrue(retry.engine.pendingOps().ops.isEmpty)
                XCTAssertEqual(Phone("ios", dir: phone.dir).refs, retry.refs)
            }
        }
    }

    func testRepeatedSetCopyKeepsKeysAfterRestartAndDeletingFirstOccurrence() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A")
        let b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: [a, b, a], preserveOccurrences: true))
        let first = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        XCTAssertEqual(PlaylistOrder.itemId(playlist: "pl_1", ref: a.ref), "pi_3b27cfa0e90d7434")
        XCTAssertEqual(phone.refs, [a.ref, b.ref, a.ref])
        try await phone.sync(server)
        let copy = Phone("other")
        try await copy.sync(server)
        XCTAssertEqual(copy.refs, [a.ref, b.ref, a.ref])
        let restored = Phone("other", dir: copy.dir)
        XCTAssertEqual(restored.refs, copy.refs)
        let repeatSync = try await restored.sync(server)
        XCTAssertEqual(repeatSync.pushed, 0)
        restored.tick()
        let removed = restored.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        XCTAssertEqual(removed.count, 1)
        try await restored.sync(server)
        let original = await server.value("playlist_item", first)
        let second = await server.value("playlist_item", first + "_r2")
        XCTAssertEqual(original, .null)
        XCTAssertEqual(second?["ref"].string, a.ref)
        try await phone.sync(server)
        XCTAssertEqual(phone.refs, [b.ref, a.ref])
        let idle = try await phone.sync(server)
        XCTAssertEqual(idle.pushed, 0)
    }

    func testAdjacentCopiesWithDifferentTitlesAndReorder() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A", title: "Первое")
        let again = makeTrack("sc:1", "A", title: "Другое")
        let b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: [a, again, b], preserveOccurrences: true))
        phone.store.setOrder([b.ref, a.ref, a.ref, a.ref, "sc:3"], in: id)
        XCTAssertEqual(phone.store.playlist(id)?.tracks, [b, a, again])
        try await phone.sync(server)
        phone.tick()
        _ = phone.store.removeAt([PlaylistSpot(index: 1, track: a)], from: id)
        try await phone.sync(server)
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        let second = await server.value("playlist_item", key + "_r2")
        XCTAssertEqual(second?["track"].decode(Track.self)?.title, "Другое")
        let other = Phone("other")
        try await other.sync(server)
        XCTAssertEqual(other.store.playlist(id)?.tracks, [b, again])
        XCTAssertEqual(PlaylistMath.reorder([a, b], to: [a.ref, a.ref]), [a])
    }

    func testDeletingExactTwinSurvivesRestartBeforeScanAndStaysLocal() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A")
        let b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: [a, a, a, b], preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        try await phone.sync(server)
        phone.tick()
        _ = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        _ = phone.store.removeAt([PlaylistSpot(index: 1, track: a)], from: id)
        phone.store.rename(id, to: "Копия")
        let restored = Phone("first", dir: phone.dir)
        XCTAssertEqual(restored.store.playlist(id)?.removedSlots?.map(\.indices), [[0], [1]])
        try await restored.sync(server)
        let main = await server.value("playlist_item", key)
        let second = await server.value("playlist_item", key + "_r2")
        let third = await server.value("playlist_item", key + "_r3")
        let header = await server.value("playlist", id)
        XCTAssertEqual(main, .null)
        XCTAssertEqual(second?["ref"].string, a.ref)
        XCTAssertEqual(third, .null)
        XCTAssertTrue(header?["removed_slots"].isNull == true)
        let other = Phone("second")
        try await other.sync(server)
        XCTAssertEqual(other.refs, [a.ref, b.ref])
        XCTAssertNil(other.store.playlist(id)?.removedSlots)
        restored.store.setOrder([b.ref, a.ref], in: id)
        XCTAssertNil(restored.store.playlist(id)?.removedSlots)
    }

    func testRemovalStepsAreRelativeToLastScanAndStayOutOfOtherDevices() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A")
        let b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: [a, a, a, b], preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        try await phone.sync(server)
        phone.tick()
        _ = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        try await phone.sync(server)
        phone.tick()
        _ = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        phone.store.remove([b.ref], from: id)
        phone.store.setHidden(id, true)
        try await phone.sync(server)
        let second = await server.value("playlist_item", key + "_r2")
        let third = await server.value("playlist_item", key + "_r3")
        XCTAssertEqual(second, .null)
        XCTAssertEqual(third?["ref"].string, a.ref)
        let other = Phone("second")
        try await other.sync(server)
        XCTAssertEqual(other.refs, [a.ref])
        var remote = try XCTUnwrap(other.store.playlist(id))
        remote.removedSlots = [.init(beforeCount: 3, indices: [0, 1])]
        other.store.applySynced(upsert: [remote])
        XCTAssertNil(other.store.playlist(id)?.removedSlots)
    }

    func testMoveTwinKeepsItsKeyOnSecondExchange() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        let tracks = [a, a, b]
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: tracks, preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        try await phone.sync(server)
        phone.tick()
        var draft = PlaylistDraft(tracks)
        _ = draft.move(0, by: 2)
        let plan = try XCTUnwrap(draft.merge(current: tracks))
        phone.store.applyEditedTracks(plan, in: id)
        try await phone.sync(server)
        let first = await server.value("playlist_item", key)
        let second = await server.value("playlist_item", key + "_r2")
        let pos1 = try XCTUnwrap(first?["position"].number)
        let pos2 = try XCTUnwrap(second?["position"].number)
        XCTAssertGreaterThan(pos1, pos2)
        let idle = try await phone.sync(server)
        XCTAssertEqual(idle.pushed, 0)
        let other = Phone("second")
        try await other.sync(server)
        XCTAssertEqual(other.refs, [a.ref, b.ref, a.ref])
    }

    func testGroupedDeletionAndMovePreserveTheRemainingTwinsKey() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        let tracks = [a, a, b]
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: tracks, preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        try await phone.sync(server)
        phone.tick()
        var draft = PlaylistDraft(tracks)
        draft.toggle(0)
        draft.removeSelection()
        _ = draft.move(2, by: -1)
        let plan = try XCTUnwrap(draft.merge(current: tracks))
        phone.store.applyEditedTracks(plan, in: id)
        let reopened = Phone("first", dir: phone.dir)
        try await reopened.sync(server)
        let first = await server.value("playlist_item", key)
        let second = await server.value("playlist_item", key + "_r2")
        XCTAssertEqual(first, .null)
        XCTAssertEqual(second?["ref"].string, a.ref)
        let other = Phone("second")
        try await other.sync(server)
        XCTAssertEqual(other.refs, [b.ref, a.ref])
    }

    func testUndoOtherOperationBeforeExchangeKeepsFirstTwinDeletion() async throws {
        let server = MemorySyncServer()
        let phone = Phone("first")
        let a = makeTrack("sc:1", "A"), b = makeTrack("sc:2", "B")
        let tracks = [a, a, b]
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: tracks, preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        try await phone.sync(server)
        phone.tick()
        _ = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        let removed = phone.store.removeAt([PlaylistSpot(index: 1, track: b)], from: id)
        XCTAssertEqual(phone.store.restore(removed, to: id), 1)
        XCTAssertEqual(phone.refs, [a.ref, b.ref])
        let reopened = Phone("first", dir: phone.dir)
        try await reopened.sync(server)
        let first = await server.value("playlist_item", key)
        let second = await server.value("playlist_item", key + "_r2")
        XCTAssertEqual(first, .null)
        XCTAssertEqual(second?["ref"].string, a.ref)
        let idle = try await reopened.sync(server)
        XCTAssertEqual(idle.pushed, 0)
    }

    func testCanonicalRepetitionBeforeFirstAndArbitraryTwins() async throws {
        let server = MemorySyncServer()
        let phone = Phone("ios")
        let id = "pl_1"
        let first = PlaylistOrder.itemId(playlist: id, ref: "sc:1")
        func item(_ suffix: String, _ position: Double) -> SyncOp {
            var op = PC.item(1, in: id, position: position)
            op.key = first + suffix
            op.opId = "pc:playlist_item:" + op.key + ":1"
            return op
        }
        _ = try await server.push([PC.playlist(id, name: "Сет"), item("_r10", 10), item("_r2", 3)])
        try await phone.sync(server)
        XCTAssertEqual(phone.refs, ["sc:1", "sc:1"])
        var more = [item("", 0), PC.item(2, in: id, position: 1)]
        for suffix in ["_r0", "_r1", "_r02", "_r+2", "_r٢", "_r2x", "x_r2"] {
            more.append(item(suffix, 20))
        }
        _ = try await server.push(more)
        try await phone.sync(server)
        XCTAssertEqual(phone.refs, ["sc:1", "sc:2", "sc:1", "sc:1"])
        let quiet = try await phone.sync(server)
        XCTAssertEqual(quiet.pushed, 0)
        let foreign = await server.value("playlist_item", first + "_r02")
        XCTAssertEqual(foreign?["ref"].string, "sc:1")
    }

    func testDuplicateOnPCIsShownOnceAndNotDeleted() async throws {
        let server = MemorySyncServer()
        var twin = PC.item(1, in: "pl_pc", position: 5)
        twin.key = "pi_twin"
        twin.opId = "pc:playlist_item:pi_twin:1"
        _ = try await server.push([PC.playlist("pl_pc", name: "Дубли"), PC.item(0, in: "pl_pc"), PC.item(1, in: "pl_pc"), twin])
        let phone = Phone("ios")
        try await phone.sync(server)
        XCTAssertEqual(phone.refs, ["sc:0", "sc:1"])
        let quiet = try await phone.sync(server)
        XCTAssertEqual(quiet.pushed, 0)
        let kept = await server.value("playlist_item", "pi_twin")
        XCTAssertEqual(kept?["ref"].string, "sc:1", "дубль на ПК телефон не удаляет")
    }

    func testPlaylistsPulledBeforeTheUpdateAppearOnStart() async throws {
        let server = MemorySyncServer()
        _ = try await server.push([PC.playlist("pl_old", name: "Старый")] + (0 ..< 5).map { PC.item($0, in: "pl_old") })
        let dir = tempDirectory()
        // прежняя сборка: плейлисты легли в журнал «чужими»
        let before = Phone("ios", dir: dir, playlists: false)
        try await before.sync(server)
        XCTAssertTrue(before.store.playlists.isEmpty)

        let after = Phone("ios", dir: dir)
        after.engine.replayForeign()
        XCTAssertEqual(after.refs, (0 ..< 5).map { "sc:\($0)" })
        let quiet = try await after.sync(server)
        XCTAssertEqual(quiet.pushed, 0)
    }

    func testEditedIdenticalTwinsKeepTheirOrderBeforeFirstExchange() async throws {
        let server = MemorySyncServer()
        let phone = Phone("twins")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let a = makeTrack("sc:1", "A")
        let tracks = [a, a]
        let id = try XCTUnwrap(phone.store.create(name: "Сет", tracks: tracks, preserveOccurrences: true))
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        let reversed = try XCTUnwrap(PlaylistEditPlan.merge(base: tracks, order: [1, 0], current: tracks))
        phone.store.applyEditedTracks(reversed, in: id)
        XCTAssertEqual(phone.store.playlist(id)?.versionKeys, [key + "_r2", key])
        let removed = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        XCTAssertEqual(phone.store.playlist(id)?.versionKeys, [key])
        XCTAssertEqual(phone.store.restore(removed, to: id), 1)
        XCTAssertEqual(phone.store.playlist(id)?.versionKeys, [key + "_r2", key])
        try await phone.sync(server)
        let other = Phone("other")
        defer { try? FileManager.default.removeItem(at: other.dir) }
        try await other.sync(server)
        XCTAssertEqual(other.store.playlist(id)?.versionKeys, [key + "_r2", key])
    }

    func testPendingEditsKeepLocalPlaylistAgainstConflict() async throws {
        let phone = Phone("pending")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let server = MemorySyncServer()
        let a = makeTrack("sc:1", "A")
        let b = makeTrack("sc:2", "B")
        let id = try XCTUnwrap(phone.store.create(name: "A", tracks: [a, a, b], preserveOccurrences: true))
        try await phone.sync(server)
        let key = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        guard case var .object(header)? = phone.engine.journal.value("playlist", id),
              case var .object(item)? = phone.engine.journal.value("playlist_item", key) else { return XCTFail() }
        phone.tick()
        phone.store.rename(id, to: "На телефоне")
        _ = phone.store.removeAt([PlaylistSpot(index: 0, track: a)], from: id)
        header["name"] = .string("На компьютере")
        item["position"] = .int(5)
        let remote = makeTrack(a.ref, "A", title: "Первая копия (Live)")
        item["track"] = .encode(remote)
        let incoming = [
            SyncChange(type: "playlist", key: id, value: .object(header), rev: 501),
            SyncChange(type: "playlist_item", key: key, value: .object(item), rev: 502),
        ]
        phone.engine.apply(incoming)
        let local = try XCTUnwrap(phone.store.playlist(id))
        XCTAssertEqual(local.name, "На телефоне")
        XCTAssertEqual(local.tracks, [a, b])
        let url = phone.dir.appendingPathComponent("collections.json")
        let saved = try JSONDecoder().decode(StoredCollections.self, from: Data(contentsOf: url))
        let backup = try XCTUnwrap(saved.versions.first { $0.kind == "conflict" })
        XCTAssertEqual(backup.list.name, "На компьютере")
        XCTAssertEqual(backup.list.tracks, [a, b, remote])
        XCTAssertEqual(backup.list.versionKeys?.last, key)
        let reopened = Phone("pending", dir: phone.dir)
        XCTAssertEqual(reopened.store.playlist(id), local)
    }

    func testUnverifiedSessionCannotMutateOrAdvanceSyncCursor() async throws {
        var session = fixtureListeningSession()
        let phone = Phone("unverified", listeningSession: { session })
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let server = MemorySyncServer()
        let id = try XCTUnwrap(phone.store.create(name: "Original", tracks: [makeTrack("sc:1", "A")]))
        try await phone.sync(server)
        let before = phone.engine.journal
        let original = try XCTUnwrap(phone.store.playlist(id))
        let file = phone.dir.appendingPathComponent("collections.json")
        let bytes = try Data(contentsOf: file)
        var remote = original
        remote.name = "Remote"
        guard case var .object(header)? = before.value("playlist", id) else { return XCTFail() }
        header["name"] = .string(remote.name)
        let changes = [SyncChange(type: "playlist", key: id, value: .object(header), rev: before.pulledRev + 1)]
        session = fixtureListeningSession(.unverified, epoch: 1)
        XCTAssertFalse(phone.store.applySynced(upsert: [remote]))
        XCTAssertFalse(phone.store.applySynced(upsert: [], remove: [id]))
        XCTAssertFalse(phone.store.applySynced(upsert: [], conflicts: [remote]))
        XCTAssertTrue(phone.store.applySynced(upsert: [original])) // genuine no-op is still safe
        XCTAssertTrue(phone.store.applySynced(upsert: [], remove: ["missing"]))
        XCTAssertEqual(phone.engine.apply(changes), 0)
        XCTAssertEqual(phone.engine.journal, before)
        XCTAssertEqual(phone.store.playlist(id), original)
        XCTAssertEqual(try Data(contentsOf: file), bytes)
        session = fixtureListeningSession(epoch: 2)
        XCTAssertGreaterThan(phone.engine.apply(changes), 0)
        XCTAssertEqual(phone.store.playlist(id)?.name, remote.name)
        let saved = try JSONDecoder().decode(StoredCollections.self, from: Data(contentsOf: file))
        XCTAssertEqual(saved.versions.first?.owner, "guest")
        XCTAssertEqual(saved.versions.first?.list.name, original.name)
    }

    func testSyncSessionSwitchBeforeWritePreservesOriginal() throws {
        var session = fixtureListeningSession()
        let phone = Phone("switch", listeningSession: { session })
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let id = try XCTUnwrap(phone.store.create(name: "Original", tracks: [makeTrack("sc:1", "A")]))
        let original = try XCTUnwrap(phone.store.playlist(id))
        let file = phone.dir.appendingPathComponent("collections.json")
        let bytes = try Data(contentsOf: file)
        var remote = original
        remote.name = "Remote"
        phone.store.now = {
            session = fixtureListeningSession(.account(String(repeating: "a", count: 64)), epoch: 1)
            return 10
        }
        XCTAssertFalse(phone.store.applySynced(upsert: [remote]))
        XCTAssertEqual(phone.store.playlist(id), original)
        XCTAssertEqual(try Data(contentsOf: file), bytes)
    }

    func testLegacyCopiesSurviveRestartEditAndRemoteRemoval() throws {
        let phone = Phone("legacy")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let a = makeTrack("sc:1", "A")
        let id = try XCTUnwrap(phone.store.create(name: "Первый", tracks: [a, a], preserveOccurrences: true))
        let original = try XCTUnwrap(phone.store.playlist(id))
        let url = phone.dir.appendingPathComponent("collections.json")
        let old = ["manual", "beforeRestore"].map {
            StoredCollections.Backup(id: UUID(), owner: "guest", kind: $0, savedAt: 123, list: original)
        }
        var file = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        file["versions"] = try JSONSerialization.jsonObject(with: JSONEncoder().encode(old))
        try JSONSerialization.data(withJSONObject: file).write(to: url)
        let reopened = Phone("legacy", dir: phone.dir)
        XCTAssertFalse(reopened.store.degraded)
        reopened.store.rename(id, to: "После обновления")
        XCTAssertTrue(reopened.store.applySynced(upsert: [], remove: [id]))
        let saved = try JSONDecoder().decode(StoredCollections.self, from: Data(contentsOf: url))
        XCTAssertEqual(Array(saved.versions.dropFirst()), old)
        let backup = try XCTUnwrap(saved.versions.first)
        XCTAssertEqual(backup.kind, "beforeSync")
        XCTAssertEqual(backup.list.name, "После обновления")
        XCTAssertEqual(backup.list.versionKeys, PlaylistItemIDs.keys(original))
        XCTAssertNil(reopened.store.playlist(id))
    }

    func testSyncRequiresAtomicWriteBeforeCursorAdvance() async throws {
        let server = MemorySyncServer()
        let phone = Phone("disk")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let id = try XCTUnwrap(phone.store.create(name: "Первая", tracks: [makeTrack("sc:1", "A")]))
        try await phone.sync(server)
        phone.tick()
        phone.store.rename(id, to: "Вторая")
        phone.store.rename(id, to: "Третья")
        try await phone.sync(server)
        let current = try XCTUnwrap(phone.store.playlist(id))
        let url = phone.dir.appendingPathComponent("collections.json")
        try FileManager.default.removeItem(at: url)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        XCTAssertEqual(phone.store.playlist(id), current)
        let before = phone.engine.journal
        guard case var .object(header)? = before.value("playlist", id) else { return XCTFail() }
        header["name"] = .string("С сервера")
        let changes = [SyncChange(type: "playlist", key: id, value: .object(header), rev: before.pulledRev + 2)]
        XCTAssertEqual(phone.engine.apply(changes), 0)
        XCTAssertEqual(phone.engine.journal, before)
        XCTAssertEqual(phone.store.playlist(id), current)
        try FileManager.default.removeItem(at: url)
        XCTAssertGreaterThan(phone.engine.apply(changes), 0)
        XCTAssertEqual(phone.store.playlist(id)?.name, "С сервера")
        let saved = try JSONDecoder().decode(StoredCollections.self, from: Data(contentsOf: url))
        XCTAssertEqual(saved.versions.first?.kind, "beforeSync")
        XCTAssertEqual(saved.versions.first?.list.name, current.name)
    }

    func testOrderMathKeepsKnownPositions() {
        XCTAssertEqual(PlaylistOrder.positions([]), [])
        XCTAssertEqual(PlaylistOrder.positions([nil, nil, nil]), [0, 1, 2])
        XCTAssertEqual(PlaylistOrder.positions([0, 1, 2, 3]), [0, 1, 2, 3])
        // перенос: 3 встал в начало — двигается только он
        XCTAssertEqual(PlaylistOrder.positions([3, 0, 1, 2]), [-1, 0, 1, 2])
        XCTAssertEqual(PlaylistOrder.positions([0, nil, 1]), [0, 0.5, 1])
        XCTAssertEqual(PlaylistOrder.positions([5, nil, nil]), [5, 6, 7])
        let tight = PlaylistOrder.positions([1, 1, 1])
        XCTAssertTrue(zip(tight, tight.dropFirst()).allSatisfy { $0 < $1 }, "\(tight)")
        XCTAssertEqual(PlaylistOrder.json(2.0), .int(2))
        XCTAssertEqual(PlaylistOrder.json(2.5), .double(2.5))
        XCTAssertEqual(PlaylistOrder.itemId(playlist: "pl_a", ref: "sc:1"), PlaylistOrder.itemId(playlist: "pl_a", ref: "sc:1"))
        XCTAssertNotEqual(PlaylistOrder.itemId(playlist: "pl_a", ref: "sc:1"), PlaylistOrder.itemId(playlist: "pl_b", ref: "sc:1"))
    }
}

#if targetEnvironment(simulator)
/// SVC-01. Переходник к одноразовому FastAPI из shared/studio/sync_pair.py.
private actor PairedTransport: SyncTransport {
    let folder: URL
    private var seq = 0
    init(_ folder: URL) { self.folder = folder }

    func exchange(_ data: Data) async throws -> Data {
        seq += 1
        let file = folder.appendingPathComponent("ios-\(seq)")
        try data.write(to: file.appendingPathExtension("request"), options: .atomic)
        let reply = file.appendingPathExtension("reply")
        for _ in 0 ..< 1200 {
            if FileManager.default.fileExists(atPath: reply.path) { return try Data(contentsOf: reply) }
            try await Task.sleep(for: .milliseconds(80))
        }
        throw URLError(.timedOut)
    }

    func push(_ ops: [SyncOp]) async throws -> SyncPushReply {
        let result = try await exchange(JSONEncoder().encode(["ops": ops]))
        return try JSONDecoder().decode(SyncPushReply.self, from: result)
    }

    private struct Page: Decodable {
        let rev: Int
        let changes: [SyncChange]
        let more: Bool?
    }

    func pull(since: Int) async throws -> SyncPullReply {
        var result = SyncPullReply(rev: since, changes: [])
        for _ in 0 ..< 32 {
            let data = try await exchange(JSONEncoder().encode(["since": result.rev]))
            let page = try JSONDecoder().decode(Page.self, from: data)
            result.changes += page.changes
            result.rev = page.rev
            if page.more != true { return result }
        }
        throw URLError(.badServerResponse)
    }

    func plays(_ plays: [PlayUpload]) async throws -> Int { throw URLError(.unsupportedURL) }
}

extension PlaylistSyncTests {
    func testPairedReconnect() async throws {
        guard let path = ProcessInfo.processInfo.environment["SONAR_SYNC_PAIR"], path.hasPrefix("/") else {
            throw XCTSkip("SVC-01 запускается с Android и временным FastAPI")
        }
        let transport = PairedTransport(URL(fileURLWithPath: path))
        let phone = Phone("apple-pair")
        defer { try? FileManager.default.removeItem(at: phone.dir) }
        let a = makeTrack("sc:1", "One")
        let tracks = [a, makeTrack("sc:2", "Two"), a, makeTrack("sc:3", "Three")]
        let id = try XCTUnwrap(phone.store.create(name: "SVC-01", tracks: tracks, preserveOccurrences: true))
        do {
            try await phone.sync(transport)
            XCTFail("Первое подтверждение не должно дойти")
        } catch is DecodingError {}
        XCTAssertGreaterThan(phone.engine.journal.pendingCount, 0)
        let reopened = Phone("apple-pair", dir: phone.dir)
        XCTAssertEqual(reopened.refs, tracks.map(\.ref))
        try await reopened.sync(transport)
        XCTAssertEqual(reopened.engine.journal.pendingCount, 0)
        _ = try await transport.exchange(Data(#"{"phase":"replayed"}"#.utf8))
        try await reopened.sync(transport)
        XCTAssertEqual(reopened.refs, ["sc:2", "sc:1", "sc:3"])
        let first = PlaylistOrder.itemId(playlist: id, ref: a.ref)
        let journal = reopened.engine.journal
        XCTAssertEqual(journal.value("playlist_item", first), .null)
        guard case .object? = journal.value("playlist_item", first + "_r2") else {
            return XCTFail("Потерян ключ второго вхождения")
        }
        let final = Phone("apple-pair", dir: phone.dir)
        XCTAssertEqual(final.refs, reopened.refs)
        let report = try await final.sync(transport)
        XCTAssertEqual(report.pushed, 0)
        XCTAssertEqual(report.pulled, 0)
        _ = try await transport.exchange(JSONEncoder().encode(["revision": final.engine.journal.pulledRev]))
    }
}
#endif
