import XCTest
@testable import Sonar

/// Медиатека в SQLite (`LibraryDB`) и переезд со старого `library.json`.
@MainActor
final class LibraryDBTests: XCTestCase {
    private func json(_ dir: URL) -> URL { dir.appendingPathComponent("library.json") }

    func testOldJsonMovesIntoDatabase() throws {
        let dir = tempDirectory()
        let track = makeTrack("sc:1", "A")
        let liked = String(decoding: try JSONEncoder().encode([track, makeTrack("ym:2", "B")]), as: UTF8.self)
        let old = #"{"liked": \#(liked), "speeds": {"sc:1": 1.25}, "disliked": ["sc:9"], "likedAt": {"sc:1": 7000}, "sources": {"sc:1": "ym"}}"#
        try Data(old.utf8).write(to: json(dir))

        let store = LibraryStore(file: json(dir))
        XCTAssertEqual(store.liked.map(\.ref), ["sc:1", "ym:2"])
        XCTAssertEqual(store.sound(for: "sc:1"), TrackSound(rate: 1.25), "старая скорость — звук трека")
        XCTAssertEqual(store.likedAt["sc:1"], 7000)
        XCTAssertEqual(store.disliked, ["sc:9"])
        XCTAssertEqual(store.source(for: "sc:1"), .ym)

        let files = FileManager.default
        XCTAssertFalse(files.fileExists(atPath: json(dir).path), "JSON убран с дороги")
        XCTAssertTrue(files.fileExists(atPath: LibraryStore.migratedURL(for: json(dir)).path), "копия осталась")
        XCTAssertTrue(files.fileExists(atPath: LibraryStore.databaseURL(for: json(dir)).path))

        let again = LibraryStore(file: json(dir))
        XCTAssertEqual(again.liked, store.liked, "после перезапуска — из базы")
        XCTAssertEqual(again.sound(for: "sc:1"), TrackSound(rate: 1.25))
        XCTAssertEqual(again.likedAt, store.likedAt)
    }

    func testRoundTripKeepsEverything() {
        let dir = tempDirectory()
        let store = LibraryStore(file: json(dir))
        var clock = 1000
        store.now = { clock += 1; return clock }
        for ref in ["sc:c", "sc:b", "sc:a"] { store.toggleLike(makeTrack(ref, "A", title: "Т «\(ref)» 'кавычки'")) }
        store.moveLiked(fromOffsets: [2], toOffset: 0)
        let sound = TrackSound(rate: 0.85, pitch: -2, reverb: 0.3, eq: [1, 0, -1], space: 8)
        store.rememberSound(sound, for: "sc:a")
        store.rememberSource(.ym, for: "sc:b")
        store.toggleDislike(makeTrack("ym:7", "B"))

        let reloaded = LibraryStore(file: json(dir))
        XCTAssertEqual(reloaded.liked.map(\.ref), ["sc:c", "sc:a", "sc:b"], "свой порядок Любимых")
        XCTAssertEqual(reloaded.liked, store.liked, "трек целиком, с кавычками в названии")
        XCTAssertEqual(reloaded.likedAt, store.likedAt)
        XCTAssertEqual(reloaded.sound(for: "sc:a"), sound.normalized())
        XCTAssertEqual(reloaded.source(for: "sc:b"), .ym)
        XCTAssertEqual(reloaded.disliked, ["ym:7"])
        XCTAssertFalse(FileManager.default.fileExists(atPath: json(dir).path), "JSON больше не пишется")
    }

    func testBrokenJsonIsLeftAlone() throws {
        let dir = tempDirectory()
        try Data("{oops".utf8).write(to: json(dir))
        let store = LibraryStore(file: json(dir))
        XCTAssertTrue(store.liked.isEmpty)
        XCTAssertTrue(FileManager.default.fileExists(atPath: json(dir).path), "битый файл не трогаем — разбираться руками")
    }

