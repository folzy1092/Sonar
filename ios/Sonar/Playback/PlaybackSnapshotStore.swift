import CryptoKit
import Foundation

/// Файлы снимков: `Application Support/Sonar/player/<sha256(аккаунт)>/{cur.json, prev.json, attempts}`.
/// `cur` — последний снимок, `prev` — предыдущий; у каждого обёртка `{sha256, seq, body}`, сумма — по тексту тела.
/// `attempts` — сколько раз подряд восстановление не дошло до конца (`restored` сбрасывает). Аккаунт — id пользователя,
/// без входа `local`. Зеркало Windows: `windows/src-tauri/src/store/snapshot.rs`.
///
/// Методы синхронные, зовутся с фоновой задачи; один замок на процесс — запись, вход в аккаунт и стирание не перемешиваются.
struct PlaybackSnapshotStore: Sendable {
    let root: URL
    let legacyFile: URL

    /// Аккаунт без входа.
    static let localAccount = "local"
    private static let lock = NSLock()

    private struct Cell: Codable {
        var sha256: String
        var seq: Int64
        var body: String
    }

    init(root: URL? = nil, legacyFile: URL? = nil) {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        self.root = root ?? base.appendingPathComponent("Sonar/player", isDirectory: true)
        self.legacyFile = legacyFile ?? base.appendingPathComponent("Sonar/player-state.json")
    }

    /// Ключ аккаунта по id пользователя (`AccountStore.user?.id`).
    static func accountKey(_ userId: String?) -> String {
        guard let userId, !userId.isEmpty else { return localAccount }
        return userId
    }

    static func sha256Hex(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func directory(_ account: String) -> URL {
        root.appendingPathComponent(Self.sha256Hex(account), isDirectory: true)
    }

    private func curURL(_ account: String) -> URL { directory(account).appendingPathComponent("cur.json") }
    private func prevURL(_ account: String) -> URL { directory(account).appendingPathComponent("prev.json") }
    private func attemptsURL(_ account: String) -> URL { directory(account).appendingPathComponent("attempts") }
    private var legacyMarker: URL { root.appendingPathComponent("legacy-done") }

    private func readCell(_ url: URL) -> (cell: Cell?, existed: Bool) {
        guard let data = try? Data(contentsOf: url) else { return (nil, false) }
        return (try? JSONDecoder().decode(Cell.self, from: data), true)
    }

    private func isIntact(_ cell: Cell) -> Bool {
        Self.sha256Hex(cell.body) == cell.sha256
    }

    // MARK: запись

    /// `false` — запись запоздала (`seq` не больше уже лежащего в `cur`), ничего не менялось. Новая запись сдвигает
    /// `cur` в `prev` (целый; битый `cur` предыдущий не затирает) и пишется атомарно.
    func save(account: String, seq: Int64, body: String) throws -> Bool {
        guard !account.isEmpty, body.utf8.count <= SnapshotCodec.maxBodyBytes else { throw CocoaError(.fileWriteInvalidFileName) }
        return try Self.lock.withLock {
            try FileManager.default.createDirectory(at: directory(account), withIntermediateDirectories: true)
            let curData = try? Data(contentsOf: curURL(account))
            let cur = curData.flatMap { try? JSONDecoder().decode(Cell.self, from: $0) }
            if let cur, seq <= cur.seq { return false }
            if let curData, let cur, isIntact(cur) {
                try curData.write(to: prevURL(account), options: .atomic)
            }
            let cell = Cell(sha256: Self.sha256Hex(body), seq: seq, body: body)
            try JSONEncoder().encode(cell).write(to: curURL(account), options: .atomic)
            return true
        }
    }

    // MARK: чтение

    /// Обе ячейки (с битой суммой — nil), `seq` свежей и счётчик попыток; счётчик за этот же вызов растёт на 1.
    func load(account: String) -> SnapshotLoad {
        Self.lock.withLock {
            let attempts = Int((try? String(contentsOf: attemptsURL(account), encoding: .utf8))?
                .trimmingCharacters(in: .whitespacesAndNewlines) ?? "") ?? 0
            var out = SnapshotLoad(attempts: max(0, attempts))
            let cur = readCell(curURL(account))
            let prev = readCell(prevURL(account))
            out.existed = cur.existed || prev.existed
            if let cell = cur.cell, isIntact(cell) {
                out.cur = cell.body
                out.curSeq = cell.seq
            }
            if let cell = prev.cell, isIntact(cell) { out.prev = cell.body }
            writeAttempts(account, out.attempts + 1)
            return out
        }
    }

    /// `seq` свежей ячейки аккаунта без счётчика попыток (`load` его растит — это не восстановление). Нет целой — nil.
    func curSeq(account: String) -> Int64? {
        Self.lock.withLock {
            guard let cell = readCell(curURL(account)).cell, isIntact(cell) else { return nil }
            return cell.seq
        }
    }

    private func writeAttempts(_ account: String, _ value: Int) {
        try? FileManager.default.createDirectory(at: directory(account), withIntermediateDirectories: true)
        try? Data("\(value)".utf8).write(to: attemptsURL(account), options: .atomic)
    }

    /// Восстановление прошло — счётчик попыток с нуля.
    func restored(account: String) {
        Self.lock.withLock { writeAttempts(account, 0) }
    }

    // MARK: стирание

    /// Снимки и счётчик одного аккаунта.
    func clear(account: String, ifSeq: Int64? = nil) {
        Self.lock.withLock {
            if let ifSeq, readCell(curURL(account)).cell?.seq != ifSeq { return }
            try? FileManager.default.removeItem(at: directory(account))
        }
    }

    /// Всё: выход из аккаунта. Старый файл тоже — чужая очередь не должна достаться следующему пользователю.
    func clearAll() {
        Self.lock.withLock {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: legacyFile)
        }
    }

