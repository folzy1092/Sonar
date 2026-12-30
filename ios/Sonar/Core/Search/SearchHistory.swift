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

    private func savedKey(_ owner: String) -> String? {
        let active = current()
        guard active.owner == owner, let key = active.scope.key else { return nil }
        return key + ".saved"
    }

    func canSave(owner: String) -> Bool { savedKey(owner) != nil }

    func saved(owner: String) -> [SavedSearch] {
        _ = revision
        guard let key = savedKey(owner), let data = defaults.data(forKey: key),
              let rows = try? JSONDecoder().decode([SavedSearch].self, from: data) else { return [] }
        return rows.filter(\.valid)
    }

    @discardableResult
    func saveSearch(_ search: SavedSearch, owner: String) -> Bool {
        guard search.valid, let key = savedKey(owner) else { return false }
        let rows = [search] + saved(owner: owner).filter { $0 != search }
        guard let data = try? JSONEncoder().encode(rows) else { return false }
        defaults.set(data, forKey: key)
        revision &+= 1
        return true
    }

    func deleteSearch(_ search: SavedSearch, owner: String) {
        guard let key = savedKey(owner) else { return }
        let rows = saved(owner: owner).filter { $0 != search }
        if rows.isEmpty { defaults.removeObject(forKey: key) }
        else if let data = try? JSONEncoder().encode(rows) { defaults.set(data, forKey: key) }
        revision &+= 1
    }

    // A prior history entry can contain line breaks (including CRLF); keep the
    // original text but use spaces for validation. Other control characters and
    // embedded URLs still fail the common text-only gate.
    nonisolated private static func isHistoryText(_ text: String) -> Bool {
        ServiceLink.isTextQuery(text.replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " "))
    }

    func items(owner: String) -> [String] {
        let active = current()
        guard active.owner == owner, let key = active.scope.key else { return [] }
        _ = revision
        return (defaults.stringArray(forKey: key) ?? []).filter(Self.isHistoryText)
    }

    func remember(_ text: String, owner: String) {
        let item = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.isHistoryText(item) else { return }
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
