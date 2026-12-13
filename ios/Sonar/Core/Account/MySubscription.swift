import Foundation

// Своя подписка на iPhone: с сервера (`GET /me` → `subscription`, `AccountStore.user`), с проверкой подписи сервера
// (`SubscriptionSignature`). Статус «Dev» — флаг аккаунта с сервера, не ник. Без входа — бесплатная.
// Отдельно от `SonarDeep.swift`: тот — чистый Foundation (тесты на Linux), а здесь — хранилища приложения.
extension SonarDeep {
    /// Своя подписка сейчас (как ПК `mySubscription`).
    @MainActor static func mine() -> Subscription {
        let user = AccountStore.shared.user
        return subscriptionOf(username: nil, server: verified(user?.subscription, userID: user?.id))
    }

    /// Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev»: для значка подписки у имени
    /// в профиле (как ПК `myPaidSubscription`, `deepBadgeText`).
    @MainActor static func minePaid() -> Subscription {
        let user = AccountStore.shared.user
        var server = verified(user?.subscription, userID: user?.id)
        server?.dev = false
        return subscriptionOf(username: nil, server: server)
    }
}
