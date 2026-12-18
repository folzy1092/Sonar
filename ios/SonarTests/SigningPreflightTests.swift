import XCTest
@testable import Sonar

/// Проверки пары до скачивания (`SigningPreflight`), срок сертификата из DER (`CertificateDates`) и подготовка бандла
/// под bundle id из профиля (`BundlePreparer.prepare(targetBundleId:)`). Все id и Team ID здесь — выдуманные.
final class SigningPreflightTests: XCTestCase {
    static let team = "ABCDE12345"
    static let expires = Date(timeIntervalSince1970: 1_900_000_000)
    static let now = Date(timeIntervalSince1970: 1_800_000_000)

    private var temp: URL!

    override func setUpWithError() throws {
        temp = FileManager.default.temporaryDirectory.appendingPathComponent("sonar-preflight-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: temp)
    }

    /// Профиль как настоящий (plist в обёртке CMS), с нужными полями App ID.
    static func profileData(appId: String, prefixes: [String]? = nil, entitlementsTeam: String? = nil,
                            expires: Date = SigningPreflightTests.expires) throws -> Data {
        var entitlements: [String: Any] = ["application-identifier": appId]
        if let entitlementsTeam { entitlements["com.apple.developer.team-identifier"] = entitlementsTeam }
        var plist: [String: Any] = [
            "Name": "Test Profile",
            "TeamName": "Test Team",
            "TeamIdentifier": [team],
            "ExpirationDate": expires,
            "DeveloperCertificates": [Data([1, 2, 3])],
            "Entitlements": entitlements,
        ]
        if let prefixes { plist["ApplicationIdentifierPrefix"] = prefixes }
        let xml = try PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0)
        return Data([0x30, 0x82, 0x01, 0x00, 0x06, 0x09]) + xml + Data([0xA0, 0x82, 0x00])
    }

    private func profile(_ appId: String, prefixes: [String]? = nil, entitlementsTeam: String? = nil,
                         expires: Date = SigningPreflightTests.expires) throws -> ProvisioningProfile {
        try XCTUnwrap(ProvisioningProfile.parse(Self.profileData(appId: appId, prefixes: prefixes,
                                                                 entitlementsTeam: entitlementsTeam, expires: expires)))
    }

    private func check(_ profile: ProvisioningProfile, installed: String?, certificate: Date? = nil) throws -> String {
        try SigningPreflight.check(profile: profile, installedBundleId: installed, certificateNotAfter: certificate, now: Self.now)
    }

    private func assertFailure(_ expected: SigningPreflight.Failure, file: StaticString = #filePath, line: UInt = #line,
                               _ work: () throws -> String) {
        XCTAssertThrowsError(try work(), file: file, line: line) { error in
            XCTAssertEqual(error as? SigningPreflight.Failure, expected, file: file, line: line)
        }
    }

    // MARK: - bundle id из профиля

    func testExplicitProfileSignsUnderItsOwnId() throws {
        let explicit = try profile("\(Self.team).com.example.app")
        XCTAssertEqual(try check(explicit, installed: "com.other.app"), "com.example.app", "явный id важнее установленного")
        XCTAssertEqual(try check(explicit, installed: nil), "com.example.app", "установленный id не нужен")
    }

    func testFullWildcardKeepsInstalledId() throws {
        let wildcard = try profile("\(Self.team).*")
        XCTAssertEqual(try check(wildcard, installed: "com.example.sonar"), "com.example.sonar")
        assertFailure(.noInstalledBundleId) { try check(wildcard, installed: nil) }
        assertFailure(.noInstalledBundleId) { try check(wildcard, installed: "") }
        assertFailure(.bundleIdMismatch(installed: "bad id", pattern: "*")) { try check(wildcard, installed: "bad id") }
    }

    func testPrefixWildcardMustMatchInstalledId() throws {
        let wildcard = try profile("\(Self.team).com.example.*")
        XCTAssertEqual(try check(wildcard, installed: "com.example.sonar"), "com.example.sonar")
        assertFailure(.bundleIdMismatch(installed: "org.other.sonar", pattern: "com.example.*")) {
            try check(wildcard, installed: "org.other.sonar")
        }
        let failure = SigningPreflight.Failure.bundleIdMismatch(installed: "org.other.sonar", pattern: "com.example.*")
        XCTAssertEqual(failure.errorDescription, "Профиль (com.example.*) не подходит к установленному Sonar (org.other.sonar)")
    }

