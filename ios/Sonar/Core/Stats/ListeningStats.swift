import Foundation

// Зеркало — Android `core/history/ListeningStats.kt`: менять в обоих местах.

/// Период «Статистики» (как `Stats.svelte` / `store/stats.rs`, без «дня» и «полугода» на iPhone).
enum StatsPeriod: String, CaseIterable, Identifiable, Sendable {
    case week, month, year, all

    var id: String { rawValue }

}

/// Столбик графика: день (неделя, месяц) или месяц (год, всё время).
struct StatsBucket: Equatable, Sendable, Identifiable {
    enum Unit: Sendable { case day, month }
    /// Начало дня / месяца (местное время).
    var start: Date
    var unit: Unit
    var ms: Int
    var id: Date { start }
}

struct ArtistStat: Equatable, Sendable, Identifiable {
    var name: String
    var ref: String?
    var avatarURL: String?
    var ms: Int
    var plays: Int
    var id: String { name.lowercased() }
}

struct TrackStat: Equatable, Sendable, Identifiable {
    var track: Track
    var plays: Int
    var ms: Int
    var id: String { track.ref }
}

/// Итоги за период — те же поля, что `Stats` в docs/API.md §5 / `store/stats.rs`, плюс раскладка по
/// часам и дням недели для колец и столбиков.
struct ListeningStats: Equatable, Sendable {
    var period: StatsPeriod
    var totalMs = 0
    /// Изменение времени к прошлому такому же периоду, % (nil — сравнивать не с чем).
    var deltaPct: Int?
    var buckets: [StatsBucket] = []
    /// Прослушиваний по часу суток (0–23, местное время).
    var hours = [Int](repeating: 0, count: 24)
    /// Прослушиваний по дню недели: 0 — пн … 6 — вс.
    var weekdays = [Int](repeating: 0, count: 7)
    var artists: [ArtistStat] = []
    var tracks: [TrackStat] = []
    /// Прослушиваний, разных треков, разных артистов.
    var plays = 0
    var trackCount = 0
    var artistCount = 0
    /// Дней подряд со слушанием (по сегодня или вчера) — за всё время.
    var streakDays = 0
    var peakHour: Int?
    /// Треков в день — в среднем по дням, когда слушал.
    var perDay = 0
    var favWeekday: Int?

    var isEmpty: Bool { plays == 0 }
    var totalMinutes: Int { Int((Double(totalMs) / 60_000).rounded()) }
    var totalHours: Int { totalMs / 3_600_000 }
}

enum StatsEngine {
    static let topArtists = 10
    static let topTracks = 10

