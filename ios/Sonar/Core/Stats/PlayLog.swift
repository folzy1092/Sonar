import Foundation
import Observation

// Зеркало — Android `core/history/PlayLog.kt`: менять в обоих местах.

/// Одно засчитанное прослушивание — как строка `plays` в docs/DB.md (ref, артист, когда, сколько слушал).
struct PlayRow: Codable, Equatable, Sendable {
    var ref: String
    /// Главный артист (как показан), группировка — без учёта регистра.
    var artist: String
    var at: Date
    /// Реально прослушано, мс (перемотка не считается). Сначала — порог засчитывания, при смене трека —
    /// итог (`PlayLog.ended`).
    var ms: Int
    var spans: [PlaySpan]? = nil

    var occurrence: UUID? = nil
    var correctedMs: Int? = nil
    var excluded: Bool? = nil

    var start: Date { spans?.first?.start ?? at }
    var latestAnchor: Date {
        guard let spans, let last = spans.last else { return at }
        return last.start.addingTimeInterval(-spans.dropLast().reduce(0) { $0 + max(0, $1.end.timeIntervalSince($1.start)) })
    }

    /// Сохраняем паузы. Дописать время можно только в конце последнего отрезка.
    var effective: Self {
        guard let correctedMs, correctedMs > 0 else { return self }
        var copy = self
        copy.ms = correctedMs
        if let spans, !spans.isEmpty {
            var remaining = correctedMs
            var result = [PlaySpan]()
            for (i, span) in spans.enumerated() where remaining > 0 {
                let duration = max(0, Int((span.end.timeIntervalSince(span.start) * 1000).rounded()))
                let length = i == spans.count - 1 ? remaining : min(duration, remaining)
                guard length > 0 else { continue }
                result.append(PlaySpan(start: span.start, end: span.start.addingTimeInterval(Double(length) / 1000)))
                remaining -= length
            }
            copy.spans = result
        }
        return copy
    }

    enum CodingKeys: String, CodingKey {
        case occurrence = "id", correctedMs = "c", excluded = "x"
        case ref = "r", artist = "a", at = "t", ms = "m", spans = "s"
    }
}

/// Журнал прослушиваний для «Статистики» (аналог `plays` в Windows-клиенте, до SQLite и сервера —
/// JSON в Application Support/Sonar/listening/<область>/plays.json). Строки — компактно, треки — отдельно по ref (обложка,
/// название, артисты с аватарами), чтобы топ можно было показать и включить. Пишет `PlayHistory`:
/// `record` → `started`, `ended` → `ended`.
@MainActor
@Observable
final class PlayLog {
    static let shared = PlayLog()

    /// Строк не больше — старые уходят (≈ 3–4 МБ JSON).
    static let rowLimit = 50_000

    var originalRows: [PlayRow] { snapshot?.rows ?? [] }
    var recommendationVersion: UUID? { snapshot?.version }
    enum RecommendationVersion: Equatable, Sendable {
        case unknown
        case known(UUID?)
    }
    /// A failed/unloaded owner is not equivalent to a valid journal without corrections.
    var cachedRecommendationVersion: RecommendationVersion {
        _ = edits
        _ = observedArchiveGeneration
        return archive.cachedSnapshot.map { .known($0.version) } ?? .unknown
    }
    func prepareRecommendationVersion() {
        _ = snapshot
        if observedArchiveGeneration != archive.generation { observedArchiveGeneration = archive.generation }
    }
    private var observedArchiveGeneration = 0
    @ObservationIgnored private var projected: (revision: Int, rows: [PlayRow], included: [PlayRow])?
    var rows: [PlayRow] {
        guard let value = snapshot, value.version != nil else { return originalRows }
        let revision = revision
        if let projected, projected.revision == revision { return projected.rows }
        let rows = value.rows.map(\.effective)
        projected = (revision, rows, rows.filter { $0.excluded != true })
        return rows
    }
    var recommendationRows: [PlayRow] {
        let all = rows
        return projected?.revision == revision ? projected?.included ?? all : all
    }

    /// Проверяем не только песню, но и конкретную строку прежнего снимка (повторы).
    @discardableResult func correct(index: Int, expected: Read, ms: Int?, excluded: Bool, now: Date = Date()) -> Bool {
        guard let value = snapshot, expected == read, value.rows.indices.contains(index) else { return false }
        let old = value.rows[index]
        let version = value.version
        if let ms, ms != old.ms {
            guard ms > 0, Double(ms) <= max(Double(old.ms), now.timeIntervalSince(old.latestAnchor) * 1000) else { return false }
        }
        value.rows[index].correctedMs = ms == old.ms ? nil : ms
        value.rows[index].excluded = excluded ? true : nil
        value.version = UUID()
        guard archive.save(value, encoder: Self.encoder) else {
            value.rows[index] = old
            value.version = version
            return false
        }
        edits &+= 1
        return true
    }
    var tracks: [String: Track] { snapshot?.tracks ?? [:] }
    /// При смене области экраны статистики должны пересчитаться даже между двумя пустыми журналами.
    var revision: Int {
        _ = snapshot
        return edits &+ archive.generation
    }

