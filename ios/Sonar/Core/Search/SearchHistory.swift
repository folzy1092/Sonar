import Foundation
import Observation

/// Только подтверждённый адрес сервера и аккаунт определяют постоянное хранилище.
/// У прежнего ключа search.history владельца нет, его не читаем, не переносим и не удаляем.
@MainActor
@Observable
final class SearchHistory {
    enum Scope: Equatable, Sendable {
        case guest
        case account(String)
        case unverified

        fileprivate var key: String? {
            switch self {
            case .guest: "search.history.v2.guest"
            case let .account(identifier): identifier.isEmpty ? nil : "search.history.v2.user." + identifier
            case .unverified: nil
            }
        }
    }

    private let defaults: UserDefaults
    private let current: @MainActor () -> (owner: String, scope: Scope)
    private var revision = 0

    init(defaults: UserDefaults, current: @escaping @MainActor () -> (owner: String, scope: Scope)) {
        self.defaults = defaults
        self.current = current
    }

    func items(owner: String) -> [String] {
        let active = current()
        guard active.owner == owner, let key = active.scope.key else { return [] }
        _ = revision
        return defaults.stringArray(forKey: key) ?? []
    }

    func remember(_ text: String, owner: String) {
        let item = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !item.isEmpty, !ServiceLink.looksLikeLink(item) else { return }
        let others = items(owner: owner).filter { $0 != item }
        save([item] + others.prefix(19), owner: owner)
    }

    func forget(_ text: String, owner: String) {
        save(items(owner: owner).filter { $0 != text }, owner: owner)
    }

    func clear(owner: String) {
        save([], owner: owner)
    }

    private func save(_ items: [String], owner: String) {
        let active = current()
        guard active.owner == owner, let key = active.scope.key else { return }
        if items.isEmpty { defaults.removeObject(forKey: key) }
        else { defaults.set(items, forKey: key) }
        revision &+= 1
    }
}
