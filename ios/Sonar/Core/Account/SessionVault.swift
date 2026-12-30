import Foundation

/// Где лежат секреты: на iPhone — Keychain (`KeychainSecrets`), в тестах — память.
protocol SecretStore: Sendable {
    func string(_ account: String) -> String?
    func has(_ account: String) -> Bool
    /// nil — удалить.
    func set(_ value: String?, _ account: String)
}

extension SecretStore {
    func has(_ account: String) -> Bool { string(account) != nil }
}

/// Секреты в памяти — тесты и Linux.
final class MemorySecrets: SecretStore, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: String] = [:]

    init(_ values: [String: String] = [:]) {
        self.values = values
    }

    func string(_ account: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return values[account]
    }

    func set(_ value: String?, _ account: String) {
        lock.lock()
        values[account] = value
        lock.unlock()
    }
}

/// A short synchronous commit fence for credentials fetched from a particular Sonar login.
/// Holding it only during session mutation or the final local credential commit avoids an ABA
/// re-login with the same token accepting previous asynchronous work.
private final class CredentialSessionFence: @unchecked Sendable {
    let lock = NSLock()
    var generation = UUID()
}

struct CredentialSessionScope: Sendable {
    fileprivate let vault: SessionVault
    fileprivate let generation: UUID
    fileprivate let token: String

    func isCurrent() -> Bool { commit {} }

    /// The caller performs a synchronous local mutation under the same fence as login/logout.
    @discardableResult
    func commit(_ action: () -> Void) -> Bool {
        vault.commitCredentials(generation: generation, token: token, action)
    }
}

/// Сессия Sonar и id устройства. Токен сессии — только здесь (Keychain «только это устройство»), не в
/// настройках и не в синке. Пользователь хранится рядом, чтобы профиль был виден до ответа `GET /me`.
struct SessionVault: Sendable {
    let secrets: SecretStore
    private let credentialFence = CredentialSessionFence()

    init(secrets: SecretStore) { self.secrets = secrets }

    func credentialSession(for token: String?) -> CredentialSessionScope? {
        credentialFence.lock.withLock {
            guard let token, self.token == token else { return nil }
            return CredentialSessionScope(vault: self, generation: credentialFence.generation, token: token)
        }
    }

    fileprivate func commitCredentials(generation: UUID, token: String, _ action: () -> Void) -> Bool {
        credentialFence.lock.withLock {
            guard credentialFence.generation == generation, self.token == token else { return false }
            action()
            return true
        }
    }

    static let tokenAccount = "session"
    static let userAccount = "user"
    static let deviceAccount = "device_id"
    private static let smartAccount = "smart_playlist_scope"
    /// База обмена входами в сервисы (`CredentialSync`): сервис → хэш того, что было на сервере.
    static let credBaseAccount = "cred_base"

    var token: String? {
        secrets.string(Self.tokenAccount).flatMap { $0.isEmpty ? nil : $0 }
    }

    var user: AccountUser? {
        secrets.string(Self.userAccount).flatMap { try? JSONDecoder().decode(AccountUser.self, from: Data($0.utf8)) }
    }

    func save(_ result: AuthResult) {
        credentialFence.lock.withLock {
            credentialFence.generation = UUID()
            smartPlaylistScopeKey = nil  // старое подтверждение не относится к новой сессии
            secrets.set(result.session, Self.tokenAccount)
            secrets.set(nil, Self.credBaseAccount)
            saveUser(result.user)
        }
    }

    /// Хэш подтверждённой пары адреса и аккаунта, не токен и не содержимое списков.
    var smartPlaylistScopeKey: String? {
        get { secrets.string(Self.smartAccount) }
        nonmutating set { secrets.set(newValue, Self.smartAccount) }
    }

    /// Хэши, не сами ключи. Новая сессия (вход, выход) — база пустая: первый обмен сливает без «удалений».
    var credBase: CredentialSync.Base {
        get {
            secrets.string(Self.credBaseAccount)
                .flatMap { try? JSONDecoder().decode(CredentialSync.Base.self, from: Data($0.utf8)) } ?? [:]
        }
        nonmutating set {
            let data = try? JSONEncoder().encode(newValue)
            secrets.set(data.map { String(decoding: $0, as: UTF8.self) }, Self.credBaseAccount)
        }
    }

    func saveUser(_ user: AccountUser) {
        if let data = try? JSONEncoder().encode(user) {
            secrets.set(String(decoding: data, as: UTF8.self), Self.userAccount)
        }
    }

    /// Выход: токен и профиль стираются, id устройства остаётся.
    func clear() {
        credentialFence.lock.withLock {
            credentialFence.generation = UUID()
            smartPlaylistScopeKey = nil
            secrets.set(nil, Self.tokenAccount)
            secrets.set(nil, Self.userAccount)
            secrets.set(nil, Self.credBaseAccount)
        }
    }

    /// Постоянный id устройства: UUID, создаётся один раз. В Keychain он переживает переустановку
    /// Sonar (как в Shadow) — сервер узнаёт тот же iPhone и не плодит записей в «Устройствах».
    var deviceId: String {
        if let id = secrets.string(Self.deviceAccount), !id.isEmpty { return id }
        let id = UUID().uuidString.lowercased()
        secrets.set(id, Self.deviceAccount)
        return id
    }
}