    /// Посчитать статистику за период. calendar — местное время (тесты передают UTC).
    static func compute(rows: [PlayRow], tracks: [String: Track], period: StatsPeriod, now: Date,
                        calendar: Calendar = .current) -> ListeningStats {
        var stats = ListeningStats(period: period)
        let rows = ListeningCalendar.measured(rows)
        let today = calendar.startOfDay(for: now)
        let from = periodStart(period, today: today, calendar: calendar)
        let inPeriod = rows.filter { row in row.at <= now && (from.map { row.at >= $0 } ?? true) }

        stats.totalMs = inPeriod.reduce(0) { $0 + $1.ms }
        if let from, let prevFrom = periodStart(period, today: today, calendar: calendar, previous: true) {
            let prev = rows.lazy.filter { $0.at >= prevFrom && $0.at < from }.reduce(0) { $0 + $1.ms }
            if prev > 0 { stats.deltaPct = Int(((Double(stats.totalMs - prev) / Double(prev)) * 100).rounded()) }
        }

        var byArtist: [String: (name: String, ms: Int, plays: Int)] = [:]
        var byTrack: [String: (plays: Int, ms: Int, last: Date)] = [:]
        var days = Set<Date>()
        for row in inPeriod {
            let key = row.artist.lowercased()
            var a = byArtist[key] ?? (row.artist, 0, 0)
            a.ms += row.ms
            a.plays += 1
            byArtist[key] = a
            var tr = byTrack[row.ref] ?? (0, 0, row.at)
            tr.plays += 1
            tr.ms += row.ms
            tr.last = max(tr.last, row.at)
            byTrack[row.ref] = tr
            stats.hours[calendar.component(.hour, from: row.at)] += 1
            stats.weekdays[mondayIndex(calendar.component(.weekday, from: row.at))] += 1
            days.insert(calendar.startOfDay(for: row.at))
        }

        stats.plays = inPeriod.count
        stats.trackCount = byTrack.count
        stats.artistCount = byArtist.count
        stats.perDay = days.isEmpty ? 0 : Int((Double(inPeriod.count) / Double(days.count)).rounded())
        stats.peakHour = argmax(stats.hours)
        stats.favWeekday = argmax(stats.weekdays)

        let artistList = byArtist.values.sorted { $0.ms != $1.ms ? $0.ms > $1.ms : ($0.plays != $1.plays ? $0.plays > $1.plays : $0.name < $1.name) }
        let faces = artistFaces(tracks)
        stats.artists = artistList.prefix(topArtists).map { a in
            let face = faces[a.name.lowercased()]
            return ArtistStat(name: a.name, ref: face?.ref, avatarURL: face?.avatarURL, ms: a.ms, plays: a.plays)
        }
        stats.tracks = byTrack
            .sorted { $0.value.plays != $1.value.plays ? $0.value.plays > $1.value.plays
                : ($0.value.ms != $1.value.ms ? $0.value.ms > $1.value.ms : $0.value.last > $1.value.last) }
            .compactMap { ref, v in tracks[ref].map { TrackStat(track: $0, plays: v.plays, ms: v.ms) } }
            .prefix(topTracks)
            .map { $0 }

        let allDays = period == .all ? days : Set(rows.map { calendar.startOfDay(for: $0.at) })
        stats.streakDays = streak(allDays, today: today, calendar: calendar)
        stats.buckets = buckets(period, rows: inPeriod, today: today, calendar: calendar)
        return stats
    }

    /// weekday Calendar (1 — вс … 7 — сб) → 0 — пн … 6 — вс.
    static func mondayIndex(_ weekday: Int) -> Int { (weekday + 5) % 7 }

    /// Индекс наибольшего (первый при равенстве), nil — всё нули.
    static func argmax(_ values: [Int]) -> Int? {
        guard let top = values.max(), top > 0 else { return nil }
        return values.firstIndex(of: top)
    }

    /// Дни подряд со слушанием, заканчивая сегодня (или вчера — сегодня ещё не слушал).
    static func streak(_ days: Set<Date>, today: Date, calendar: Calendar) -> Int {
        var day = days.contains(today) ? today : (calendar.date(byAdding: .day, value: -1, to: today) ?? today)
        var n = 0
        while days.contains(day) {
            n += 1
            guard let prev = calendar.date(byAdding: .day, value: -1, to: day) else { break }
            day = prev
        }
        return n
    }

    /// Столбики: неделя — 7 дней, месяц — 30 дней, год — 12 месяцев, всё время — до 24 месяцев без
    /// пустых в начале, но не меньше полугода.
    static func buckets(_ period: StatsPeriod, rows: [PlayRow], today: Date, calendar: Calendar) -> [StatsBucket] {
        switch period {
        case .week, .month:
            let n = period == .week ? 7 : 30
            guard let first = periodStart(period, today: today, calendar: calendar) else { return [] }
            let starts = (0 ..< n).compactMap { shiftedStart(.day, by: $0, from: first, calendar: calendar) }
            var ms = [Int](repeating: 0, count: starts.count)
            let index = Dictionary(uniqueKeysWithValues: starts.enumerated().map { ($1, $0) })
            for row in rows {
                if let i = index[calendar.startOfDay(for: row.at)] { ms[i] += row.ms }
            }
            return zip(starts, ms).map { StatsBucket(start: $0, unit: .day, ms: $1) }
        case .year, .all:
            let n = period == .year ? 12 : 24
            let month = calendar.dateInterval(of: .month, for: today)?.start ?? today
            guard let first = periodStart(period, today: today, calendar: calendar)
                ?? shiftedStart(.month, by: 1 - n, from: month, calendar: calendar) else { return [] }
            let starts = (0 ..< n).compactMap { shiftedStart(.month, by: $0, from: first, calendar: calendar) }
            var ms = [Int](repeating: 0, count: starts.count)
            let index = Dictionary(uniqueKeysWithValues: starts.enumerated().map { ($1, $0) })
            for row in rows {
                if let start = calendar.dateInterval(of: .month, for: row.at)?.start, let i = index[start] { ms[i] += row.ms }
            }
            var out = zip(starts, ms).map { StatsBucket(start: $0, unit: .month, ms: $1) }
            if period == .all {
                let first = min(out.firstIndex { $0.ms > 0 } ?? out.count, max(0, out.count - 6))
                out.removeFirst(first)
            }
            return out
        }
    }

