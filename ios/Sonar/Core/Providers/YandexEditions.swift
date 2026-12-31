import Foundation

/// Title cues are opt-in evidence for a distinct licensed edition. An absent E flag is not evidence.
enum YandexEditions {
    private static let clean = #"(?i)\s*[\[(](?:clean(?: version| edit)?|censored|без мата|цензура)[\])]\s*$"#
    private static let explicit = #"(?i)\s*[\[(](?:explicit(?: version)?|uncensored|без цензуры)[\])]\s*$"#

    private static func normalized(_ value: String) -> String {
        value.lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    static func query(_ track: Track) -> String {
        let title = track.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression)
        return "\(track.artist) \(title)"
    }

    static func cleanVersion(of track: Track, in rows: [Track]) -> Track? {
        guard track.ref.hasPrefix("ym:"), track.explicit, track.durationMs > 0 else { return nil }
        let title = normalized(track.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression))
        let artist = normalized(track.artist)
        guard !title.isEmpty, !artist.isEmpty else { return nil }
        return rows.filter {
            $0.ref.hasPrefix("ym:") && $0.ref != track.ref && $0.available && !$0.explicit &&
                $0.durationMs > 0 && abs($0.durationMs - track.durationMs) <= 2000 &&
                normalized($0.artist) == artist &&
                $0.title.range(of: clean, options: .regularExpression) != nil &&
                normalized($0.title.replacingOccurrences(of: clean, with: "", options: .regularExpression)) == title
        }.min { abs($0.durationMs - track.durationMs) < abs($1.durationMs - track.durationMs) }
    }
}
