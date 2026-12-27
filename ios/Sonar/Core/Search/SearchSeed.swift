import Foundation

/// Запрос от другого экрана относится к сессии, в которой нажали «Искать вручную».
/// При смене владельца или режима даже на мгновение его не применяем.
struct SearchSeed: Equatable, Sendable {
    let id = UUID()
    let text: String
    let owner: String
    let offlineRevision: UInt64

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
