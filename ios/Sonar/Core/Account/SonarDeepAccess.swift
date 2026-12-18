import Foundation

// Эффективные права и их основание — порт ПК `windows/src/lib/access.ts` (docs/SONAR_PARALLEL_PLAYER_MIX_DEEP.md «G»).
// Чистый Foundation (тесты без приложения). Режим «Тестировать как бесплатный пользователь» включает только
// подтверждённый сервером Dev; в нём — бесплатный Sonar с включёнными пределами и замками, даже при выключенных платежах
// и настоящей Deep. Правила менять в обоих местах (ПК `access.ts`, Android `DeepAccess.kt`).
extension SonarDeep {
    /// Почему функции открыты или закрыты — для экрана подписки, отдельно от оплаты.
    enum AccessBasis: String, Equatable, Sendable {
        case paid, seat, dev, testFree, paymentsOff, guest, free
    }

    /// Пределы бесплатного (ПК `FREE_LIMITS`): своих плейлистов и треков за один перенос.
    static let freePlaylists = 5
    static let freeImportTracks = 2000

    /// Включить тест Free можно только вошедшему Dev из проверенного `/me` (не по нику).
    static func canTestFree(_ real: Subscription, signedIn: Bool) -> Bool { signedIn && real.tier == .dev }

    /// Режим действует: включён и аккаунт по-прежнему подтверждённый Dev.
    static func testFreeActive(_ real: Subscription, signedIn: Bool, on: Bool) -> Bool {
        on && canTestFree(real, signedIn: signedIn)
    }

    /// Права, по которым работает приложение: в тесте Free — бесплатный Sonar с пределами, иначе настоящие.
    static func effective(_ real: Subscription, signedIn: Bool, testFree: Bool) -> Subscription {
        guard testFreeActive(real, signedIn: signedIn, on: testFree) else { return real }
        var free = freeSubscription
        free.enforced = true
        return free
    }

    /// Основание доступа: тест Free → Dev → место → оплаченная → гость → платежи выключены → Free.
    static func accessBasis(_ real: Subscription, signedIn: Bool, testFree: Bool) -> AccessBasis {
        if testFreeActive(real, signedIn: signedIn, on: testFree) { return .testFree }
        switch real.tier {
        case .dev: return .dev
        case .deep: return real.seat ? .seat : .paid
        case .free:
            if !signedIn { return .guest }
            return real.enforced ? .free : .paymentsOff
        }
    }

    /// Ключ перевода основания.
    static func basisText(_ basis: AccessBasis) -> String {
        switch basis {
        case .paid: return "Оплаченная подписка"
        case .seat: return "Место в подписке"
        case .dev: return "Dev"
        case .testFree: return "Режим тестирования Free"
        case .paymentsOff: return "Платежи выключены — ограничения сняты"
        case .guest: return "Без входа — ограничения не действуют"
        case .free: return "Бесплатный Sonar"
        }
    }

    /// Предлагать покупку: оплата включена (`limits` в подписанном `/me`); без входа — не прячем.
    static func paymentsOpen(_ real: Subscription, signedIn: Bool) -> Bool { !signedIn || real.enforced }

    /// Пределы плейлистов / переноса для настоящих Free — ждут решения владельца (docs/DEEP.md); в режиме теста Free
    /// действуют всегда. Менять в трёх местах: здесь, ПК `FREE_QUOTAS_LIVE`, Android `DeepAccess.FREE_QUOTAS_LIVE`.
    static let freeQuotasLive = false

    /// Действуют ли пределы плейлистов / переноса (ПК `quotasOn`): тест Free — всегда; иначе — только с `freeQuotasLive`,
    /// при включённой оплате и без Deep. Замки реверба, пространства и сведения от этого не зависят (`locked`).
    static func quotasOn(_ sub: Subscription, testing: Bool, live: Bool = freeQuotasLive) -> Bool {
        testing || (live && sub.enforced && !sub.unlimited)
    }

    /// Можно ли создать ещё один свой плейлист (ПК `canCreatePlaylist`). Созданные сверх предела не трогаются.
    static func canCreatePlaylist(count: Int, _ sub: Subscription, quotas: Bool) -> Bool {
        sub.unlimited || !quotas || count < freePlaylists
    }

    /// Сколько треков перенести за раз (ПК `importCap`).
    static func importCap(_ total: Int, _ sub: Subscription, quotas: Bool) -> Int {
        sub.unlimited || !quotas ? total : min(total, freeImportTracks)
    }
}
