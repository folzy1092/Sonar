import Foundation

/// Идентификаторы из PlaylistVersion.keys до фильтрации. Действие относится только к этой версии списка.
struct PlaylistAccess: Sendable {
    let remaining: Int?
    private let playable: Set<String>?

    init(ids: [String], limit: Int?) {
        remaining = limit.map { max(0, $0 - ids.count) }
        // Для прежних списков Deep свыше 2000, как на сервере, ограничено только добавление.
        playable = limit == 500 && ids.count > 500 ? Set(ids.prefix(500)) : nil
    }

    func allows(_ id: String) -> Bool { playable?.contains(id) ?? true }
}