    // MARK: старый `player-state.json`

    /// Старый путь уже закрыт (первая попытка восстановления после обновления прошла).
    var legacyDone: Bool {
        Self.lock.withLock { FileManager.default.fileExists(atPath: legacyMarker.path) }
    }

    /// Старый снимок (формат до v2), прошедший те же проверки границ; без аккаунта — он его не хранил.
    func legacySnapshot() -> PlaybackSnapshot? {
        Self.lock.withLock {
            guard let data = try? Data(contentsOf: legacyFile),
                  let old = try? JSONDecoder().decode(Legacy.self, from: data) else { return nil }
            var snapshot = PlaybackSnapshot(
                tracks: old.tracks.map(SnapshotCodec.sanitized), order: old.order, pos: old.pos, position: old.position,
                context: old.context, shuffle: old.shuffle, repeatMode: old.repeatMode, autoRefs: old.autoRefs)
            // старый файл секунду с длиной не сверял: лишнее срезаем, а не теряем очередь
            if let ms = snapshot.current?.durationMs, ms > 0 { snapshot.position = min(snapshot.position, Double(ms) / 1000) }
            return SnapshotCodec.validated(snapshot)
        }
    }

    /// После первой попытки (любой исход): флаг и удаление старого файла.
    func finishLegacy() {
        Self.lock.withLock {
            try? FileManager.default.removeItem(at: legacyFile)
            try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            try? Data().write(to: legacyMarker, options: .atomic)
        }
    }

    private struct Legacy: Decodable {
        var tracks: [Track]
        var order: [Int]
        var pos: Int
        var position: Double
        var context: String
        var shuffle: Bool
        var repeatMode: RepeatMode
        var autoRefs: [String]
    }
}

// MARK: запуск

extension PlaybackSnapshotStore {
    /// Что чтение при запуске дало для восстановления.
    struct Startup: Sendable, Equatable {
        var snapshot: PlaybackSnapshot?
        /// `seq` свежей ячейки — с него продолжается нумерация записей.
        var lastSeq: Int64?
        /// Снимки читались (не стирались): по окончании счётчик незавершённых попыток обнуляется (`restored`).
        var loaded: Bool
    }

    /// Файлы и разбор — не на главном: чтение, счётчик попыток, стирание. «Ничего» — снимки аккаунта стираются; два сбоя
    /// подряд — тоже. После первой же попытки (любой исход) старый путь через `player-state.json` закрыт.
    func startup(account: String, mode: RestoreMode) -> Startup {
        defer { finishLegacy() }
        guard mode != .none else {
            clear(account: account)
            return Startup(snapshot: nil, lastSeq: nil, loaded: false)
        }
        let read = load(account: account)
        let picked = SnapshotPick.pick(read, account: account)
        if picked.clear {
            clear(account: account)
            return Startup(snapshot: nil, lastSeq: nil, loaded: false)
        }
        let legacy = SnapshotPick.useLegacyRestore(read, legacyDone: legacyDone)
        return Startup(snapshot: picked.snapshot ?? (legacy ? legacySnapshot() : nil), lastSeq: read.curSeq, loaded: true)
    }
}
