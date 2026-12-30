import Foundation

/// Запрос от другого экрана относится к сессии, в которой нажали «Искать вручную».
/// При смене владельца или режима даже на мгновение его не применяем.
struct SearchSeed: Equatable, Sendable {
    let id = UUID()
    let text: String
    let owner: String
    let offlineRevision: UInt64
    var versionLookup = false
    var versionOrigin: ServiceID? = nil

    /// A deliberate metadata search, never a request to replace the currently playing track.
    /// Keep the provider's Track unchanged. Only remove one known terminal editorial marker from the query.
    static func forVersions(_ track: Track, originatingOwner: String, owner: String, offlineRevision: UInt64,
                            offline: Bool) -> Self? {
        guard owner == originatingOwner, !offline else { return nil }
        guard let query = versionQuery(track) else { return nil }
        return Self(text: query, owner: owner, offlineRevision: offlineRevision, versionLookup: true,
                    versionOrigin: ServiceRegistry.service(of: track.ref))
    }

    static func versionQuery(_ track: Track) -> String? {
        let artist = track.artist.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let title = track.title.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let query = artist + " " + title
        guard !artist.isEmpty, !title.isEmpty, isVersionText(query) else { return nil }
        // Only a terminal edition label may be omitted from this *search query*. Keep the
        // actual Track, ID and provider metadata unchanged; never drop remix/live/radio edit.
        let terminal = #"(?:\((?:[Cc][Ll][Ee][Aa][Nn]|[Cc][Ee][Nn][Ss][Oo][Rr][Ee][Dd]|[Ee][Xx][Pp][Ll][Ii][Cc][Ii][Tt])\)|\[(?:[Cc][Ll][Ee][Aa][Nn]|[Cc][Ee][Nn][Ss][Oo][Rr][Ee][Dd]|[Ee][Xx][Pp][Ll][Ii][Cc][Ii][Tt])\])$"#
        if let range = title.range(of: terminal, options: .regularExpression) {
            let base = String(title[..<range.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
            if !base.isEmpty { return artist + " " + base }
        }
        return query
    }

    /// The same text-only gate as the other clients, also used after a user refines the query.
    static func isVersionText(_ value: String) -> Bool { ServiceLink.isTextQuery(value) }

    /// The version-search list consists of alternative choices, never an implicit playback queue.
    static func playbackSelection(_ tracks: [Track], at index: Int, versionLookup: Bool) -> (tracks: [Track], at: Int)? {
        guard tracks.indices.contains(index), !versionLookup || tracks[index].available else { return nil }
        return versionLookup ? ([tracks[index]], 0) : (tracks, index)
    }

    /// Принять обе части выдачи вместе, после последнего await.
    func results(_ tracks: [Track], more: SearchResults?, owner: String, offlineRevision: UInt64) -> SearchResults? {
        guard owner == self.owner, offlineRevision == self.offlineRevision, !Task.isCancelled else { return nil }
        var result = more ?? SearchResults()
        result.tracks = tracks
        return SearchMatch(text).ordered(result)
    }

    static func consume(_ seed: Self, pending: inout Self?, owner: String, offlineRevision: UInt64) -> String? {
        guard pending?.id == seed.id else { return nil }
        pending = nil
        guard owner == seed.owner, offlineRevision == seed.offlineRevision else { return nil }
        return seed.text
    }
}