    func testTeamAndAppIdMustAgree() throws {
        // App ID с чужим префиксом, и профиль не объявляет его своим
        assertFailure(.entitlementsMismatch) { try check(try profile("ZZZZZ99999.com.example.app"), installed: nil) }
        // старый App ID со своим префиксом — его называет ApplicationIdentifierPrefix
        let legacy = try profile("ZZZZZ99999.com.example.app", prefixes: ["ZZZZZ99999"])
        XCTAssertEqual(try check(legacy, installed: nil), "com.example.app")
        // team-identifier в Entitlements не тот, что у профиля
        assertFailure(.entitlementsMismatch) {
            try check(try profile("\(Self.team).com.example.app", entitlementsTeam: "OTHER00000"), installed: nil)
        }
        XCTAssertEqual(try check(try profile("\(Self.team).com.example.app", entitlementsTeam: Self.team), installed: nil),
                       "com.example.app")
        // явный id, который не может быть bundle id
        assertFailure(.entitlementsMismatch) { try check(try profile("\(Self.team).com example"), installed: nil) }
    }

    func testPlainBundleIds() {
        XCTAssertTrue(SigningPreflight.isPlainBundleId("com.example.app"))
        XCTAssertTrue(SigningPreflight.isPlainBundleId("com.example-1.App2"))
        XCTAssertFalse(SigningPreflight.isPlainBundleId(""))
        XCTAssertFalse(SigningPreflight.isPlainBundleId("com..app"))
        XCTAssertFalse(SigningPreflight.isPlainBundleId("com.app."))
        XCTAssertFalse(SigningPreflight.isPlainBundleId("com.*"))
        XCTAssertFalse(SigningPreflight.isPlainBundleId("com app"))
    }

    // MARK: - сроки

    func testExpiredProfileAndCertificateStopBeforeDownload() throws {
        let expired = Date(timeIntervalSince1970: 1_700_000_000)
        let old = try profile("\(Self.team).*", expires: expired)
        assertFailure(.profileExpired(expired)) { try check(old, installed: "com.example.sonar") }

        let fresh = try profile("\(Self.team).*")
        assertFailure(.certificateExpired(expired)) { try check(fresh, installed: "com.example.sonar", certificate: expired) }
        XCTAssertEqual(try check(fresh, installed: "com.example.sonar", certificate: Self.expires), "com.example.sonar")
        // срок сертификата не известен — проверка идёт дальше (пару держит zsign)
        XCTAssertEqual(try check(fresh, installed: "com.example.sonar", certificate: nil), "com.example.sonar")

        let failure = SigningPreflight.Failure.profileExpired(expired)
        XCTAssertEqual(failure.messageParams["date"], "2023-11-14")
        XCTAssertTrue(I18n.translate(failure.messageKey, lang: .en, params: failure.messageParams).contains("2023-11-14"))
    }

    // MARK: - срок сертификата из DER

    private static func der(_ tag: UInt8, _ content: [UInt8]) -> [UInt8] {
        let count = content.count
        if count < 0x80 { return [tag, UInt8(count)] + content }
        if count <= 0xFF { return [tag, 0x81, UInt8(count)] + content }
        return [tag, 0x82, UInt8(count >> 8), UInt8(count & 0xFF)] + content
    }

    /// Минимальный X.509: версия, номер, алгоритм, издатель, срок, дальше — что угодно.
    private static func certificate(notBefore: (UInt8, String), notAfter: (UInt8, String), version: Bool = true,
                                    padding: Int = 0) -> Data {
        var tbs: [UInt8] = []
        if version { tbs += der(0xA0, der(0x02, [0x02])) }
        tbs += der(0x02, [0x01, 0x23])
        tbs += der(0x30, der(0x06, [0x2A, 0x86, 0x48]))
        tbs += der(0x30, der(0x31, der(0x30, der(0x0C, Array("Test".utf8)))))
        tbs += der(0x30, der(notBefore.0, Array(notBefore.1.utf8)) + der(notAfter.0, Array(notAfter.1.utf8)))
        tbs += der(0x30, der(0x0C, Array(repeating: 0x41, count: padding)))
        let body = der(0x30, tbs) + der(0x30, der(0x06, [0x2A])) + der(0x03, [0x00, 0xFF])
        return Data(der(0x30, body))
    }