    /// В некоторых поясах день начинается в 01:00. Переносим календарную дату, а не этот час:
    /// для каждого столбика отдельно берём действительное начало его дня или месяца.
    private static func shiftedStart(_ unit: Calendar.Component, by n: Int, from date: Date, calendar: Calendar) -> Date? {
        guard let noon = calendar.date(bySettingHour: 12, minute: 0, second: 0, of: date),
              let shifted = calendar.date(byAdding: unit, value: n, to: noon) else { return nil }
        return calendar.dateInterval(of: unit, for: shifted)?.start
    }

    private static func periodStart(_ period: StatsPeriod, today: Date, calendar: Calendar, previous: Bool = false) -> Date? {
        let windows = previous ? 2 : 1
        switch period {
        case .week, .month:
            let days = period == .week ? 7 : 30
            return shiftedStart(.day, by: 1 - windows * days, from: today, calendar: calendar)
        case .year:
            guard let month = calendar.dateInterval(of: .month, for: today)?.start else { return nil }
            return shiftedStart(.month, by: 1 - windows * 12, from: month, calendar: calendar)
        case .all:
            return nil
        }
    }

    /// Артист → ref и аватар. Два разных ref с одним именем оставляют имя без ссылки.
    static func artistFaces(_ tracks: [String: Track]) -> [String: (ref: String, avatarURL: String?)] {
        var out: [String: (ref: String, avatarURL: String?)] = [:]
        var ambiguous = Set<String>()
        for track in tracks.values {
            for artist in track.artists {
                let key = artist.name.lowercased()
                guard !ambiguous.contains(key), !artist.ref.isEmpty else { continue }
                let known = out[key]
                if let known, known.ref != artist.ref {
                    out.removeValue(forKey: key)
                    ambiguous.insert(key)
                    continue
                }
                let avatar = [known?.avatarURL, artist.avatarURL].compactMap { $0 }.filter { !$0.isEmpty }.min()
                out[key] = (artist.ref, avatar)
            }
        }
        return out
    }
}

/// Местные дни считаем по календарю выбранной зоны. При переходе между деками
/// обе записи остаются видимыми, а общая часть попадает в длительность один раз.
enum ListeningCalendar {
    struct Event: Sendable {
        let index: Int
        let corrected: Bool
        let excluded: Bool
        let ref: String
        let start: Date
        let end: Date
        let overlap: Int
        let estimated: Bool
    }
    struct Session: Sendable {
        let start: Date
        var end: Date
        var ms = 0
        var events: [Event] = []
    }
    struct Sample: Sendable {
        let first: Date
        let last: Date
        var plays = 0
        var newArtists = 0
        var unique = Set<String>()
        var repeats: Int { plays - unique.count }
        var diversity: Int? { plays == 0 ? nil : Int((Double(unique.count) * 100 / Double(plays)).rounded()) }
    }
    struct Return: Sendable {
        let ref: String
        let previous: Date
        let day: Date
    }
    struct Report: Sendable {
        var month: [Date: Int] = [:]
        var period: [Date: Int] = [:]
        var sessions: [Session] = []
        var samples: [Sample] = []
        var returns: [Return] = []
    }

    private struct Interval {
        let index: Int
        let span: PlaySpan
        let estimated: Bool
    }
    private static func intervals(_ rows: [PlayRow], estimates: Bool) -> [Interval] {
        var result = [Interval]()
        for (i, row) in rows.enumerated() {
            if let spans = row.spans, !spans.isEmpty {
                for span in spans where span.end > span.start {
                    result.append(Interval(index: i, span: span, estimated: false))
                }
            } else if estimates && row.ms > 0 {
                let end = row.at.addingTimeInterval(Double(row.ms) / 1000)
                result.append(Interval(index: i, span: PlaySpan(start: row.at, end: end), estimated: true))
            }
        }
        return result.sorted { $0.span.start < $1.span.start }
    }

