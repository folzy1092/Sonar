import Foundation
import Observation

/// Режим «Тестировать как бесплатный пользователь» (как ПК `lib/free-test.svelte.ts`): только в памяти — не
/// UserDefaults, не настройки, не синк. По умолчанию выключен; перезапуск, выход, смена аккаунта и `/me` без `dev`
/// (или с неверной подписью) его сбрасывают — `AccountStore` зовёт `sync` на каждой смене `user`.
/// `notice` — причина отказа в платном действии (предел плейлистов и т. п.); `RootView` показывает её тостом.
@MainActor
@Observable
final class DeepAccess {
    static let shared = DeepAccess()

    /// Аккаунт, для которого режим включён; nil — выключен.
    private(set) var testOwnerID: String?
    /// Отказ в платном действии — тост; показали — обнулить.
    var notice: String?
    /// Ключ проверки подписи (тесты подставляют свой, как в `SubscriptionSignatureTests`).
    @ObservationIgnored var signingKey = SubscriptionSignature.publicKey

    init() {}

    func activeFor(_ userID: String?) -> Bool { testOwnerID != nil && testOwnerID == userID }

    /// Включить для вошедшего подтверждённого Dev; иначе ничего. → включился ли.
    @discardableResult
    func enable(for user: AccountUser?) -> Bool {
        guard let user, isVerifiedDev(user) else { return false }
        testOwnerID = user.id
        return true
    }

    func disable() { testOwnerID = nil }

    /// Сменился аккаунт, вышли или пришёл `/me` без `dev` — режим выключается.
    func sync(_ user: AccountUser?) {
        guard let owner = testOwnerID else { return }
        guard let user, user.id == owner, isVerifiedDev(user) else {
            testOwnerID = nil
            return
        }
    }

    func refuse(_ text: String) { notice = text }

    private func isVerifiedDev(_ user: AccountUser) -> Bool {
        let server = SonarDeep.verified(user.subscription, userID: user.id, key: signingKey)
        return SonarDeep.subscriptionOf(username: nil, server: server).tier == .dev
    }
}
