import Foundation

/// Title cues are opt-in evidence for a distinct licensed edition. An absent E flag is not evidence.
enum YandexEditions {
    /// Prepared work owns the setting revision, not merely its current value.
    struct PreferenceStamp: Equatable, Sendable {
        let censor: Bool
        let revision: UInt64

        func matches(censor: Bool, revision: UInt64, offline: Bool) -> Bool {
            offline || (self.revision == revision && self.censor == censor)
        }
    }

    /// A room's already-running B is the same scheduled recording. A stale
    /// preparation may not activate, but do not stop a deck already audible.
    static func allowsPreparedRoom(stampCurrent: Bool, alreadyRunning: Bool) -> Bool {
        stampCurrent || alreadyRunning
    }

    private static let clean = #"(?i)\s*(?:\((?:clean(?: version| edit)?|censored|без мата|цензура)\)|\[(?:clean(?: version| edit)?|censored|без мата|цензура)\])\s*$"#
    private static let explicit = #"(?i)\s*(?:\((?:explicit(?: version)?|uncensored|без цензуры)\)|\[(?:explicit(?: version)?|uncensored|без цензуры)\])\s*$"#

    private static func normalized(_ value: String) -> String {
        value.lowercased().split(whereSeparator: \.isWhitespace).joined(separator: " ")
    }

    static func query(_ track: Track) -> String {
        let title = track.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression)
            .replacingOccurrences(of: clean, with: "", options: .regularExpression)
        return "\(track.artist) \(title)"
    }

    private static func artistIDsAgree(_ left: Track, _ right: Track) -> Bool {
        let ids: (Track) -> Set<String> = { Set($0.artists.map(\.ref).filter { $0.hasPrefix("yma:") && $0.count > 4 }) }
        let a = ids(left), b = ids(right)
        return a.isEmpty || b.isEmpty || a == b
    }

    static func needsAlternate(_ track: Track, censor: Bool) -> Bool {
        guard track.ref.hasPrefix("ym:"), track.durationMs > 0 else { return false }
        if censor { return track.explicit }
        return !track.explicit && track.title.range(of: clean, options: .regularExpression) != nil
    }

    static func defersOpportunisticCache(_ track: Track, censor: Bool, offline: Bool,
                                        fresh: Bool, safe: Bool, broken: Bool, pinnedElsewhere: Bool) -> Bool {
        !offline && !fresh && !safe && !broken && !pinnedElsewhere && needsAlternate(track, censor: censor)
    }

    static func preferredVersion(of track: Track, in rows: [Track], censor: Bool) -> Track? {
        censor ? cleanVersion(of: track, in: rows) : originalVersion(of: track, in: rows)
    }

    /// The clean marker identifies the source edition; the provider's E flag
    /// identifies a candidate explicit edition. Unknown metadata is not evidence.
    static func originalVersion(of track: Track, in rows: [Track]) -> Track? {
        guard needsAlternate(track, censor: false) else { return nil }
        let title = normalized(track.title.replacingOccurrences(of: clean, with: "", options: .regularExpression))
        let artist = normalized(track.artist)
        guard !title.isEmpty, !artist.isEmpty else { return nil }
        return rows.filter {
            $0.ref.hasPrefix("ym:") && $0.ref != track.ref && $0.available && $0.explicit &&
                $0.durationMs > 0 && abs($0.durationMs - track.durationMs) <= 2000 &&
                normalized($0.artist) == artist && artistIDsAgree(track, $0) &&
                $0.title.range(of: clean, options: .regularExpression) == nil &&
                normalized($0.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression)) == title
        }.min { abs($0.durationMs - track.durationMs) < abs($1.durationMs - track.durationMs) }
    }

    static func cleanVersion(of track: Track, in rows: [Track]) -> Track? {
        guard track.ref.hasPrefix("ym:"), track.explicit, track.durationMs > 0 else { return nil }
        let title = normalized(track.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression))
        let artist = normalized(track.artist)
        guard !title.isEmpty, !artist.isEmpty else { return nil }
        return rows.filter {
            $0.ref.hasPrefix("ym:") && $0.ref != track.ref && $0.available && !$0.explicit &&
                $0.durationMs > 0 && abs($0.durationMs - track.durationMs) <= 2000 &&
                normalized($0.artist) == artist && artistIDsAgree(track, $0) &&
                $0.title.range(of: clean, options: .regularExpression) != nil &&
                normalized($0.title.replacingOccurrences(of: clean, with: "", options: .regularExpression)) == title
        }.min { abs($0.durationMs - track.durationMs) < abs($1.durationMs - track.durationMs) }
    }
}
