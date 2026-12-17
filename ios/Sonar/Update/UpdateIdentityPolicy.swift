import Foundation

/// ID из Info.plist нужен для выбора wildcard; принадлежность установленной копии он не доказывает.
struct InstalledUpdateIdentity: Equatable, Sendable {
    let bundleID: String?
    let signedApplicationID: String?

    static func current() -> Self {
        // На iPhone у нас пока нет проверенного источника *подписанного* application-identifier.
        // В частности, embedded.mobileprovision разрешает entitlement, но сам его не подтверждает.
        Self(bundleID: Bundle.main.bundleIdentifier, signedApplicationID: nil)
    }
}

enum UpdateIdentityBlock: String, LocalizedError, Sendable {
    case unreadableProfile, noBundleID, wildcardMismatch, otherBundle, unverifiedInstalled, otherSignedID
    case expiredProfile, unknownExpiration, unverifiedResult, differentResult

    var errorDescription: String? {
        switch self {
        case .unreadableProfile: "Не удалось подтвердить App ID выбранного профиля."
        case .noBundleID: "Не удалось определить Bundle ID установленного Sonar."
        case .wildcardMismatch: "Шаблон профиля не разрешает Bundle ID этой копии. Новый ID не создавался."
        case .otherBundle: "У профиля другой Bundle ID. Это отдельное приложение, а не обновление. Текущая копия останется на месте."
        case .unverifiedInstalled: "Подписанный App ID установленной копии не подтвержден. Обновление не начато; текущая копия сохранена."
        case .otherSignedID: "Подписанный App ID не совпадает с целевым, даже если Bundle ID выглядит так же. Текущая копия сохранена."
        case .expiredProfile: "Срок действия профиля истек."
        case .unknownExpiration: "Срок действия профиля не подтвержден."
        case .unverifiedResult: "Итоговая подпись подготовленной сборки не подтверждена. Установка не начата."
        case .differentResult: "В итоговой подписи другой App ID. Установка не начата."
        }
    }
}

struct UpdateIdentityPlan: Equatable, Sendable {
    let targetBundleID: String?
    let targetApplicationID: String?
    let block: UpdateIdentityBlock?

    func requireInPlace() throws -> String {
        if let block { throw block }
        guard let targetApplicationID else { throw UpdateIdentityBlock.unreadableProfile }
        return targetApplicationID
    }
}

enum UpdateIdentityPolicy {
    static func plan(installed: InstalledUpdateIdentity, profile: ProvisioningProfile?, now: Date = Date()) -> UpdateIdentityPlan {
        guard let profile else {
            return UpdateIdentityPlan(targetBundleID: nil, targetApplicationID: nil, block: .unreadableProfile)
        }
        let installedBundle = installed.bundleID.flatMap { ProvisioningProfile.validBundleID($0) ? $0 : nil }
        let target = profile.isWildcard
            ? installedBundle.flatMap { profile.allows(bundleId: $0) ? $0 : nil }
            : profile.bundleIdPattern
        let full = target.map { profile.appIDPrefix + "." + $0 }
        let block: UpdateIdentityBlock?
        if installedBundle == nil { block = .noBundleID }
        else if target == nil { block = .wildcardMismatch }
        else if target != installedBundle { block = .otherBundle }
        else if profile.expirationDate == nil { block = .unknownExpiration }
        else if profile.isExpired(at: now) { block = .expiredProfile }
        else if installed.signedApplicationID == nil { block = .unverifiedInstalled }
        else if installed.signedApplicationID != full { block = .otherSignedID }
        else { block = nil }
        return UpdateIdentityPlan(targetBundleID: target, targetApplicationID: full, block: block)
    }

    /// Этот параметр должен приходить от независимой проверки подписи, не из профиля или Info.plist.
    static func requireVerifiedResult(expected: String, verifiedApplicationID: String?) throws {
        guard let verifiedApplicationID else { throw UpdateIdentityBlock.unverifiedResult }
        guard expected == verifiedApplicationID else { throw UpdateIdentityBlock.differentResult }
    }
}
