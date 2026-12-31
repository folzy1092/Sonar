import Foundation

/// Пустые границы открыты. Отсутствие анализа не совпадает ни с до мажором, ни с нулём BPM.
struct SearchFilters: Hashable, Codable, Sendable {
    struct Bounds: Hashable, Codable, Sendable {
        var lower: Int?
        var upper: Int?
        var active: Bool { lower != nil || upper != nil }
        var valid: Bool {
            [lower, upper].compactMap { $0 }.allSatisfy { (0...999_999).contains($0) } &&
                (lower ?? 0) <= (upper ?? Int.max)
        }
        func matches(_ value: Double?) -> Bool {
            guard active else { return true }
            guard let value, value.isFinite else { return false }
            return value >= Double(lower ?? 0) && value <= Double(upper ?? Int.max)
        }
    }

    enum Tone: Hashable, Codable, Sendable {
        case any
        case unanalyzed
        case key(Int)
    }

    struct Analysis: Equatable, Sendable {
        let bpm: Double?
        let key: Int?
    }

    var offline = false
    var year: Int?
    var duration = Bounds()
    var bpm = Bounds()
    var tone = Tone.any

    var needsAnalysis: Bool { bpm.active || tone != .any }
    var active: Bool { offline || year != nil || duration.active || needsAnalysis }
    var valid: Bool {
        guard duration.valid, bpm.valid, year.map({ (1000...9999).contains($0) }) != false else { return false }
        switch tone {
        case let .key(id): return (0..<24).contains(id)
        case .unanalyzed: return !bpm.active
        case .any: return true
        }
    }

    func matches(_ track: Track, albumYear: Int?, local: Bool, analysis: Analysis?) -> Bool {
        guard valid, !offline || local, year == nil || year == (track.releaseYear ?? albumYear),
              duration.matches(track.durationMs > 0 ? Double(track.durationMs) / 1000 : nil),
              bpm.matches(analysis?.bpm) else { return false }
        switch tone {
        case .any: return true
        case .unanalyzed: return analysis == nil
        case let .key(id): return analysis?.key == id
        }
    }
}

struct SavedSearch: Hashable, Codable, Sendable {
    let query: String
    let source: String
    let kind: String
    let filters: SearchFilters
    let localOnly: Bool

    var valid: Bool {
        let clean = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return ServiceLink.isTextQuery(clean) &&
            (["soundcloud", "yandex", "youtube", "spotify"].contains(source) || (localOnly && source == "any")) &&
            ["all", "tracks", "albums", "artists", "playlists"].contains(kind) && filters.valid
    }
}

/// При повторе ref исходная строка отличает два вхождения. После фильтра
/// нажатие разрешается лишь в актуальной выдаче, не по старому смещению.
struct SearchHit: Identifiable, Equatable, Sendable {
    struct ID: Hashable, Sendable {
        let row: Int
        let ref: String
    }
    let id: ID
    let track: Track

    static func rows(_ list: [Track]) -> [Self] {
        list.enumerated().map { Self(id: .init(row: $0.offset, ref: $0.element.ref), track: $0.element) }
    }

    /// Preference for ordinary online search only. No metadata rewrite or audio substitution.
    static func yandexFiltered(_ rows: [Self], censor: Bool, localOnly: Bool, versionLookup: Bool) -> [Self] {
        guard censor, !localOnly, !versionLookup else { return rows }
        return rows.filter { !($0.track.ref.hasPrefix("ym:") && $0.track.explicit) }
    }

    static func move(_ selection: ID?, in values: [Self], by step: Int) -> ID? {
        guard let index = values.firstIndex(where: { $0.id == selection }) else {
            return step < 0 ? values.last?.id : values.first?.id
        }
        return values[min(values.count - 1, max(0, index + step))].id
    }
}