    private static func utc(_ year: Int, _ month: Int, _ day: Int, _ hour: Int = 0, _ minute: Int = 0, _ second: Int = 0) -> Date? {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "UTC")!
        return calendar.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute, second: second))
    }

    func testCertificateNotAfterFromDER() {
        let utcTime = Self.certificate(notBefore: (0x17, "250101000000Z"), notAfter: (0x17, "300615123456Z"))
        XCTAssertEqual(CertificateDates.notAfter(utcTime), Self.utc(2030, 6, 15, 12, 34, 56))

        let generalized = Self.certificate(notBefore: (0x17, "250101000000Z"), notAfter: (0x18, "20510101000000Z"))
        XCTAssertEqual(CertificateDates.notAfter(generalized), Self.utc(2051, 1, 1))

        // без поля версии (v1) и с длинной формой длины (> 255 байт)
        let longForm = Self.certificate(notBefore: (0x17, "250101000000Z"), notAfter: (0x17, "300101000000Z"),
                                        version: false, padding: 400)
        XCTAssertEqual(CertificateDates.notAfter(longForm), Self.utc(2030, 1, 1))

        XCTAssertNil(CertificateDates.notAfter(Data()))
        XCTAssertNil(CertificateDates.notAfter(Data([0x30, 0x05, 0x01])), "обрезанный DER")
        XCTAssertNil(CertificateDates.notAfter(Data("not a certificate".utf8)))
        XCTAssertNil(CertificateDates.notAfter(Self.certificate(notBefore: (0x17, "250101000000Z"), notAfter: (0x17, "301301000000Z"))),
                     "месяц 13")
    }

    func testCertificateTimeFormats() {
        XCTAssertEqual(CertificateDates.time(tag: 0x17, text: "491231235959Z"), Self.utc(2049, 12, 31, 23, 59, 59))
        XCTAssertEqual(CertificateDates.time(tag: 0x17, text: "500101000000Z"), Self.utc(1950, 1, 1), "YY ≥ 50 — 19YY")
        XCTAssertEqual(CertificateDates.time(tag: 0x18, text: "99991231235959Z"), Self.utc(9999, 12, 31, 23, 59, 59))
        XCTAssertNil(CertificateDates.time(tag: 0x17, text: "300101000000"), "без Z")
        XCTAssertNil(CertificateDates.time(tag: 0x17, text: "300101000000+0300"), "только UTC")
        XCTAssertNil(CertificateDates.time(tag: 0x18, text: "300101000000Z"), "GeneralizedTime — 4 цифры года")
        XCTAssertNil(CertificateDates.time(tag: 0x17, text: "3001010000a0Z"))
        XCTAssertNil(CertificateDates.time(tag: 0x04, text: "300101000000Z"), "не время")
    }

    // MARK: - подготовка под bundle id из профиля

    private func writePlist(_ dict: [String: Any], to url: URL) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try PropertyListSerialization.data(fromPropertyList: dict, format: .xml, options: 0).write(to: url)
    }

    private func identifier(_ url: URL) throws -> String? {
        let object = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil)
        return (object as? [String: Any])?["CFBundleIdentifier"] as? String
    }

    func testPrepareUsesTargetBundleIdAndRebasesPlugIns() throws {
        let app = temp.appendingPathComponent("Payload/Sonar.app", isDirectory: true)
        try writePlist([
            "CFBundleIdentifier": "com.example.build",
            "BGTaskSchedulerPermittedIdentifiers": ["com.example.build.refresh"],
        ], to: app.appendingPathComponent("Info.plist"))
        try writePlist(["CFBundleIdentifier": "com.example.build.Widgets"],
                       to: app.appendingPathComponent("PlugIns/Widgets.appex/Info.plist"))
        let profileURL = temp.appendingPathComponent("p.mobileprovision")
        try Self.profileData(appId: "\(Self.team).com.example.target").write(to: profileURL)

        let installed = BundlePreparer.Installed(bundleId: "com.esign.sonar", plugIns: ["Widgets.appex"], hasWatch: false)
        let summary = try BundlePreparer.prepare(app: app, installed: installed, profileURL: profileURL,
                                                 targetBundleId: "com.example.target")
        XCTAssertEqual(summary.previousBundleId, "com.example.build")
        XCTAssertEqual(try identifier(app.appendingPathComponent("Info.plist")), "com.example.target", "id из профиля, не установленный")
        XCTAssertEqual(try identifier(app.appendingPathComponent("PlugIns/Widgets.appex/Info.plist")), "com.example.target.Widgets")
        let info = try PropertyListSerialization.propertyList(from: Data(contentsOf: app.appendingPathComponent("Info.plist")),
                                                              format: nil) as? [String: Any]
        XCTAssertEqual(info?["BGTaskSchedulerPermittedIdentifiers"] as? [String], ["com.example.target.refresh"])
    }

    func testPrepareWithoutTargetFallsBackToInstalledId() throws {
        let app = temp.appendingPathComponent("Payload/Sonar.app", isDirectory: true)
        try writePlist(["CFBundleIdentifier": "com.example.build"], to: app.appendingPathComponent("Info.plist"))
        let installed = BundlePreparer.Installed(bundleId: "com.esign.sonar", plugIns: [], hasWatch: false)
        try BundlePreparer.prepare(app: app, installed: installed, profileURL: nil)
        XCTAssertEqual(try identifier(app.appendingPathComponent("Info.plist")), "com.esign.sonar")

        let unknown = BundlePreparer.Installed(bundleId: "", plugIns: [], hasWatch: false)
        XCTAssertThrowsError(try BundlePreparer.prepare(app: app, installed: unknown, profileURL: nil, targetBundleId: ""))
    }
}
