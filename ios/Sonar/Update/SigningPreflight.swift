import Foundation
#if canImport(Security)
import Security
#endif

// Проверки пары для подписи ДО скачивания обновления: профиль и сертификат не истекли, сертификат подходит к
// профилю (zsign), Team ID и App ID профиля согласованы, и из профиля понятно, под каким bundle id подписывать.
// Целевой bundle id берётся из профиля, а не всегда из установленной копии:
// - явный `application-identifier` (`TEAM.com.x.y`) — ровно `com.x.y`;
// - шаблон (`TEAM.*`, `TEAM.com.x.*`) — bundle id установленного Sonar, если он подходит под шаблон; не подходит —
//   понятная ошибка до скачивания.
// Ничего пользовательского здесь не зашито: и id, и команда приходят из выбранного профиля.
//
// Изоляция: всё nonisolated (enum без состояния, Sendable-ошибки); `SigningStore.preflight` медленный (PKCS#12) —
// вызывать с задачи вне главного потока, как `SigningStore.check`.

enum SigningPreflight {
    enum Failure: LocalizedError, Equatable, Sendable, UpdateMessage {
        case noProfile
        case profileExpired(Date)
        case certificateExpired(Date)
        /// Профиль на шаблон, а установленный Sonar под него не подходит.
        case bundleIdMismatch(installed: String, pattern: String)
        case noInstalledBundleId
        /// `application-identifier` без Team ID профиля или `team-identifier` не тот.
        case entitlementsMismatch
        /// zsign: сертификат не открылся паролем или его нет в профиле.
        case pair(String)

        var messageKey: String {
            switch self {
            case .noProfile: "Профиль .mobileprovision не читается — выбери его заново"
            case .profileExpired: "Профиль .mobileprovision истёк {date} — выбери новый в «Обновлениях»"
            case .certificateExpired: "Сертификат .p12 истёк {date} — выбери новый в «Обновлениях»"
            case .bundleIdMismatch: "Профиль ({pattern}) не подходит к установленному Sonar ({bundle})"
            case .noInstalledBundleId: "Не удалось узнать bundle ID установленного Sonar"
            case .entitlementsMismatch: "В профиле не сходятся Team ID и App ID — выбери другой профиль"
            case .pair: "Пара для подписи не годится: {reason}"
            }
        }

        var messageParams: [String: String] {
            switch self {
            case let .profileExpired(date), let .certificateExpired(date): ["date": SigningPreflight.day(date)]
            case let .bundleIdMismatch(installed, pattern): ["bundle": installed, "pattern": pattern]
            case let .pair(reason): ["reason": reason]
            case .noProfile, .noInstalledBundleId, .entitlementsMismatch: [:]
            }
        }

        var errorDescription: String? { I18n.fill(messageKey, messageParams) }
    }

    /// Дата в сообщении — ISO (2026-12-18), одинаково на всех языках.
    nonisolated static func day(_ date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withFullDate]
        formatter.timeZone = TimeZone(identifier: "UTC")
        return formatter.string(from: date)
    }

    /// Обычный bundle id: буквы, цифры, точки и дефисы, без пустых частей.
    nonisolated static func isPlainBundleId(_ value: String) -> Bool {
        value.range(of: #"\A[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\z"#, options: .regularExpression) != nil
    }

    /// Bundle id, под который подписывать сборку (см. шапку файла).
    nonisolated static func targetBundleId(profile: ProvisioningProfile, installedBundleId: String?) throws -> String {
        guard profile.appIdPrefix != nil else { throw Failure.entitlementsMismatch }
        let pattern = profile.bundleIdPattern
        if !profile.isWildcard {
            guard isPlainBundleId(pattern) else { throw Failure.entitlementsMismatch }
            return pattern
        }
        guard let installed = installedBundleId, !installed.isEmpty else { throw Failure.noInstalledBundleId }
        guard isPlainBundleId(installed), profile.allows(bundleId: installed) else {
            throw Failure.bundleIdMismatch(installed: installed, pattern: pattern)
        }
        return installed
    }

    /// Сроки и согласованность профиля; результат — целевой bundle id. `certificateNotAfter` nil — срок сертификата
    /// неизвестен (не открылся Security), его тогда держит проверка пары zsign.
    nonisolated static func check(profile: ProvisioningProfile, installedBundleId: String?,
                                  certificateNotAfter: Date?, now: Date = Date()) throws -> String {
        if let expires = profile.expirationDate, profile.isExpired(at: now) { throw Failure.profileExpired(expires) }
        if let notAfter = certificateNotAfter, notAfter <= now { throw Failure.certificateExpired(notAfter) }
        if let team = profile.entitlementsTeamId, team != profile.teamId { throw Failure.entitlementsMismatch }
        return try targetBundleId(profile: profile, installedBundleId: installedBundleId)
    }
}

