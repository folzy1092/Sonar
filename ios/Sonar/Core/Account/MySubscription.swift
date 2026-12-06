import Foundation

// Своя подписка на iPhone: с сервера (`GET /me` → `subscription`, `AccountStore.user`), без входа — по нику (статус
// «Dev»). Отдельно от `SonarDeep.swift`: тот — чистый Foundation (тесты на Linux), а здесь — хранилища приложения.
extension SonarDeep {
    /// Своя подписка сейчас (как ПК `mySubscription`).
    @MainActor static func mine() -> Subscription {
        let user = AccountStore.shared.user
        return subscriptionOf(username: user?.username ?? SettingsStore.shared.string(LookKey.profileUsername),
                              server: user?.subscription)
    }

    /// Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev» по нику: для значка подписки у имени
    /// в профиле (как ПК `myPaidSubscription`, `deepBadgeText`).
    @MainActor static func minePaid() -> Subscription {
        subscriptionOf(username: nil, server: AccountStore.shared.user?.subscription)
    }
}
