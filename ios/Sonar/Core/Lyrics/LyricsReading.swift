import Foundation

/// Поиск по видимым слоям и границы повтора, как в lyrics/core/reading.ts.
struct LyricsReading {
    var matches: [Int] = []
    private var hit = 0
    private var first: Int?
    private var last: Int?

    var found: Int? { matches.indices.contains(hit) ? matches[hit] : nil }
    var ordinal: Int { hit + 1 }

    private static func normalized(_ text: String) -> String {
        text.precomposedStringWithCanonicalMapping.lowercased().replacingOccurrences(of: "ё", with: "е")
            .split(whereSeparator: { $0.isWhitespace }).joined(separator: " ")
    }

    mutating func search(_ query: String, in lyrics: Lyrics, layers: [[Int: String]]) {
        hit = 0
        let key = Self.normalized(query)
        guard !key.isEmpty else { matches = []; return }
        matches = lyrics.lines.compactMap { line in
            guard !line.isPause else { return nil }
            let texts = [line.text] + layers.compactMap { $0[line.id] }
            return texts.contains(where: { Self.normalized($0).contains(key) }) ? line.id : nil
        }
    }

    mutating func move(_ step: Int) {
        guard !matches.isEmpty else { return }
        hit = (hit + step % matches.count + matches.count) % matches.count
    }

    mutating func pick(_ index: Int) {
        if first == nil || last != nil { first = index; last = nil } else { last = index }
    }

    var selection: ClosedRange<Int>? {
        guard let first else { return nil }
        let end = last ?? first
        return min(first, end)...max(first, end)
    }

    func interval(in lyrics: Lyrics, offset: Double, duration: Double) -> Range<Double>? {
        let lines = lyrics.lines
        guard lyrics.synced, duration.isFinite, duration > 0, offset.isFinite, let selection,
              lines.indices.contains(selection.lowerBound), lines.indices.contains(selection.upperBound) else { return nil }
        let a = lines[selection.lowerBound], b = lines[selection.upperBound]
        guard !a.isPause, !b.isPause, a.start.isFinite, b.start.isFinite else { return nil }
        let next = lines.dropFirst(selection.upperBound + 1).first { $0.start > b.start }
        let from = max(0, a.start - offset)
        let until = next?.start ?? (b.end > b.start ? b.end : .infinity)
        let to = min(duration, until - offset)
        guard to - from >= 0.1 else { return nil }
        return from..<to
    }
}