/// Срок сертификата X.509 (DER): `tbsCertificate.validity.notAfter`. На iOS нет публичного API для этой даты
/// (`SecCertificateCopyNotValidAfterDate` — только macOS), поэтому читаем DER сами. Только Foundation — покрыт тестами.
enum CertificateDates {
    /// nil — не сертификат или дата не разобралась.
    nonisolated static func notAfter(_ der: Data) -> Date? {
        var outer = DERReader(Array(der))
        guard let certificate = outer.next(), certificate.tag == 0x30 else { return nil }
        var inCertificate = DERReader(certificate.content)
        guard let tbs = inCertificate.next(), tbs.tag == 0x30 else { return nil }
        var fields = DERReader(tbs.content)
        var field = fields.next()
        if field?.tag == 0xA0 { field = fields.next() } // [0] version
        guard field?.tag == 0x02, // serialNumber
              fields.next()?.tag == 0x30, // signature
              fields.next()?.tag == 0x30, // issuer
              let validity = fields.next(), validity.tag == 0x30 else { return nil }
        var times = DERReader(validity.content)
        guard times.next() != nil, let notAfter = times.next() else { return nil }
        return time(tag: notAfter.tag, text: String(decoding: notAfter.content, as: UTF8.self))
    }

    /// UTCTime (0x17, `YYMMDDHHMMSSZ`, YY ≥ 50 — 19YY) и GeneralizedTime (0x18, `YYYYMMDDHHMMSSZ`), только UTC.
    nonisolated static func time(tag: UInt8, text: String) -> Date? {
        guard text.hasSuffix("Z") else { return nil }
        let digits = Array(text.dropLast())
        guard digits.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
        func number(_ range: Range<Int>) -> Int { Int(String(digits[range])) ?? -1 }
        let year: Int
        let rest: Int
        switch (tag, digits.count) {
        case (0x17, 12):
            let short = number(0 ..< 2)
            year = short >= 50 ? 1900 + short : 2000 + short
            rest = 2
        case (0x18, 14):
            year = number(0 ..< 4)
            rest = 4
        default:
            return nil
        }
        let month = number(rest ..< rest + 2), day = number(rest + 2 ..< rest + 4)
        let hour = number(rest + 4 ..< rest + 6), minute = number(rest + 6 ..< rest + 8), second = number(rest + 8 ..< rest + 10)
        guard (1 ... 12).contains(month), (1 ... 31).contains(day), (0 ... 23).contains(hour), (0 ... 59).contains(minute),
              (0 ... 60).contains(second) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        guard let utc = TimeZone(identifier: "UTC") else { return nil }
        calendar.timeZone = utc
        return calendar.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute,
                                                  second: min(second, 59)))
    }

    struct Element {
        let tag: UInt8
        let content: [UInt8]
    }

    /// Минимальный разбор DER: тег (однобайтовый) и длина (короткая или до 4 байт).
    struct DERReader {
        private let bytes: [UInt8]
        private var position = 0

        init(_ bytes: [UInt8]) { self.bytes = bytes }

        mutating func next() -> Element? {
            guard position + 2 <= bytes.count else { return nil }
            let tag = bytes[position]
            var length = Int(bytes[position + 1])
            position += 2
            if length & 0x80 != 0 {
                let count = length & 0x7F
                guard (1 ... 4).contains(count), position + count <= bytes.count else { return nil }
                length = 0
                for _ in 0 ..< count {
                    length = (length << 8) | Int(bytes[position])
                    position += 1
                }
            }
            guard length >= 0, position + length <= bytes.count else { return nil }
            let content = Array(bytes[position ..< position + length])
            position += length
            return Element(tag: tag, content: content)
        }
    }
}

#if canImport(Security)
/// Сертификат из `.p12` (DER) — для срока. Пароль неверный или формат не тот — nil: это покажет проверка пары zsign.
enum P12Certificate {
    nonisolated static func der(at url: URL, password: String) -> Data? {
        guard let data = try? Data(contentsOf: url) else { return nil }
        var items: CFArray?
        let options = [kSecImportExportPassphrase as String: password] as CFDictionary
        guard SecPKCS12Import(data as CFData, options, &items) == errSecSuccess,
              let list = items as? [[String: Any]], let first = list.first,
              let identityRef = first[kSecImportItemIdentity as String] else { return nil }
        // CFTypeRef → SecIdentity: проверяем тип, затем приводим
        guard CFGetTypeID(identityRef as CFTypeRef) == SecIdentityGetTypeID() else { return nil }
        let identity = identityRef as! SecIdentity // swiftlint:disable:this force_cast
        var certificate: SecCertificate?
        guard SecIdentityCopyCertificate(identity, &certificate) == errSecSuccess, let certificate else { return nil }
        return SecCertificateCopyData(certificate) as Data
    }
}

extension SigningStore {
    /// Все проверки до скачивания; результат — целевой bundle id. Медленно (PKCS#12) — не на главном потоке.
    func preflight(installedBundleId: String?, now: Date = Date()) throws -> String {
        guard isConfigured else { throw SelfUpdateError.notConfigured }
        guard let profile else { throw SigningPreflight.Failure.noProfile }
        // сроки и bundle id — до медленной проверки пары
        _ = try SigningPreflight.check(profile: profile, installedBundleId: installedBundleId, certificateNotAfter: nil, now: now)
        if let reason = check() { throw SigningPreflight.Failure.pair(reason) }
        let notAfter = P12Certificate.der(at: certificateURL, password: password ?? "").flatMap(CertificateDates.notAfter)
        return try SigningPreflight.check(profile: profile, installedBundleId: installedBundleId,
                                          certificateNotAfter: notAfter, now: now)
    }
}
#endif
