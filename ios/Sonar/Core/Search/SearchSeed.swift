import Foundation

/// Запрос от другого экрана относится к сессии, в которой нажали «Искать вручную».
/// При смене владельца или режима даже на мгновение его не применяем.
struct SearchSeed: Equatable, Sendable {
    let id = UUID()
    let text: String
    let owner: String
    let offlineRevision: UInt64

    static func consume(_ seed: Self, pending: inout Self?, owner: String, offlineRevision: UInt64) -> String? {
        guard pending?.id == seed.id else { return nil }
        pending = nil
        guard owner == seed.owner, offlineRevision == seed.offlineRevision else { return nil }
        return seed.text
    }
}
