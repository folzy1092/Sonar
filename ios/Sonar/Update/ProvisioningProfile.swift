import Foundation

/// Поля `.mobileprovision`, важные для переподписи. Файл — CMS SignedData с plist внутри; читаем только
/// plist (подпись CMS не проверяем — профиль выбрал сам пользователь). Порт ShadowProvisioningProfile.
/// Только Foundation — покрыт тестами.
struct ProvisioningProfile: Equatable, Sendable {
    var name: String
    var teamId: String
    var teamName: String
    /// Префикс App ID может отличаться от Team ID у старых учётных записей Apple.
    let appIDPrefix: String
    /// "PREFIX.bundle.id" или "PREFIX.*".
    var applicationIdentifier: String
    var expirationDate: Date?
    var deviceCount: Int
    var provisionsAllDevices: Bool
    var apsEnvironment: String?
    /// DER каждого сертификата, которому профиль разрешает подписывать.
    var developerCertificates: [Data]

    /// Разделитель и обе части уже проверены при чтении профиля.
    var bundleIdPattern: String { String(applicationIdentifier.dropFirst(appIDPrefix.count + 1)) }

    private static func validAppleID(_ id: String) -> Bool {
        id.utf8.count == 10 && id.utf8.allSatisfy { (65...90).contains($0) || (48...57).contains($0) }
    }

    static func validBundleID(_ id: String) -> Bool {
        let segments = id.split(separator: ".", omittingEmptySubsequences: false)
        return !id.isEmpty && segments.allSatisfy { segment in
            !segment.isEmpty && segment.utf8.allSatisfy {
                (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || $0 == 45
            }
        }
    }

    private static func validPattern(_ pattern: String) -> Bool {
        if pattern == "*" { return true }
        return validBundleID(pattern.hasSuffix(".*") ? String(pattern.dropLast(2)) : pattern)
    }

    var isWildcard: Bool {
        bundleIdPattern == "*" || bundleIdPattern.hasSuffix(".*")
    }

    func isExpired(at date: Date = Date()) -> Bool {
        guard let expirationDate else { return false }
        return expirationDate <= date
    }

    /// Подходит ли профиль к bundle id установленной копии (ESign мог переименовать id).
    func allows(bundleId: String) -> Bool {
        guard Self.validBundleID(bundleId) else { return false }
        let pattern = bundleIdPattern
        if pattern == "*" { return true }
        if pattern.hasSuffix(".*") { return bundleId.hasPrefix(String(pattern.dropLast())) }
        return pattern == bundleId
    }

    static func plistData(in data: Data) -> Data? {
        guard let start = data.range(of: Data("<?xml".utf8)) ?? data.range(of: Data("<plist".utf8)),
              let end = data.range(of: Data("</plist>".utf8), in: start.lowerBound ..< data.endIndex) else {
            return nil
        }
        return data.subdata(in: start.lowerBound ..< end.upperBound)
    }

    static func parse(_ data: Data) -> ProvisioningProfile? {
        guard let plistData = plistData(in: data),
              let plist = (try? PropertyListSerialization.propertyList(from: plistData, format: nil)) as? [String: Any] else {
            return nil
        }
        let entitlements = plist["Entitlements"] as? [String: Any] ?? [:]
        guard let teams = plist["TeamIdentifier"] as? [String], teams.count == 1,
              let teamId = teams.first, validAppleID(teamId),
              let prefixes = plist["ApplicationIdentifierPrefix"] as? [String], !prefixes.isEmpty,
              prefixes.allSatisfy(validAppleID),
              let applicationIdentifier = entitlements["application-identifier"] as? String,
              let dot = applicationIdentifier.firstIndex(of: ".") else { return nil }
        let prefix = String(applicationIdentifier[..<dot])
        let pattern = String(applicationIdentifier[applicationIdentifier.index(after: dot)...])
        guard prefixes.contains(prefix), validPattern(pattern) else { return nil }
        if let declaredTeam = entitlements["com.apple.developer.team-identifier"],
           declaredTeam as? String != teamId { return nil }
        return ProvisioningProfile(
            name: plist["Name"] as? String ?? "",
            teamId: teamId,
            teamName: plist["TeamName"] as? String ?? "",
            appIDPrefix: prefix,
            applicationIdentifier: applicationIdentifier,
            expirationDate: plist["ExpirationDate"] as? Date,
            deviceCount: (plist["ProvisionedDevices"] as? [String])?.count ?? 0,
            provisionsAllDevices: plist["ProvisionsAllDevices"] as? Bool ?? false,
            apsEnvironment: entitlements["aps-environment"] as? String,
            developerCertificates: plist["DeveloperCertificates"] as? [Data] ?? []
        )
    }
}
