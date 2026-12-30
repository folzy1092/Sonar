import Foundation

/// Запрос от другого экрана относится к сессии, в которой нажали «Искать вручную».
/// При смене владельца или режима даже на мгновение его не применяем.
struct SearchSeed: Equatable, Sendable {
    let id = UUID()
    let text: String
    let owner: String
    let offlineRevision: UInt64
    var versionLookup = false

    /// A deliberate metadata search, never a request to replace the currently playing track.
    /// Use the provider's original display text; do not strip versions or invent an explicit/clean flag.
    static func forVersions(_ track: Track, originatingOwner: String, owner: String, offlineRevision: UInt64,
                            offline: Bool) -> Self? {
        guard owner == originatingOwner, !offline else { return nil }
        guard let query = versionQuery(track) else { return nil }
        return Self(text: query, owner: owner, offlineRevision: offlineRevision, versionLookup: true)
    }

    static func versionQuery(_ track: Track) -> String? {
        let artist = track.artist.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let title = track.title.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let query = artist + " " + title
        guard !artist.isEmpty, !title.isEmpty, isVersionText(query) else { return nil }
        return query
    }

    /// The same text-only gate as the other clients, also used after a user refines the query.
    static func isVersionText(_ value: String) -> Bool {
        guard !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              value.utf16.count <= 512,
              !value.unicodeScalars.contains(where: { $0.value < 32 || (127...159).contains($0.value) }),
              value.range(of: #"(?i)(?:[a-z][a-z0-9+.-]*://|www\.|spotify:|sonar:)"#, options: .regularExpression) == nil,
              value.range(of: #"(?i)(?:soundcloud\.com|music\.yandex\.|open\.spotify\.com|play\.spotify\.com|youtube\.com|youtu\.be|music\.apple\.com|deezer\.com|deezer\.page\.link|vk\.com|vk\.ru|vk\.cc|try-sonar\.ru|snd\.sc)"#, options: .regularExpression) == nil else { return false }
        return !value.split(whereSeparator: \.isWhitespace).contains { ServiceLink.looksLikeLink(String($0).lowercased()) }
    }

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
