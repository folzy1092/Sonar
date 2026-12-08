import Foundation
import SQLite3

/// Медиатека на телефоне в SQLite по DB.md (без `user_id` и `rev`: на телефоне один пользователь, ревизии ведёт
/// журнал синка). Таблицы — те же имена и столбцы, что у клиента ПК (`store/mod.rs`):
/// `likes` (+ `pos` — свой порядок Любимых), `tracks` (+ `json` — трек целиком), `track_prefs`, `dislikes`.
/// Пишется снимком в одной транзакции: строк — единицы тысяч, это миллисекунды.
/// Зеркало на Android — `android/.../core/storage/LibraryDB.kt`; схема — `docs/DB.md`, менять во всех местах.
final class LibraryDB {
    /// Всё, что держит `LibraryStore`, в виде строк базы.
    struct Rows: Equatable {
        var liked: [Track] = []
        var likedAt: [String: Int] = [:]
        var sounds: [String: TrackSound] = [:]
        /// ref → ключ сервиса «Играть из».
        var sources: [String: String] = [:]
        /// ref → свои теги настроения (`TrackMoods.keys`).
        var moods: [String: [String]] = [:]
        var disliked: [String] = []
    }

    /// 2 — `track_prefs.moods` (свои теги настроения, 2026-12-03).
    static let schemaVersion: Int32 = 2

