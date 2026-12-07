import SQLite3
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
        let loaded = db.load()
        XCTAssertTrue(loaded.complete)
        XCTAssertEqual(loaded.rows.liked.map(\.artist), ["A"])
        XCTAssertEqual(loaded.rows.likedAt, ["sc:1": 5])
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

    // MARK: - Сбой чтения не должен выглядеть как «пусто»

    private func rawExec(_ url: URL, _ sql: String, file: StaticString = #filePath, line: UInt = #line) {
        var raw: OpaquePointer?
        XCTAssertEqual(sqlite3_open(url.path, &raw), SQLITE_OK, file: file, line: line)
        XCTAssertEqual(sqlite3_exec(raw, sql, nil, nil, nil), SQLITE_OK, file: file, line: line)
        sqlite3_close(raw)
    }

    func testTrackWithBrokenJsonIsRebuiltFromColumns() throws {
        let dir = tempDirectory()
        let url = dir.appendingPathComponent("x.sqlite")
        let db = try XCTUnwrap(LibraryDB(url: url))
        let track = makeTrack("sc:1", "Артист", title: "Название", durationMs: 123_000)
        XCTAssertTrue(db.save(LibraryDB.Rows(liked: [track, makeTrack("sc:2", "B")], likedAt: ["sc:1": 5])))
        rawExec(url, "UPDATE tracks SET json = '{мусор', cover_url = 'https://c/1.jpg' WHERE ref = 'sc:1'")

        let loaded = db.load()
        XCTAssertTrue(loaded.complete)
        XCTAssertEqual(loaded.rebuilt, 1)
        XCTAssertEqual(loaded.rows.liked.map(\.ref), ["sc:1", "sc:2"], "трек не потерян, порядок прежний")
        let rebuilt = try XCTUnwrap(loaded.rows.liked.first)
        XCTAssertEqual(rebuilt.title, "Название")
        XCTAssertEqual(rebuilt.artist, "Артист")
        XCTAssertEqual(rebuilt.durationMs, 123_000)
        XCTAssertEqual(rebuilt.coverURL, "https://c/1.jpg")
        XCTAssertTrue(rebuilt.available)
        XCTAssertEqual(loaded.rows.likedAt, ["sc:1": 5])
    }

    /// Версия схемы текущая, но у `likes` нет `pos`: база открывается, а чтение Любимых не готовится.
    private func makeDatabaseWithoutLikesPos(at url: URL) {
        rawExec(url, """
        CREATE TABLE likes (ref TEXT PRIMARY KEY, kind TEXT NOT NULL DEFAULT 'track', added_at INTEGER);
        CREATE TABLE tracks (ref TEXT PRIMARY KEY, title TEXT NOT NULL, artist TEXT NOT NULL, duration_ms INTEGER NOT NULL,
                             cover_url TEXT, json TEXT NOT NULL);
        CREATE TABLE track_prefs (ref TEXT PRIMARY KEY, speed REAL, sound_json TEXT, source TEXT, moods TEXT);
        CREATE TABLE dislikes (ref TEXT PRIMARY KEY, added_at INTEGER);
        INSERT INTO tracks (ref, title, artist, duration_ms, json) VALUES ('sc:1', 'T', 'A', 1, '{}');
        PRAGMA user_version = \(LibraryDB.schemaVersion);
        """)
    }

    private func rowCount(_ url: URL, table: String) -> Int {
        var raw: OpaquePointer?
        XCTAssertEqual(sqlite3_open_v2(url.path, &raw, SQLITE_OPEN_READONLY, nil), SQLITE_OK)
        defer { sqlite3_close(raw) }
        var stmt: OpaquePointer?
        defer { sqlite3_finalize(stmt) }
        XCTAssertEqual(sqlite3_prepare_v2(raw, "SELECT COUNT(*) FROM \(table)", -1, &stmt, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_step(stmt), SQLITE_ROW)
        return Int(sqlite3_column_int64(stmt, 0))
    }

    private func degradedJson(_ tracks: [Track]) throws -> Data {
        let liked = String(decoding: try JSONEncoder().encode(tracks), as: UTF8.self)
        return Data(#"{"liked": \#(liked), "degraded": true}"#.utf8)
    }

    func testUnreadableDatabaseMarksLibraryDegradedAndSavesToJson() throws {
        let dir = tempDirectory()
        makeDatabaseWithoutLikesPos(at: LibraryStore.databaseURL(for: json(dir)))

        let store = LibraryStore(file: json(dir))
        XCTAssertTrue(store.degraded, "база не дочиталась — медиатека не знает своего состояния")
        XCTAssertTrue(store.liked.isEmpty)
        XCTAssertFalse(LikesSyncAdapter(library: store, now: { 0 }).canScan, "синк снимок не снимает")

        store.toggleLike(makeTrack("sc:9", "Z"))
        let data = try Data(contentsOf: json(dir))
        let snapshot = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(snapshot["degraded"] as? Bool, true, "запись ушла в JSON, а не в базу")
        XCTAssertTrue(store.degraded, "флаг до перезапуска не снимается")
    }

    func testLegacyJsonWithUnreadableDatabaseStaysInMemoryAndFileStays() throws {
        let dir = tempDirectory()
        let dbURL = LibraryStore.databaseURL(for: json(dir))
        makeDatabaseWithoutLikesPos(at: dbURL)
        try degradedJson([makeTrack("sc:c", "C")]).write(to: json(dir))

        let store = LibraryStore(file: json(dir))
        let files = FileManager.default
        XCTAssertTrue(files.fileExists(atPath: json(dir).path), "JSON — единственная копия нового, не убираем")
        XCTAssertFalse(files.fileExists(atPath: LibraryStore.migratedURL(for: json(dir)).path), "в .migrated не переехал")
        XCTAssertEqual(store.liked.map(\.ref), ["sc:c"], "в памяти слияние")
        XCTAssertTrue(store.degraded)
        XCTAssertFalse(LikesSyncAdapter(library: store, now: { 0 }).canScan)
        XCTAssertEqual(rowCount(dbURL, table: "likes"), 0, "в базу ничего не писали")
    }

    func testLikeFromUnreadableSessionReachesHealedDatabaseOnNextLaunch() throws {
        let dir = tempDirectory()
        let dbURL = LibraryStore.databaseURL(for: json(dir))
        makeDatabaseWithoutLikesPos(at: dbURL)
        do {
            let session = LibraryStore(file: json(dir))
            XCTAssertTrue(session.degraded)
            session.toggleLike(makeTrack("sc:9", "Z"))
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: json(dir).path), "лайк лежит в JSON")

        rawExec(dbURL, "ALTER TABLE likes ADD COLUMN pos INTEGER NOT NULL DEFAULT 0")
        let healed = LibraryStore(file: json(dir))
        XCTAssertFalse(healed.degraded, "база читается — флаг не держится")
        XCTAssertEqual(healed.liked.map(\.ref), ["sc:9"], "лайк из неполной сессии в Любимых")
        XCTAssertTrue(LikesSyncAdapter(library: healed, now: { 0 }).canScan)
        XCTAssertFalse(FileManager.default.fileExists(atPath: json(dir).path), "JSON переехал в базу")
        XCTAssertTrue(FileManager.default.fileExists(atPath: LibraryStore.migratedURL(for: json(dir)).path))
        XCTAssertEqual(LibraryStore(file: json(dir)).liked.map(\.ref), ["sc:9"], "и после ещё одного запуска")
    }

    func testBrokenTrackJsonKeepsTrackButMarksLibraryDegraded() throws {
        let dir = tempDirectory()
        let dbURL = LibraryStore.databaseURL(for: json(dir))
        let first = LibraryStore(file: json(dir))
        first.toggleLike(makeTrack("sc:1", "Артист", title: "Название"))
        rawExec(dbURL, "UPDATE tracks SET json = '{мусор' WHERE ref = 'sc:1'")

        let store = LibraryStore(file: json(dir))
        XCTAssertEqual(store.liked.map(\.ref), ["sc:1"], "трек виден в интерфейсе")
        XCTAssertEqual(store.liked.first?.title, "Название")
        XCTAssertTrue(store.degraded, "урезанный трек нельзя слать в синк как правку")
        XCTAssertFalse(LikesSyncAdapter(library: store, now: { 0 }).canScan)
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
