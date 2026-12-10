import Foundation

/// Настоящие источники для `OnboardingStore`: аккаунт и офлайн-режим приложения, сервисы из Keychain (`MusicCore`, `SpotifyCore`).
/// Подключено — то же, что показывает «Сервисы»: есть сохранённый вход (без проверки сетью, поток первого запуска её не ждёт).
/// Аккаунт и офлайн берутся при каждом обращении, а не при создании: так тест чужого `AccountStore` не поднимает общий.
@MainActor
final class LiveOnboardingSources: OnboardingSources {
    private let injectedAccount: AccountStore?
    private let injectedOffline: OfflineMode?

    init(account: AccountStore? = nil, offline: OfflineMode? = nil) {
        injectedAccount = account
        injectedOffline = offline
    }

    private var account: AccountStore { injectedAccount ?? .shared }

    var signedIn: Bool { account.signedIn }
    var serverEnabled: Bool { account.enabled() }
    var serverReachable: Bool { account.reachable }
    var offline: Bool { (injectedOffline ?? .shared).isOn }
    var firstSync: Task<Void, Never>? { account.firstSync }

    func connectedServices() async -> [ServiceID] {
        let status = await MusicCore.shared.status()
        let spotify = await SpotifyCore.shared.account
        return OnboardingStore.connectedIDs(status, spotify: spotify != nil)
    }
}