    private var db: OpaquePointer?
    private static let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    /// nil — базу не открыть (нет места, битый файл): `LibraryStore` тогда остаётся на JSON.
    init?(url: URL) {
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        guard sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil) == SQLITE_OK,
              migrate() else {
            sqlite3_close(db)
            return nil
        }
    }

    deinit { sqlite3_close(db) }

    // MARK: - Схема

    private func migrate() -> Bool {
        guard exec("PRAGMA journal_mode = WAL") else { return false }
        let version = userVersion()
        if version >= Self.schemaVersion { return true }
        if version == 1 {
            return exec("BEGIN") && exec("ALTER TABLE track_prefs ADD COLUMN moods TEXT")
                && exec("PRAGMA user_version = \(Self.schemaVersion)") && exec("COMMIT")
        }
        let schema = """
        CREATE TABLE IF NOT EXISTS likes (
            ref TEXT PRIMARY KEY,
            kind TEXT NOT NULL DEFAULT 'track',
            added_at INTEGER,
            pos INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS tracks (
            ref TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            artist TEXT NOT NULL,
            duration_ms INTEGER NOT NULL,
            cover_url TEXT,
            json TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS track_prefs (
            ref TEXT PRIMARY KEY,
            speed REAL,
            sound_json TEXT,
            source TEXT,
            moods TEXT
        );
        CREATE TABLE IF NOT EXISTS dislikes (
            ref TEXT PRIMARY KEY,
            added_at INTEGER
        );
        PRAGMA user_version = \(Self.schemaVersion);
        """
        return exec("BEGIN") && exec(schema) && exec("COMMIT")
    }

    private func userVersion() -> Int32 {
        var stmt: OpaquePointer?
        defer { sqlite3_finalize(stmt) }
        guard sqlite3_prepare_v2(db, "PRAGMA user_version", -1, &stmt, nil) == SQLITE_OK, sqlite3_step(stmt) == SQLITE_ROW else { return 0 }
        return sqlite3_column_int(stmt, 0)
    }

    // MARK: - Чтение

    /// Итог чтения: что прочитано, дочитано ли до конца и сколько треков пришлось собрать из столбцов.
    struct Loaded {
        var rows: Rows
        /// false — хоть один запрос не дошёл до `SQLITE_DONE` (ошибка `prepare` или шага посреди чтения): `rows` неполные,
        /// и принимать их за «библиотека такая» нельзя.
        var complete: Bool
        /// Сколько треков не разобралось из `tracks.json` и собрано из столбцов (название, исполнитель, длина, обложка).
        var rebuilt: Int
    }

    /// Пустая база, дочитанная до конца, — пустые списки и `complete`. Ошибка чтения посреди списка — `complete == false`
    /// (список обрезан на первых строках). Трек с битым JSON не выкидываем, а собираем из столбцов.
    func load() -> Loaded {
        var rows = Rows()
        var rebuilt = 0
        let decoder = JSONDecoder()
        let likesRead = query("""
        SELECT l.ref, l.added_at, t.json, t.title, t.artist, t.duration_ms, t.cover_url
        FROM likes l JOIN tracks t ON t.ref = l.ref ORDER BY l.pos
        """) { stmt in
            guard let ref = Self.text(stmt, 0) else { return }
            if let json = Self.text(stmt, 2), let track = try? decoder.decode(Track.self, from: Data(json.utf8)) {
                rows.liked.append(track)
            } else {
                rows.liked.append(Self.trackFromColumns(stmt, ref: ref))
                rebuilt += 1
            }
            if sqlite3_column_type(stmt, 1) != SQLITE_NULL { rows.likedAt[ref] = Int(sqlite3_column_int64(stmt, 1)) }
        }
        let prefsRead = query("SELECT ref, sound_json, source, moods FROM track_prefs") { stmt in
            guard let ref = Self.text(stmt, 0) else { return }
            if let json = Self.text(stmt, 1), let sound = try? decoder.decode(TrackSound.self, from: Data(json.utf8)) {
                rows.sounds[ref] = sound
            }
            if let source = Self.text(stmt, 2) { rows.sources[ref] = source }
            if let json = Self.text(stmt, 3), let list = try? decoder.decode([String].self, from: Data(json.utf8)) {
                let keys = TrackMoods.normalize(list)
                if !keys.isEmpty { rows.moods[ref] = keys }
            }
        }
        let dislikesRead = query("SELECT ref FROM dislikes ORDER BY ref") { stmt in
            if let ref = Self.text(stmt, 0) { rows.disliked.append(ref) }
        }
        return Loaded(rows: rows, complete: likesRead && prefsRead && dislikesRead, rebuilt: rebuilt)
    }

    /// Минимальный трек из столбцов `tracks` — когда `json` не разобрать. Остальное — как у трека без подробностей.
    private static func trackFromColumns(_ stmt: OpaquePointer?, ref: String) -> Track {
        Track(ref: ref, title: text(stmt, 3) ?? "", artist: text(stmt, 4) ?? "", artists: [], album: nil,
              durationMs: Int(sqlite3_column_int64(stmt, 5)), coverURL: text(stmt, 6), url: nil, explicit: false,
              available: true, plays: nil, tags: nil)
    }

    // MARK: - Запись

    /// Заменить всё содержимое снимком. false — транзакция откатилась, на диске прежний снимок.
    @discardableResult
    func save(_ rows: Rows) -> Bool {
        guard exec("BEGIN IMMEDIATE") else { return false }
        let ok = exec("DELETE FROM likes; DELETE FROM tracks; DELETE FROM track_prefs; DELETE FROM dislikes;")
            && writeLiked(rows) && writePrefs(rows) && writeDislikes(rows)
        return exec(ok ? "COMMIT" : "ROLLBACK") && ok
    }

    private func writeLiked(_ rows: Rows) -> Bool {
        let encoder = JSONEncoder()
        var seen = Set<String>()
        let likes = prepare("INSERT INTO likes (ref, added_at, pos) VALUES (?, ?, ?)")
        let tracks = prepare("INSERT INTO tracks (ref, title, artist, duration_ms, cover_url, json) VALUES (?, ?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(likes); sqlite3_finalize(tracks) }
        guard likes != nil, tracks != nil else { return false }
        for (pos, track) in rows.liked.enumerated() where seen.insert(track.ref).inserted {
            guard let json = try? encoder.encode(track) else { continue }
            let ok = run(likes, [.text(track.ref), rows.likedAt[track.ref].map(Value.int) ?? .null, .int(pos)])
                && run(tracks, [.text(track.ref), .text(track.title), .text(track.artist), .int(track.durationMs),
                                track.coverURL.map(Value.text) ?? .null, .text(String(decoding: json, as: UTF8.self))])
            guard ok else { return false }
        }
        return true
    }

    private func writePrefs(_ rows: Rows) -> Bool {
        let encoder = JSONEncoder()
        let stmt = prepare("INSERT INTO track_prefs (ref, speed, sound_json, source, moods) VALUES (?, ?, ?, ?, ?)")
        defer { sqlite3_finalize(stmt) }
        guard stmt != nil else { return false }
        for ref in Set(rows.sounds.keys).union(rows.sources.keys).union(rows.moods.keys).sorted() {
            let sound = rows.sounds[ref]
            let json = sound.flatMap { try? encoder.encode($0) }.map { String(decoding: $0, as: UTF8.self) }
            let moods = rows.moods[ref].map(TrackMoods.normalize).flatMap { $0.isEmpty ? nil : $0 }
                .flatMap { try? encoder.encode($0) }.map { String(decoding: $0, as: UTF8.self) }
            let values: [Value] = [.text(ref), sound.map { .real($0.rate) } ?? .null,
                                   json.map(Value.text) ?? .null, rows.sources[ref].map(Value.text) ?? .null,
                                   moods.map(Value.text) ?? .null]
            guard run(stmt, values) else { return false }
        }
        return true
    }

    private func writeDislikes(_ rows: Rows) -> Bool {
        let stmt = prepare("INSERT OR IGNORE INTO dislikes (ref) VALUES (?)")
        defer { sqlite3_finalize(stmt) }
        guard stmt != nil else { return false }
        return rows.disliked.allSatisfy { run(stmt, [.text($0)]) }
    }

    // MARK: - Обвязка C API

    private enum Value {
        case text(String), int(Int), real(Double), null
    }

    private func exec(_ sql: String) -> Bool {
        sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK
    }

    private func prepare(_ sql: String) -> OpaquePointer? {
        var stmt: OpaquePointer?
        return sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK ? stmt : nil
    }

    private func run(_ stmt: OpaquePointer?, _ values: [Value]) -> Bool {
        sqlite3_reset(stmt)
        sqlite3_clear_bindings(stmt)
        for (index, value) in values.enumerated() {
            let at = Int32(index + 1)
            switch value {
            case .text(let s): sqlite3_bind_text(stmt, at, s, -1, Self.transient)
            case .int(let i): sqlite3_bind_int64(stmt, at, Int64(i))
            case .real(let d): sqlite3_bind_double(stmt, at, d)
            case .null: sqlite3_bind_null(stmt, at)
            }
        }
        return sqlite3_step(stmt) == SQLITE_DONE
    }

    /// true — запрос подготовился и все строки прочитаны (`SQLITE_DONE`). Ошибка `prepare` или шага — false.
    private func query(_ sql: String, _ row: (OpaquePointer?) -> Void) -> Bool {
        guard let stmt = prepare(sql) else { return false }
        defer { sqlite3_finalize(stmt) }
        while true {
            switch sqlite3_step(stmt) {
            case SQLITE_ROW: row(stmt)
            case SQLITE_DONE: return true
            default: return false
            }
        }
    }

    private static func text(_ stmt: OpaquePointer?, _ column: Int32) -> String? {
        sqlite3_column_text(stmt, column).map { String(cString: $0) }
    }
}