    func testJsonFromOldBuildIsImportedAgain() throws {
        let dir = tempDirectory()
        LibraryStore(file: json(dir)).toggleLike(makeTrack("sc:1", "A"))
        // откатились на старую сборку, она написала свой JSON, снова обновились — берём свежий файл
        let liked = String(decoding: try JSONEncoder().encode([makeTrack("ym:5", "C")]), as: UTF8.self)
        try Data(#"{"liked": \#(liked)}"#.utf8).write(to: json(dir))
        XCTAssertEqual(LibraryStore(file: json(dir)).liked.map(\.ref), ["ym:5"])
    }

    func testDuplicateRefsInSnapshotKeepFirst() throws {
        let dir = tempDirectory()
        let db = try XCTUnwrap(LibraryDB(url: dir.appendingPathComponent("x.sqlite")))
        let rows = LibraryDB.Rows(liked: [makeTrack("sc:1", "A"), makeTrack("sc:1", "B")], likedAt: ["sc:1": 5])
        XCTAssertTrue(db.save(rows))
        XCTAssertEqual(db.load().liked.map(\.artist), ["A"])
        XCTAssertEqual(db.load().likedAt, ["sc:1": 5])
    }

    func testWithoutDatabaseLibraryIsDegradedAndReadsMigratedCopy() throws {
        let dir = tempDirectory()
        LibraryStore(file: json(dir)).toggleLike(makeTrack("sc:1", "A"))
        let liked = String(decoding: try JSONEncoder().encode([makeTrack("sc:1", "A")]), as: UTF8.self)
        try Data(#"{"liked": \#(liked)}"#.utf8).write(to: LibraryStore.migratedURL(for: json(dir)))
        // база не открывается: на её месте папка
        let files = FileManager.default
        let dbURL = LibraryStore.databaseURL(for: json(dir))
        try files.removeItem(at: dbURL)
        try files.createDirectory(at: dbURL, withIntermediateDirectories: true)

        let store = LibraryStore(file: json(dir))
        XCTAssertTrue(store.degraded)
        XCTAssertEqual(store.liked.map(\.ref), ["sc:1"], "JSON уже переехал — читаем копию .migrated")
        XCTAssertFalse(LikesSyncAdapter(library: store, now: { 0 }).canScan, "неполная медиатека не шлёт снимок")
    }

    func testDegradedJsonOnlyAddsToFullDatabase() throws {
        let dir = tempDirectory()
        let store = LibraryStore(file: json(dir))
        for ref in ["sc:a", "sc:b"] { store.toggleLike(makeTrack(ref, "A")) }
        XCTAssertFalse(store.degraded)
        XCTAssertTrue(LikesSyncAdapter(library: store, now: { 0 }).canScan)
        // запуск без базы оставил JSON только с новым лайком
        let liked = String(decoding: try JSONEncoder().encode([makeTrack("sc:c", "C")]), as: UTF8.self)
        try Data(#"{"liked": \#(liked), "disliked": ["ym:9"], "degraded": true}"#.utf8).write(to: json(dir))

        let reopened = LibraryStore(file: json(dir))
        // новый лайк встаёт в начало (b, a), то, чего в базе нет, — дописывается в конец
        XCTAssertEqual(reopened.liked.map(\.ref), ["sc:b", "sc:a", "sc:c"], "база не затёрта, новое дописано")
        XCTAssertEqual(reopened.disliked, ["ym:9"])
    }

    func testMergeKeepsDatabaseValues() {
        let stored = LibraryDB.Rows(liked: [makeTrack("sc:1", "A")], likedAt: ["sc:1": 1], sources: ["sc:1": "ym"])
        let legacy = LibraryDB.Rows(liked: [makeTrack("sc:2", "B"), makeTrack("sc:1", "X")],
                                    likedAt: ["sc:1": 9, "sc:2": 2], sources: ["sc:1": "sc"], disliked: ["sc:7"])
        let merged = LibraryStore.merge(stored, legacy)
        XCTAssertEqual(merged.liked.map(\.artist), ["A", "B"])
        XCTAssertEqual(merged.likedAt, ["sc:1": 1, "sc:2": 2])
        XCTAssertEqual(merged.sources, ["sc:1": "ym"])
        XCTAssertEqual(merged.disliked, ["sc:7"])
    }
}