    private static func ms(_ end: Date, after start: Date) -> Int {
        max(0, Int((end.timeIntervalSince(start) * 1000).rounded()))
    }

    static func measured(_ rows: [PlayRow]) -> [PlayRow] {
        guard rows.contains(where: { $0.spans?.isEmpty == false }) else { return rows }
        var result = rows
        var covered = Date.distantPast
        for i in result.indices where result[i].spans?.isEmpty == false { result[i].ms = 0 }
        for item in intervals(rows, estimates: false) {
            let span = item.span
            result[item.index].ms += ms(span.end, after: max(covered, span.start))
            covered = max(covered, span.end)
        }
        return result
    }

    static func report(_ rows: [PlayRow], selected: Date, days: Int, calendar: Calendar, now: Date) -> Report {
        let day = calendar.startOfDay(for: selected)
        guard [7, 30, 90].contains(days), let month = calendar.dateInterval(of: .month, for: day) else { return Report() }
        func shifted(_ date: Date, _ amount: Int) -> Date {
            calendar.startOfDay(for: calendar.date(byAdding: .day, value: amount, to: date) ?? date)
        }
        let first = shifted(day, 1 - days)
        var report = Report()
        var date = month.start
        while date < month.end {
            report.month[date] = 0
            let next = shifted(date, 1)
            guard next > date else { break }
            date = next
        }
        var covered = Date.distantPast
        for item in intervals(rows, estimates: true) {
            var cursor = max(min(first, month.start), item.span.start)
            let end = min(now, month.end, item.span.end)
            while cursor < end {
                let key = calendar.startOfDay(for: cursor)
                let stop = min(end, shifted(key, 1))
                guard stop > cursor else { break }
                let added = ms(stop, after: max(covered, cursor))
                covered = max(covered, stop)
                if key >= month.start { report.month[key, default: 0] += added }
                if key >= first && key <= day { report.period[key, default: 0] += added }
                if key == day {
                    if cursor.timeIntervalSince(report.sessions.last?.end ?? .distantPast) >= 1800 {
                        report.sessions.append(Session(start: cursor, end: stop))
                    }
                    let i = report.sessions.count - 1
                    report.sessions[i].end = max(report.sessions[i].end, stop)
                    report.sessions[i].ms += added
                    let event = Event(index: item.index, corrected: rows[item.index].correctedMs != nil,
                                      excluded: rows[item.index].excluded == true, ref: rows[item.index].ref, start: cursor, end: stop,
                                      overlap: ms(stop, after: cursor) - added, estimated: item.estimated)
                    report.sessions[i].events.append(event)
                }
                cursor = stop
            }
        }

        let previous = shifted(first, -days)
        report.samples = [Sample(first: previous, last: shifted(first, -1)), Sample(first: first, last: day)]
        var seen = Set<String>()
        var recent = [String: Date]()
        var returns = [String: Return]()
        func start(_ row: PlayRow) -> Date { row.spans?.first?.start ?? row.at }
        for row in rows.sorted(by: { start($0) < start($1) }) where row.ms > 0 {
            let at = start(row)
            if at > now { break }
            let played = calendar.startOfDay(for: at)
            if played > day { break }
            let artist = row.artist.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            let fresh = !artist.isEmpty && seen.insert(artist).inserted
            let last = recent.updateValue(played, forKey: row.ref)
            if played < previous { continue }
            let i = played < first ? 0 : 1
            if i == 1, let last, (calendar.dateComponents([.day], from: last, to: played).day ?? 0) >= 30 {
                returns[row.ref] = Return(ref: row.ref, previous: last, day: played)
            }
            report.samples[i].plays += 1
            report.samples[i].unique.insert(row.ref)
            if fresh { report.samples[i].newArtists += 1 }
        }
        report.returns = returns.values.sorted { $0.day == $1.day ? $0.ref < $1.ref : $0.day > $1.day }
        return report
    }
}