    /// Фоновый подсчёт статистики или периодов не должен заполнять экран после выхода,
    /// повторного входа, смены сервера или очистки истории.
    struct Read: Equatable, Sendable {
        let session: ListeningSession
        let revision: Int

        @MainActor func compute<T: Sendable>(from log: PlayLog, priority: TaskPriority,
                                              current: @MainActor () -> ListeningSession = { .current },
                                              _ work: @escaping @Sendable ([PlayRow], [String: Track]) -> T) async -> T? {
            guard !Task.isCancelled, session == current(), revision == log.revision else { return nil }
            let rows = log.rows, tracks = log.tracks
            let value = await Task.detached(priority: priority) { work(rows, tracks) }.value
            guard !Task.isCancelled, session == current(), revision == log.revision else { return nil }
            return value
        }
    }

    var read: Read { Read(session: .current, revision: revision) }

    private final class Snapshot: Codable {
        var version: UUID?
        var rows: [PlayRow] = []
        var tracks: [String: Track] = [:]
    }

    private var edits = 0
    @ObservationIgnored private let archive: ListeningArchive<Snapshot>
    private var snapshot: Snapshot? {
        _ = edits
        return archive.snapshot
    }

    init(file: URL? = nil, owner: (@MainActor () -> ListeningOwner)? = nil, readData: @escaping (URL) throws -> Data = { try Data(contentsOf: $0) }) {
        archive = ListeningArchive(file: file, name: "plays.json", owner: owner, decoder: Self.decoder, readData: readData, empty: Snapshot.init)
    }

    /// Прослушивание засчитано (порог min(30 с, половины трека)).
    func started(_ track: Track, at date: Date, listenedMs: Int, spans: [PlaySpan]? = nil, occurrence: UUID? = nil) {
        guard let value = snapshot else { return }
        value.rows.append(PlayRow(ref: track.ref, artist: Self.mainArtist(track), at: date, ms: max(0, listenedMs), spans: spans, occurrence: occurrence))
        value.tracks[track.ref] = track
        if value.rows.count > Self.rowLimit {
            value.rows.removeFirst(value.rows.count - Self.rowLimit)
            let alive = Set(value.rows.map(\.ref))
            value.tracks = value.tracks.filter { alive.contains($0.key) }
        }
        changed(value)
    }

    /// Трек сменился: итоговое время у последней записи этого трека (если она засчитана недавно).
    func ended(_ track: Track, listenedMs: Int, now: Date, spans: [PlaySpan]? = nil) {
        guard let value = snapshot, let i = value.rows.lastIndex(where: { $0.ref == track.ref }),
              now.timeIntervalSince(value.rows[i].at) < 6 * 3600, listenedMs > value.rows[i].ms else { return }
        value.rows[i].ms = listenedMs
        if let spans { value.rows[i].spans = spans }
        archive.replaceElement(value, array: "rows", count: value.rows.count, index: i,
                               element: value.rows[i], fields: spans == nil ? ["m"] : ["m", "s"], encoder: Self.encoder)
        edits &+= 1
    }

    /// Перенос старой истории (`PlayHistory`: сигналы `play` / `finish` и «Недавнее») — один раз, когда
    /// журнала ещё нет. Время прослушивания — оценка: дослушанный — длительность, иначе порог.
    func backfill(signals: [PlaySignal], recent: [Track]) {
        guard let value = snapshot, !archive.existed, value.rows.isEmpty else { return }
        let known = Dictionary(recent.map { ($0.ref, $0) }, uniquingKeysWith: { first, _ in first })
        let finished = Set(signals.filter { $0.kind == .finish }.map { "\($0.ref)@\(Int($0.at.timeIntervalSince1970 / 3600))" })
        for signal in signals where signal.kind == .play {
            let track = known[signal.ref]
            let duration = track?.durationMs ?? 0
            let hour = Int(signal.at.timeIntervalSince1970 / 3600)
            let done = finished.contains("\(signal.ref)@\(hour)") || finished.contains("\(signal.ref)@\(hour + 1)")
            let ms = duration > 0 ? (done ? duration : min(30_000, duration / 2)) : 30_000
            let artist = track.map(Self.mainArtist) ?? signal.artists.first ?? ""
            value.rows.append(PlayRow(ref: signal.ref, artist: artist, at: signal.at, ms: ms, occurrence: signal.occurrence))
            if let track { value.tracks[track.ref] = track }
        }
        value.rows.sort { $0.at < $1.at }
        changed(value)
    }

    func clear() {
        guard let value = snapshot else { return }
        value.version = UUID()
        value.rows = []
        value.tracks = [:]
        changed(value)
    }

    /// Размер файла журнала — для «Хранилища».
    var fileBytes: Int64 {
        archive.bytes
    }

    static func mainArtist(_ track: Track) -> String {
        let name = track.artists.first?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return name.isEmpty ? track.artist : name
    }

    private func changed(_ value: Snapshot) {
        archive.save(value, encoder: Self.encoder)
        edits &+= 1
    }

    private static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        e.dateEncodingStrategy = .millisecondsSince1970
        return e
    }()

    private static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        d.dateDecodingStrategy = .millisecondsSince1970
        return d
    }()
}
