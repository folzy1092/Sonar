import XCTest
@testable import Sonar

// Строки `like` с `kind` album / artist — в обоих местах с ПК. Общий пример —
// `windows/src/lib/like-sync.fixture.json`: альбом и исполнитель приходят, уходят обратно с теми же ключами,
// удаление и повтор работают.

@MainActor
final class LikeSyncTests: XCTestCase {
    private struct Rig {
        let library: LibraryStore
        let store: PlaylistStore
        let adapter: LikesSyncAdapter
    }

    private func rig() -> Rig {
        let dir = tempDirectory()
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        let store = PlaylistStore(file: dir.appendingPathComponent("collections.json"))
        let adapter = LikesSyncAdapter(library: library, playlists: store, now: { 1_800_000_000_000 })
        return Rig(library: library, store: store, adapter: adapter)
    }

    private func fixture() throws -> JSONValue {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("windows/src/lib/like-sync.fixture.json")
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "нет общего примера рядом с тестами")
        return try JSONValue(data: Data(contentsOf: url))
    }

    private func changes(_ json: JSONValue) -> [SyncChange] {
        json["rows"].items.map {
            SyncChange(type: $0["type"].string ?? "", key: $0["key"].string ?? "", value: $0["value"], rev: 1)
        }
    }

    func testFixtureRowsLandInStore() throws {
        let r = rig()
        for change in changes(try fixture()) {
            XCTAssertTrue(r.adapter.apply(change, journal: SyncJournal()))
        }
        XCTAssertEqual(r.store.albums.map(\.album.ref), ["ymalb:9"])
        XCTAssertEqual(r.store.albums.first?.album.title, "Come Over")
        XCTAssertEqual(r.store.albums.first?.addedAt, 1_764_500_000_000)
        XCTAssertEqual(r.store.artists.map(\.artist.ref), ["yma:5"])
        XCTAssertEqual(r.store.artists.first?.addedAt, 1_764_400_000_000)
    }

    func testSnapshotReturnsSameKindsAndRefs() throws {
        let r = rig()
        for change in changes(try fixture()) { _ = r.adapter.apply(change, journal: SyncJournal()) }
        let snap = r.adapter.snapshot(journal: SyncJournal())
        let album = try XCTUnwrap(snap[SyncKey("like", "ymalb:9")])
        XCTAssertEqual(album["kind"].string, "album")
        XCTAssertEqual(album["added_at"].int64, 1_764_500_000_000)
        XCTAssertEqual(album["album"]["ref"].string, "ymalb:9")
        let artist = try XCTUnwrap(snap[SyncKey("like", "yma:5")])
        XCTAssertEqual(artist["kind"].string, "artist")
        XCTAssertEqual(artist["artist"]["ref"].string, "yma:5")
    }

    func testNullRemovesAlbum() throws {
        let r = rig()
        let fx = try fixture()
        for change in changes(fx) { _ = r.adapter.apply(change, journal: SyncJournal()) }
        let gone = SyncChange(type: "like", key: fx["removed"]["key"].string ?? "", value: .null, rev: 2)
        XCTAssertTrue(r.adapter.apply(gone, journal: SyncJournal()))
        XCTAssertTrue(r.store.albums.isEmpty)
        XCTAssertEqual(r.store.artists.count, 1, "исполнитель остался")
    }

    func testRepeatDoesNotDuplicate() throws {
        let r = rig()
        let rows = changes(try fixture())
        for _ in 0 ..< 2 {
            for change in rows { _ = r.adapter.apply(change, journal: SyncJournal()) }
        }
        XCTAssertEqual(r.store.albums.count, 1)
        XCTAssertEqual(r.store.artists.count, 1)
    }

    func testNewerAlbumGoesFirstAndLocalOnesSurvive() throws {
        let r = rig()
        r.store.applySynced(albums: [SavedAlbum(album: makeAlbum("ymalb:1", "A"), addedAt: 100)])
        for change in changes(try fixture()) { _ = r.adapter.apply(change, journal: SyncJournal()) }
        XCTAssertEqual(r.store.albums.map(\.album.ref), ["ymalb:9", "ymalb:1"], "новые сверху, локальный не удалён")
    }

    func testRowWithoutCardAndWithoutLocalIsRejected() {
        let r = rig()
        let change = SyncChange(type: "like", key: "ymalb:77",
                                value: .object(["kind": .string("album"), "added_at": .int(5)]), rev: 1)
        XCTAssertFalse(r.adapter.apply(change, journal: SyncJournal()))
        XCTAssertTrue(r.store.albums.isEmpty)
    }

    // MARK: на движке синка

    private func engine(_ r: Rig, file: URL? = nil, withPlaylists: Bool = true) -> SyncEngine {
        let adapter = withPlaylists ? r.adapter
            : LikesSyncAdapter(library: r.library, playlists: nil, now: { 1_800_000_000_000 })
        return SyncEngine(deviceId: "ios", adapters: [adapter], file: file, now: { 1_800_000_000_000 })
    }

    private func albumRow(_ ref: String, at: Int, card: JSONValue? = nil, rev: Int = 1) -> SyncChange {
        let body: JSONValue = card ?? JSONValue.encode(makeAlbum(ref, "A"))
        return SyncChange(type: "like", key: ref,
                          value: .object(["kind": .string("album"), "added_at": .int(at), "album": body]), rev: rev)
    }

    func testAppliedRowsDoNotEchoBack() throws {
        let r = rig()
        let e = engine(r)
        XCTAssertEqual(e.apply(changes(try fixture())), 2)
        XCTAssertEqual(e.scan(), 0, "пришедшее не считается своим изменением")
        XCTAssertTrue(e.pendingOps().ops.isEmpty)
    }

    func testRemovingAlbumLocallyGoesOutAsNull() throws {
        let r = rig()
        let e = engine(r)
        e.apply(changes(try fixture()))
        XCTAssertFalse(r.store.toggleSave(makeAlbum("ymalb:9", "Gentle Bones")), "второй вызов — убрать")
        XCTAssertEqual(e.scan(), 1)
        let op = try XCTUnwrap(e.pendingOps().ops.first { $0.type == "like" && $0.key == "ymalb:9" })
        XCTAssertTrue(op.value.isNull)
    }

    func testLocalAlbumSurvivesForeignRowWithoutCard() throws {
        let r = rig()
        let file = tempDirectory().appendingPathComponent("sync.json")
        // телефон ещё не умел хранить альбомы: строка без карточки легла в журнал «чужой»
        let old = engine(r, file: file, withPlaylists: false)
        let bare = SyncChange(type: "like", key: "ymalb:1",
                              value: .object(["kind": .string("album"), "added_at": .int(5)]), rev: 1)
        XCTAssertEqual(old.apply([bare]), 0)
        // потом такой же альбом появился у самого телефона
        r.store.applySynced(albums: [SavedAlbum(album: makeAlbum("ymalb:1", "A"), addedAt: 100)])
        let e = engine(r, file: file)
        e.replayForeign()
        XCTAssertEqual(r.store.albums.map(\.album.ref), ["ymalb:1"], "локальный не потерян")
        let op = try XCTUnwrap(e.pendingOps().ops.first { $0.key == "ymalb:1" })
        XCTAssertFalse(op.value.isNull, "и уходит наружу с карточкой")
        XCTAssertEqual(op.value["album"]["ref"].string, "ymalb:1")
    }

    func testRepeatedLikeWithNewDateMovesAlbumUp() throws {
        let r = rig()
        let e = engine(r)
        e.apply(changes(try fixture()))
        e.apply([albumRow("ymalb:1", at: 100)])
        XCTAssertEqual(r.store.albums.map(\.album.ref), ["ymalb:9", "ymalb:1"])
        e.apply([albumRow("ymalb:1", at: 1_764_600_000_000, rev: 2)])
        XCTAssertEqual(r.store.albums.map(\.album.ref), ["ymalb:1", "ymalb:9"], "новый added_at — наверх")
        XCTAssertEqual(r.store.albums.count, 2)
    }

    func testCardWithForeignRefIsRejected() {
        let r = rig()
        let wrong = albumRow("ymalb:77", at: 5, card: .encode(makeAlbum("ymalb:9", "A")))
        XCTAssertFalse(r.adapter.apply(wrong, journal: SyncJournal()))
        XCTAssertTrue(r.store.albums.isEmpty)
    }

    func testBrokenCollectionsFileDoesNotTurnAlbumsIntoNull() throws {
        let dir = tempDirectory()
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        let file = dir.appendingPathComponent("collections.json")
        let healthy = PlaylistStore(file: file)
        healthy.applySynced(albums: [SavedAlbum(album: makeAlbum("ymalb:1", "A"), addedAt: 100)])
        let e0 = SyncEngine(deviceId: "ios", adapters: [LikesSyncAdapter(library: library, playlists: healthy, now: { 1 })],
                            file: dir.appendingPathComponent("sync.json"), now: { 1 })
        XCTAssertEqual(e0.scan(), 1)
        try Data("не json".utf8).write(to: file)
        let broken = PlaylistStore(file: file)
        XCTAssertTrue(broken.degraded)
        let e1 = SyncEngine(deviceId: "ios", adapters: [LikesSyncAdapter(library: library, playlists: broken, now: { 1 })],
                            file: dir.appendingPathComponent("sync.json"), now: { 1 })
        XCTAssertEqual(e1.scan(), 0, "альбом не стал удалением")
    }
}
