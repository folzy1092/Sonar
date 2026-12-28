import Foundation

/// Период определяется местной датой начала. Пересечения дек вычтены из дней
/// календаря, отдельные строки экспорта сохраняют свою полную длительность.
struct ListeningDetails: Sendable {
    struct Entry: Sendable {
        let index: Int
        let day: Date
        let row: PlayRow
        let track: Track?

        var title: String { track?.title ?? "" }
        var artist: String {
            guard let track else { return row.artist }
            return track.artist.isEmpty ? track.artists.map(\.name).joined(separator: ", ") : track.artist
        }
    }
    struct Artist: Identifiable, Sendable {
        let id: String
        let name: String
        var tracks: [Entry] = []
    }
    let first: Date
    let last: Date
    let zone: TimeZone
    let entries: [Entry]
    let artists: [Artist]
    let top: (entry: Entry, count: Int)?
    let busiest: (day: Date, ms: Int)?
    let total: Int
    let diversity: Int

    init?(report: ListeningCalendar.Report, rows: [PlayRow], tracks: [String: Track], calendar: Calendar, now: Date) {
        guard let sample = report.samples.last else { return nil }
        let first = sample.first, last = sample.last
        self.first = first
        self.last = last
        zone = calendar.timeZone
        let entries = rows.enumerated().compactMap { i, row -> Entry? in
            guard row.ms > 0, row.start >= first, row.start <= now else { return nil }
            let day = calendar.startOfDay(for: row.start)
            guard day <= last else { return nil }
            return Entry(index: i, day: day, row: row, track: tracks[row.ref])
        }.sorted { $0.row.start < $1.row.start }
        self.entries = entries
        diversity = sample.diversity ?? 0
        total = report.period.values.reduce(0, +)
        busiest = report.period.keys.sorted().compactMap { key -> (day: Date, ms: Int)? in
            guard let ms = report.period[key], ms > 0 else { return nil }
            return (key, ms)
        }.max { $0.ms < $1.ms }
        var nodes = [String: Artist]()
        var count = [String: Int]()
        for entry in entries {
            let ref = entry.row.ref
            count[ref, default: 0] += 1
            guard count[ref] == 1, let credits = entry.track?.artists else { continue }
            var names = [String: String]()
            for credit in credits {
                let name = credit.name.trimmingCharacters(in: .whitespacesAndNewlines)
                if !name.isEmpty { names[name.lowercased()] = name }
            }
            guard names.count > 1 else { continue }
            for (id, name) in names {
                nodes[id, default: Artist(id: id, name: name)].tracks.append(entry)
            }
        }
        artists = nodes.values.sorted(by: Self.order)
        top = entries.max { count[$0.row.ref, default: 0] < count[$1.row.ref, default: 0] }
            .map { ($0, count[$0.row.ref, default: 0]) }
    }

    private static func order(_ a: Artist, _ b: Artist) -> Bool {
        a.tracks.count == b.tracks.count ? a.name.localizedStandardCompare(b.name) == .orderedAscending
            : a.tracks.count > b.tracks.count
    }

    func links(_ focus: Artist) -> [Artist] {
        let shared = Set(focus.tracks.map(\.row.ref))
        return artists.compactMap { node -> Artist? in
            guard node.id != focus.id else { return nil }
            let matches = node.tracks.filter { shared.contains($0.row.ref) }
            return matches.isEmpty ? nil : Artist(id: node.id, name: node.name, tracks: matches)
        }.sorted(by: Self.order)
    }
}

struct ListeningExport: Codable, Equatable, Sendable {
    struct Options: Hashable, Sendable {
        var language: Lang
        var names = false
        var times = false
    }

    struct Row: Codable, Equatable, Sendable {
        let day: String
        let listened_ms: Int
        let title: String?
        let artist: String?
        let started_at: String?
    }
    let schema: String
    let language: String
    let timeZone: String
    let from: String
    let through: String
    let columns: [String: String]
    let rows: [Row]

    init(_ period: ListeningDetails, options: Options) {
        let dates = DateFormatter()
        dates.locale = Locale(identifier: "en_US_POSIX")
        dates.calendar = Calendar(identifier: .gregorian)
        dates.timeZone = period.zone
        dates.dateFormat = "yyyy-MM-dd"
        let utc = ISO8601DateFormatter()
        utc.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        func tr(_ key: String) -> String { I18n.translate(key, lang: options.language) }
        schema = "sonar.listening.v1"
        language = options.language.rawValue
        timeZone = period.zone.identifier
        from = dates.string(from: period.first)
        through = dates.string(from: period.last)
        var labels = ["day": tr("Календарь"), "listened_ms": tr("Длительность") + " (ms)"]
        if options.names {
            labels["title"] = tr("Название трека")
            labels["artist"] = tr("Артист")
        }
        if options.times { labels["started_at"] = tr("Точное время начала") + " (UTC)" }
        columns = labels
        rows = period.entries.map {
            Row(day: dates.string(from: $0.day), listened_ms: $0.row.ms,
                title: options.names ? $0.title : nil, artist: options.names ? $0.artist : nil,
                started_at: options.times ? utc.string(from: $0.row.start) : nil)
        }
    }

    func encoded() throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try encoder.encode(self)
    }

    func verify(at url: URL, expected: Data) throws {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        guard data == expected, try JSONDecoder().decode(Self.self, from: data) == self else {
            throw CocoaError(.fileReadCorruptFile)
        }
    }
}
