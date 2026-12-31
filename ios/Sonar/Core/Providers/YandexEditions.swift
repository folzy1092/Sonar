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

    /// Scoped, bounded metadata only. Positive and negative results expire.
    struct LookupCache {
        enum Admission { case rows([Track]), probe(UUID), unavailable }
        private var epoch: UUID?
        private var entries: [String: (rows: [Track], expiry: ContinuousClock.Instant)] = [:]
        private var nextProbe: ContinuousClock.Instant?
        private var active: UUID?

        mutating func begin(_ query: String, epoch: UUID, now: ContinuousClock.Instant = ContinuousClock().now) -> Admission {
            if self.epoch != epoch {
                self = LookupCache()
                self.epoch = epoch
            }
            if let entry = entries[query], now < entry.expiry { return .rows(entry.rows) }
            if let nextProbe, now < nextProbe { return .unavailable }
            let ticket = UUID()
            active = ticket
            nextProbe = now.advanced(by: .seconds(5))
            return .probe(ticket)
        }

        mutating func finish(_ query: String, epoch: UUID, ticket: UUID, rows: [Track]?,
                             now: ContinuousClock.Instant = ContinuousClock().now) {
            guard self.epoch == epoch, active == ticket else { return }
            active = nil
            if entries.count >= 128 && entries[query] == nil { entries.removeAll() }
            entries[query] = (Array((rows ?? []).prefix(12)), now.advanced(by: .seconds(rows == nil ? 10 : 300)))
        }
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

    /// A marker-free row is unknown, not certified clean. Probe catalog
    /// only when it has a strict provider identity, simple title and duration.
    private static func numericTrackRef(_ ref: String) -> Bool {
        ref.hasPrefix("ym:") && (1...20).contains(ref.dropFirst(3).utf8.count) &&
            ref.dropFirst(3).utf8.allSatisfy { (48...57).contains($0) }
    }

    static func needsUnmarkedProbe(_ track: Track) -> Bool {
        numericTrackRef(track.ref) && !track.explicit && track.durationMs > 0 &&
            !normalized(track.title).isEmpty && !normalized(track.artist).isEmpty &&
            track.title.rangeOfCharacter(from: CharacterSet(charactersIn: "()[]")) == nil &&
            !artistIDs(track).isEmpty && artistIDs(track).count == track.artists.count
    }

    private static func artistIDs(_ track: Track) -> Set<String> {
        Set(track.artists.map(\.ref).filter {
            $0.hasPrefix("yma:") && $0.count > 4 && $0.dropFirst(4).utf8.allSatisfy { (48...57).contains($0) }
        })
    }

    static func needsAlternate(_ track: Track, censor: Bool) -> Bool {
        guard track.ref.hasPrefix("ym:"), track.durationMs > 0 else { return false }
        if censor { return track.explicit }
        return !track.explicit && (track.title.range(of: clean, options: .regularExpression) != nil ||
                                  needsUnmarkedProbe(track))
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
    private static func sameEditionEvidence(_ lhs: Track, _ rhs: Track) -> Bool {
        lhs.ref == rhs.ref && normalized(lhs.title) == normalized(rhs.title) && normalized(lhs.artist) == normalized(rhs.artist) &&
            lhs.durationMs == rhs.durationMs && lhs.explicit == rhs.explicit && lhs.available == rhs.available &&
            lhs.artists.count == rhs.artists.count && zip(lhs.artists, rhs.artists).allSatisfy {
                $0.0.ref == $0.1.ref && normalized($0.0.name) == normalized($0.1.name)
            } && lhs.album?.ref == rhs.album?.ref && lhs.album.map { normalized($0.title) } == rhs.album.map { normalized($0.title) } &&
            lhs.releaseYear == rhs.releaseYear
    }

    static func originalVersion(of track: Track, in rows: [Track]) -> Track? {
        guard needsAlternate(track, censor: false) else { return nil }
        let title = normalized(track.title.replacingOccurrences(of: clean, with: "", options: .regularExpression))
        let artist = normalized(track.artist)
        guard !title.isEmpty, !artist.isEmpty else { return nil }
        let unmarked = needsUnmarkedProbe(track)
        let matches = rows.filter {
            $0.ref.hasPrefix("ym:") && $0.ref != track.ref && $0.available && $0.explicit &&
                $0.durationMs > 0 && abs($0.durationMs - track.durationMs) <= (unmarked ? 250 : 2000) &&
                normalized($0.artist) == artist && artistIDsAgree(track, $0) &&
                (!unmarked || (numericTrackRef($0.ref) && artistIDs(track) == artistIDs($0) && artistIDs($0).count == $0.artists.count)) &&
                $0.title.range(of: clean, options: .regularExpression) == nil &&
                normalized($0.title.replacingOccurrences(of: explicit, with: "", options: .regularExpression)) == title
        }
        // Unknown source metadata is never clean evidence. Only a unique
        // distinct explicit candidate with exact identity and bounded provider duration rounding wins.
        if unmarked {
            let groups = Dictionary(grouping: rows.filter { $0.ref.hasPrefix("ym:") }, by: \.ref)
            guard groups.values.allSatisfy({ group in group.allSatisfy { sameEditionEvidence($0, group[0]) } }) else { return nil }
            guard let match = matches.first, matches.allSatisfy({ $0.ref == match.ref }),
                  rows.filter({ $0.ref == match.ref }).allSatisfy({ sameEditionEvidence($0, match) }) else { return nil }
            return match
        }
        return matches.min { abs($0.durationMs - track.durationMs) < abs($1.durationMs - track.durationMs) }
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
