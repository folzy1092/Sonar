import Foundation

// Своя подписка на iPhone: с сервера (`GET /me` → `subscription`, `AccountStore.user`), с проверкой подписи сервера
// (`SubscriptionSignature`). Статус «Dev» — флаг аккаунта с сервера, не ник. Без входа — бесплатная.
// Отдельно от `SonarDeep.swift`: тот — чистый Foundation (тесты на Linux), а здесь — хранилища приложения.
// `mine()` — ЭФФЕКТИВНЫЕ права (с режимом «Тестировать как бесплатный пользователь», `DeepAccess` + `SonarDeepAccess`):
// по ним работают замки и движок звука. Настоящие (значок «Dev», инструменты разработчика) — `mineReal()`.
extension SonarDeep {
    /// Настоящая подписка аккаунта, без режима тестирования (как ПК `myRealSubscription`).
    @MainActor static func mineReal() -> Subscription {
        let user = AccountStore.shared.user
        return subscriptionOf(username: nil, server: verified(user?.subscription, userID: user?.id))
    }

    /// Своя подписка сейчас (как ПК `mySubscription`): права, по которым работает приложение.
    @MainActor static func mine() -> Subscription {
        let user = AccountStore.shared.user
        return effective(mineReal(), signedIn: user != nil, testFree: DeepAccess.shared.activeFor(user?.id))
    }

    /// Настоящая оплаченная подписка (или место в чужой) — без статуса «Dev»: для значка подписки у имени
    /// в профиле (как ПК `myPaidSubscription`, `deepBadgeText`).
    @MainActor static func minePaid() -> Subscription {
        let user = AccountStore.shared.user
        var server = verified(user?.subscription, userID: user?.id)
        server?.dev = false
        return subscriptionOf(username: nil, server: server)
    }

    /// Аккаунт — подтверждённый сервером Dev (режим тестирования не влияет).
    @MainActor static var amDev: Bool { mineReal().tier == .dev }

    /// Переключатель «Тестировать как бесплатный пользователь» показывать.
    @MainActor static var testFreeAvailable: Bool { canTestFree(mineReal(), signedIn: AccountStore.shared.user != nil) }

    /// Режим тестирования Free сейчас действует.
    @MainActor static var testFreeOn: Bool {
        let user = AccountStore.shared.user
        return testFreeActive(mineReal(), signedIn: user != nil, on: DeepAccess.shared.activeFor(user?.id))
    }

    @MainActor static func setTestFree(_ on: Bool) {
        if on { DeepAccess.shared.enable(for: AccountStore.shared.user) } else { DeepAccess.shared.disable() }
    }

    /// Почему функции открыты или закрыты (экран подписки).
    @MainActor static var myAccessBasis: AccessBasis {
        let user = AccountStore.shared.user
        return accessBasis(mineReal(), signedIn: user != nil, testFree: DeepAccess.shared.activeFor(user?.id))
    }

    /// Оплата на сервере включена — покупку предлагать.
    @MainActor static var myPaymentsOpen: Bool { paymentsOpen(mineReal(), signedIn: AccountStore.shared.user != nil) }

    /// Причина отказа в платном действии — для тоста.
    @MainActor static var deepReason: String {
        testFreeOn ? t("Режим тестирования Free: это только с Sonar Deep") : t("Только с Sonar Deep")
    }

    /// Ещё один свой плейлист можно; нельзя — причина тостом (`DeepAccess.notice`).
    @MainActor static func roomForPlaylist(count: Int) -> Bool {
        if canCreatePlaylist(count: count, mine(), quotas: myQuotasOn) { return true }
        let n = ["n": String(freePlaylists)]
        DeepAccess.shared.refuse(testFreeOn ? t("Режим тестирования Free: без Sonar Deep до {n} своих плейлистов", n) + " " + quotaTestNote
                                            : t("Без Sonar Deep до {n} своих плейлистов", n))
        return false
    }

    /// Пределы плейлистов / переноса действуют сейчас (`quotasOn`: тест Free или включённые владельцем).
    @MainActor static var myQuotasOn: Bool { quotasOn(mine(), testing: testFreeOn) }

    /// Вместимость обычного личного плейлиста. Лимит импорта и число списков независимы.
    @MainActor static var myPlaylistLimit: Int? {
        if myQuotasOn { return PlaylistCompare.freeRows }
        return freeQuotasLive && mine().enforced ? 2_000 : nil
    }

    /// Пометка к отказу по пределу в тесте Free: для настоящих Free предел ещё не включён (docs/DEEP.md).
    @MainActor static var quotaTestNote: String { t("Для всех этот предел ещё не включён — он действует только в режиме тестирования.") }
}
