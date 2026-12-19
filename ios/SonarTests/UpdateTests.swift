import XCTest
@testable import Sonar

/// Ответ сервера обновлений (формат прежнего `ios-update.json`) и `changelog.json` — без сети, на фикстурах.
final class UpdateManifestTests: XCTestCase {
    private func json(_ text: String) -> Data { Data(text.utf8) }

    func testReviewedOptInIsPerAccountAndOnlyAtOfficialOrigin() {
        let official = URL(string: "https://try-sonar.ru/api")!
        XCTAssertEqual(UpdateFeed.reviewedScope(base: official, account: "A", hasSession: true), "A")
        XCTAssertNil(UpdateFeed.reviewedScope(base: official, account: "A", hasSession: false))
        for url in ["https://test.example/api", "https://try-sonar.ru:8443/api", "http://try-sonar.ru/api",
                    "https://try-sonar.ru/other", "https://user@try-sonar.ru/api"] {
            XCTAssertNil(UpdateFeed.reviewedScope(base: URL(string: url), account: "A", hasSession: true))
        }
        XCTAssertEqual(UpdateFeed.optedInAccount("A", current: "A"), "A")
        XCTAssertNil(UpdateFeed.optedInAccount("A", current: "B"))
        XCTAssertNil(UpdateFeed.optedInAccount(nil, current: "A"))
        XCTAssertNil(UpdateFeed.optedInAccount("A", current: nil))
    }

    func testReviewedAndPrivateBetaUseDifferentFeedsAndCapabilityFailsClosed() {
        XCTAssertFalse(UpdateFeed.acceptsSourceMode(channel: "beta", reviewed: true, pinned: true))
        XCTAssertTrue(UpdateFeed.acceptsSourceMode(channel: "beta", reviewed: true, pinned: false))
        XCTAssertTrue(UpdateFeed.acceptsSourceMode(channel: "beta", reviewed: false, pinned: true))
        XCTAssertFalse(UpdateFeed.acceptsSourceMode(channel: "dev", reviewed: false, pinned: false))
        XCTAssertEqual(UpdateFeed.capabilitiesURL.path, "/api/updates/capabilities")
        XCTAssertEqual(UpdateFeed.signedURL(channel: "beta", lang: "ru", installed: 43, reviewed: true).path,
                       "/api/updates/reviewed/ios/beta.json")
        XCTAssertEqual(UpdateFeed.signedURL(channel: "beta", lang: "ru", installed: 43).path,
                       "/api/updates/signed/ios/beta.json")
        XCTAssertEqual(UpdateFeed.capability(json(#"{"reviewed_beta":true}"#), status: 200), .allowed)
        XCTAssertEqual(UpdateFeed.capability(json(#"{"reviewed_beta":false}"#), status: 200), .denied)
        XCTAssertEqual(UpdateFeed.capability(json(#"{"reviewed_beta":"true"}"#), status: 200), .serverDown)
        XCTAssertEqual(UpdateFeed.capability(json(#"{"reviewed_beta":true}"#), status: 503), .serverDown)
        XCTAssertEqual(UpdateFeed.capability(Data(), status: 403), .denied)
    }

    @MainActor func testLateCapabilityCannotAuthorizeNewSession() async {
        let yes = json(#"{"reviewed_beta":true}"#)
        var scope = "A"
        var calls = 0
        let late = await UpdateFeed.loadReviewedCapability(isCurrent: { scope == "A" }) {
            calls += 1
            scope = "B"  // вышли/переключили аккаунт во время HTTP-запроса
            return (yes, 200)
        }
        XCTAssertEqual(late, .serverDown)
        let stale = await UpdateFeed.loadReviewedCapability(isCurrent: { scope == "A" }) {
            calls += 1
            return (yes, 200)
        }
        XCTAssertEqual(stale, .serverDown)
        XCTAssertEqual(calls, 1)
    }

    func testManifestDefaultsToReleaseLinks() throws {
        let manifest = try XCTUnwrap(UpdateManifest.parse(json(#"{"enabled": true, "build": 123, "version": "0.1.0"}"#)))
        XCTAssertTrue(manifest.enabled)
        XCTAssertEqual(manifest.build, 123)
        XCTAssertEqual(manifest.version, "0.1.0")
        XCTAssertEqual(manifest.downloadURL?.absoluteString, "https://github.com/folzy1092/Sonar/releases/download/ios-build-123/Sonar.ipa")
        XCTAssertEqual(manifest.pageURL.absoluteString, "https://github.com/folzy1092/Sonar/releases/tag/ios-build-123")
    }

    func testServerFeedURLMapsChannel() {
        XCTAssertEqual(UpdateFeed.serverURL(channel: "release", lang: "en").absoluteString,
                       "https://try-sonar.ru/api/updates/ios/release.json?lang=en")
        XCTAssertEqual(UpdateFeed.serverURL(channel: "beta", lang: "ru").absoluteString,
                       "https://try-sonar.ru/api/updates/ios/beta.json?lang=ru")
        XCTAssertEqual(UpdateFeed.serverURL(channel: "dev", lang: "ru").absoluteString,
                       "https://try-sonar.ru/api/updates/ios/dev.json?lang=ru")
        XCTAssertEqual(UpdateFeed.serverURL(channel: "stable", lang: "uk").lastPathComponent, "release.json")
        XCTAssertEqual(UpdateFeed.serverURL(channel: "", lang: "uk").lastPathComponent, "release.json")
    }

    /// Права с сервера (`build_channels`): три вида как пришли; пусто, нет поля и мусор — только релиз.
    func testAllowedChannelsFollowServerRights() {
        XCTAssertEqual(UpdateFeed.allowedChannels(["dev", "beta", "release"]), ["dev", "beta", "release"])
        XCTAssertEqual(UpdateFeed.allowedChannels(["beta", "release"]), ["beta", "release"])
        XCTAssertEqual(UpdateFeed.allowedChannels(["release"]), ["release"])
        XCTAssertEqual(UpdateFeed.allowedChannels(nil), ["release"])
        XCTAssertEqual(UpdateFeed.allowedChannels([]), ["release"])
        XCTAssertEqual(UpdateFeed.allowedChannels(["nightly", "DEV"]), ["release"])
    }

    func testAllowedChannelsNormalizesOrderAndDuplicates() {
        XCTAssertEqual(UpdateFeed.allowedChannels(["release", "dev", "dev", "beta"]), ["dev", "beta", "release"])
        XCTAssertEqual(UpdateFeed.allowedChannels(["nightly", "beta"]), ["beta"])
    }

    /// Выбранный канал, но не выше прав: dev без прав на dev — beta, без прав на бету — релиз.
    func testChannelIsClampedToRights() {
        let all = ["dev", "beta", "release"]
        XCTAssertEqual(UpdateFeed.channel(setting: "dev", allowed: all), "dev")
        XCTAssertEqual(UpdateFeed.channel(setting: "beta", allowed: all), "beta")
        XCTAssertEqual(UpdateFeed.channel(setting: "stable", allowed: all), "release")
        XCTAssertEqual(UpdateFeed.channel(setting: "dev", allowed: ["beta", "release"]), "beta")
        XCTAssertEqual(UpdateFeed.channel(setting: "stable", allowed: ["beta", "release"]), "release")
        XCTAssertEqual(UpdateFeed.channel(setting: "beta", allowed: ["release"]), "release")
        XCTAssertEqual(UpdateFeed.channel(setting: "dev", allowed: ["release"]), "release")
        XCTAssertEqual(UpdateFeed.channel(setting: "beta", allowed: UpdateFeed.allowedChannels(nil)), "release")
    }

    func testUnknownSettingMeansRelease() {
        let all = ["dev", "beta", "release"]
        for setting in ["", "nightly", "DEV", "release"] {
            XCTAssertEqual(UpdateFeed.channel(setting: setting, allowed: all), "release", setting)
        }
    }

    func testPickerOnlyWhenThereIsAChoice() {
        XCTAssertTrue(UpdateFeed.showsPicker(allowed: ["dev", "beta", "release"]))
        XCTAssertTrue(UpdateFeed.showsPicker(allowed: ["beta", "release"]))
        XCTAssertFalse(UpdateFeed.showsPicker(allowed: ["release"]))
        XCTAssertFalse(UpdateFeed.showsPicker(allowed: []))
    }

    func testSettingValueForChannel() {
        XCTAssertEqual(UpdateFeed.setting(forChannel: "release"), "stable")
        XCTAssertEqual(UpdateFeed.setting(forChannel: "beta"), "beta")
        XCTAssertEqual(UpdateFeed.setting(forChannel: "dev"), "dev")
    }

    /// `build_channels` в ответе сервера: есть — читаем, нет поля или мусор — nil, вход не ломается.
    func testAccountUserDecodesBuildChannels() throws {
        func decode(_ extra: String) throws -> AccountUser {
            try JSONDecoder().decode(AccountUser.self, from: json(#"{"id": "u_1", "login": "folzy"\#(extra)}"#))
        }
        XCTAssertEqual(try decode(#", "build_channels": ["dev", "beta", "release"]"#).buildChannels, ["dev", "beta", "release"])
        XCTAssertEqual(try decode(#", "build_channels": ["release"]"#).buildChannels, ["release"])
        XCTAssertNil(try decode("").buildChannels)
        XCTAssertNil(try decode(#", "build_channels": "dev""#).buildChannels)
        XCTAssertNil(try decode(#", "build_channels": [1, {"a": 2}]"#).buildChannels)
        XCTAssertEqual(try decode(#", "build_channels": "dev""#).login, "folzy", "мусор не ломает вход")
    }

    /// Ответ сервера (api/updates.py) разбирается тем же парсером, ссылки — на сайт.
    func testServerFeedBodyParses() throws {
        let body = #"{"enabled": true, "build": 760, "version": "0.2.1", "minimum_build": 0, "title": "Sonar 0.2.1", "notes": "Новое", "ipa_url": "https://try-sonar.ru/downloads/release/ios-build-760/Sonar.ipa", "url": "https://try-sonar.ru/downloads/release/ios-build-760/Sonar.ipa"}"#
        let manifest = try XCTUnwrap(UpdateManifest.parse(json(body)))
        XCTAssertEqual(manifest.build, 760)
        XCTAssertEqual(manifest.downloadURL?.host, "try-sonar.ru")
        XCTAssertEqual(manifest.notes, "Новое")
    }

    func testManifestTakesOnlyHTTPSLinks() throws {
        let manifest = try XCTUnwrap(UpdateManifest.parse(json(#"""
        {"build": 5, "ipa_url": "http://evil/Sonar.ipa", "url": "https://example.com/page", "title": "  ", "notes": " Привет "}
        """#)))
        XCTAssertEqual(manifest.downloadURL, UpdateFeed.ipaURL(build: 5))
        XCTAssertEqual(manifest.pageURL.absoluteString, "https://example.com/page")
        XCTAssertNil(manifest.title)
        XCTAssertEqual(manifest.notes, "Привет")
    }

    func testDisabledManifestWithoutBuildAnnouncesNothing() throws {
        let manifest = try XCTUnwrap(UpdateManifest.parse(json(#"{"enabled": false, "build": 0}"#)))
        XCTAssertFalse(manifest.enabled)
        XCTAssertEqual(UpdateStatus.from(manifest: manifest, installedBuild: 10), .upToDate(nil))
        XCTAssertNil(UpdateManifest.parse(json(#"{"enabled": true, "build": 0}"#)))
        XCTAssertNil(UpdateManifest.parse(json("не json")))
    }

    func testStatusComparesReleaseDates() throws {
        let manifest = try XCTUnwrap(UpdateManifest.parse(json(#"{"build": 20, "minimum_build": 15, "published_at": 200, "installed_at": 100}"#)))
        guard case .available = UpdateStatus.from(manifest: manifest, installedBuild: 30) else { return XCTFail() }
        var old = manifest
        old.publishedAt = 50
        guard case .upToDate = UpdateStatus.from(manifest: old, installedBuild: 10) else { return XCTFail() }
        old.pinned = true
        guard case .available = UpdateStatus.from(manifest: old, installedBuild: 30) else { return XCTFail() }
        guard case .upToDate = UpdateStatus.from(manifest: old, installedBuild: 20) else { return XCTFail() }
        guard case let .available(release) = UpdateStatus.from(manifest: manifest, installedBuild: 12) else {
            return XCTFail("сборка 20 новее 12")
        }
        XCTAssertTrue(release.isRequired, "12 ниже minimum_build 15")
        guard case let .available(soft) = UpdateStatus.from(manifest: manifest, installedBuild: 16) else {
            return XCTFail("сборка 20 новее 16")
        }
        XCTAssertFalse(soft.isRequired)
        guard case .upToDate = UpdateStatus.from(manifest: manifest, installedBuild: 20) else {
            return XCTFail("та же сборка — актуально")
        }
        guard case .available = UpdateStatus.from(manifest: manifest, installedBuild: nil) else {
            return XCTFail("неизвестная сборка — предлагаем")
        }
    }

    func testChangelogKeepsOnlyIPhoneBuilds() {
        let entries = ChangelogEntry.parse(json(#"""
        [
          {"version": "0.1.1", "date": "2026-11-16", "platform": "windows", "changes": ["ПК"]},
          {"version": "0.1.0", "build": 30, "date": "2026-11-18", "platform": "ios", "title": "Первая",
           "new": [{"text": "Автообновление"}, "Плеер"], "fixed": ["Тексты"]},
          {"version": "0.1.0", "build": 31, "date": "2026-11-19", "changes": ["Общее для всех"]},
          {"version": "0.0.9", "platform": "ios", "changes": ["без сборки"]},
          {"build": 29, "platform": "ios", "changes": []}
        ]
        """#))
        XCTAssertEqual(entries.map(\.build), [31, 30])
        XCTAssertEqual(entries[1].newItems, ["Автообновление", "Плеер"])
        XCTAssertEqual(entries[1].fixedItems, ["Тексты"])
        XCTAssertEqual(entries[1].lines.map(\.label), ["НОВОЕ", "НОВОЕ", "ИСПРАВЛЕНО"])
        XCTAssertEqual(entries[0].items, ["Общее для всех"])
    }

    func testChangelogUnderstandsShadowFormat() {
        let entries = ChangelogEntry.parse(json(#"{"entries": [{"build": 7, "date": "2026-10-06", "items": ["Раз"]}]}"#))
        XCTAssertEqual(entries.first?.build, 7)
        XCTAssertEqual(entries.first?.items, ["Раз"])
    }

    func testChangesBetweenInstalledAndAnnounced() {
        let entries = (1...40).map { ChangelogEntry(build: $0, date: "", items: ["\($0)"]) }
        XCTAssertEqual(ChangelogEntry.changes(installedBuild: 10, announcedBuild: 13, entries: entries).map(\.build), [13, 12, 11])
        XCTAssertEqual(ChangelogEntry.changes(installedBuild: nil, announcedBuild: 13, entries: entries).map(\.build), [13])
        XCTAssertEqual(ChangelogEntry.changes(installedBuild: 0, announcedBuild: 40, entries: entries).count, 20, "не больше 20")
    }

    func testCountsText() {
        var release = UpdateRelease(build: 3, version: nil, title: nil, pageURL: UpdateFeed.releasesPageURL, notes: "")
        release.changelog = [
            ChangelogEntry(build: 3, date: "", items: [], newItems: ["а", "б"], fixedItems: ["в"]),
            ChangelogEntry(build: 2, date: "", items: ["г"]),
        ]
        XCTAssertEqual(UpdateCounts(release).text, "2 новые функции · 1 исправление · 1 изменение · 2 выпуска")
        release.changelog = []
        XCTAssertEqual(UpdateCounts(release).text, "1 выпуск")
        // «Удалено» отдельного счётчика не имеет — идёт в «изменения»
        release.changelog = [ChangelogEntry(build: 4, date: "", items: ["а"], removedItems: ["б", "в"])]
        XCTAssertEqual(UpdateCounts(release).text, "3 изменения · 1 выпуск")
    }

    func testRussianPlural() {
        XCTAssertEqual([1, 2, 5, 11, 12, 21, 22, 25, 111].map { ruPlural($0, "трек", "трека", "треков") },
                       ["трек", "трека", "треков", "треков", "треков", "трек", "трека", "треков", "треков"])
    }

    func testDateText() {
        XCTAssertEqual(ChangelogEntry.dateText("2026-11-18"), "18 ноября 2026")
        XCTAssertEqual(ChangelogEntry.dateText("вчера"), "вчера")
    }
}

/// Профиль, подготовка бандла, ссылки и диагностика установки.
final class SelfUpdateCoreTests: XCTestCase {
    private var temp: URL!

    override func setUpWithError() throws {
        temp = FileManager.default.temporaryDirectory.appendingPathComponent("sonar-tests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: temp)
    }

    static func profileData(appId: String = "ABCDE12345.com.folzy.*", expires: Date = Date(timeIntervalSinceNow: 86400), certificates: [Data] = [Data([1, 2, 3])]) throws -> Data {
        let plist: [String: Any] = [
            "Name": "Sonar Dev",
            "TeamName": "Folzy Team",
            "TeamIdentifier": ["ABCDE12345"],
            "ExpirationDate": expires,
            "ProvisionedDevices": ["dev1", "dev2"],
            "DeveloperCertificates": certificates,
            "Entitlements": ["application-identifier": appId, "aps-environment": "production"],
        ]
        let xml = try PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0)
        // как настоящий профиль: plist внутри двоичной обёртки CMS
        return Data([0x30, 0x82, 0x01, 0x00, 0x06, 0x09]) + xml + Data([0xA0, 0x82, 0x00])
    }

    func testProfileParse() throws {
        let profile = try XCTUnwrap(ProvisioningProfile.parse(Self.profileData()))
        XCTAssertEqual(profile.teamId, "ABCDE12345")
        XCTAssertEqual(profile.teamName, "Folzy Team")
        XCTAssertEqual(profile.bundleIdPattern, "com.folzy.*")
        XCTAssertTrue(profile.isWildcard)
        XCTAssertEqual(profile.deviceCount, 2)
        XCTAssertEqual(profile.apsEnvironment, "production")
        XCTAssertEqual(profile.developerCertificates, [Data([1, 2, 3])])
        XCTAssertFalse(profile.isExpired())
        XCTAssertTrue(profile.allows(bundleId: "com.folzy.sonar"))
        XCTAssertFalse(profile.allows(bundleId: "ph.telegra.Telegraph"))

        let exact = try XCTUnwrap(ProvisioningProfile.parse(Self.profileData(appId: "ABCDE12345.com.folzy.sonar", expires: Date(timeIntervalSinceNow: -60))))
        XCTAssertFalse(exact.isWildcard)
        XCTAssertTrue(exact.isExpired())
        XCTAssertTrue(exact.allows(bundleId: "com.folzy.sonar"))
        XCTAssertFalse(exact.allows(bundleId: "com.folzy.sonar2"))

        XCTAssertNil(ProvisioningProfile.parse(Data("нет plist".utf8)))
    }

    func testRebase() {
        XCTAssertEqual(BundlePreparer.rebase("com.folzy.sonar", from: "com.folzy.sonar", to: "x.y"), "x.y")
        XCTAssertEqual(BundlePreparer.rebase("com.folzy.sonar.Widgets", from: "com.folzy.sonar", to: "x.y"), "x.y.Widgets")
        XCTAssertEqual(BundlePreparer.rebase("com.folzy.sonarx", from: "com.folzy.sonar", to: "x.y"), "com.folzy.sonarx")
        XCTAssertEqual(BundlePreparer.rebase("other.id", from: "com.folzy.sonar", to: "x.y"), "other.id")
    }

    private func writePlist(_ dict: [String: Any], to url: URL, format: PropertyListSerialization.PropertyListFormat = .xml) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try PropertyListSerialization.data(fromPropertyList: dict, format: format, options: 0).write(to: url)
    }

    private func readPlist(_ url: URL) throws -> ([String: Any], PropertyListSerialization.PropertyListFormat) {
        var format = PropertyListSerialization.PropertyListFormat.xml
        let object = try PropertyListSerialization.propertyList(from: Data(contentsOf: url), options: [], format: &format)
        return (try XCTUnwrap(object as? [String: Any]), format)
    }

    func testPrepareMakesBuildLookLikeInstalledCopy() throws {
        let app = temp.appendingPathComponent("Payload/Sonar.app", isDirectory: true)
        try writePlist([
            "CFBundleIdentifier": "com.folzy.sonar",
            "CFBundleVersion": "42",
            "BGTaskSchedulerPermittedIdentifiers": ["com.folzy.sonar.refresh", "other.task"],
        ], to: app.appendingPathComponent("Info.plist"), format: .binary)
        try writePlist(["CFBundleIdentifier": "com.folzy.sonar.Widgets"], to: app.appendingPathComponent("PlugIns/Widgets.appex/Info.plist"))
        try writePlist(["CFBundleIdentifier": "com.folzy.sonar.Share"], to: app.appendingPathComponent("PlugIns/Share.appex/Info.plist"))
        try Data("old".utf8).write(to: app.appendingPathComponent("PlugIns/Widgets.appex/embedded.mobileprovision"))
        try FileManager.default.createDirectory(at: app.appendingPathComponent("Watch/App.app"), withIntermediateDirectories: true)
        let profile = temp.appendingPathComponent("signing.mobileprovision")
        try Self.profileData().write(to: profile)

        XCTAssertEqual(BundlePreparer.findApp(inPayloadParent: temp)?.lastPathComponent, "Sonar.app")
        let installed = BundlePreparer.Installed(bundleId: "com.esign.sonar", plugIns: ["Widgets.appex"], hasWatch: false)
        let summary = try BundlePreparer.prepare(app: app, installed: installed, profileURL: profile)

        XCTAssertEqual(summary.previousBundleId, "com.folzy.sonar")
        XCTAssertEqual(summary.removedPlugIns, ["Share.appex"])
        XCTAssertEqual(summary.keptPlugIns, ["Widgets.appex"])
        XCTAssertTrue(summary.removedWatch)

        let (info, format) = try readPlist(app.appendingPathComponent("Info.plist"))
        XCTAssertEqual(format, .binary, "формат Info.plist сохраняется")
        XCTAssertEqual(info["CFBundleIdentifier"] as? String, "com.esign.sonar")
        XCTAssertEqual(info["BGTaskSchedulerPermittedIdentifiers"] as? [String], ["com.esign.sonar.refresh", "other.task"])
        XCTAssertEqual(info["CFBundleVersion"] as? String, "42")
        let (widget, _) = try readPlist(app.appendingPathComponent("PlugIns/Widgets.appex/Info.plist"))
        XCTAssertEqual(widget["CFBundleIdentifier"] as? String, "com.esign.sonar.Widgets")
        XCTAssertEqual(try Data(contentsOf: app.appendingPathComponent("PlugIns/Widgets.appex/embedded.mobileprovision")), try Data(contentsOf: profile))
        XCTAssertFalse(FileManager.default.fileExists(atPath: app.appendingPathComponent("PlugIns/Share.appex").path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: app.appendingPathComponent("Watch").path))
    }

    func testPrepareRemovesEmptyPlugInsAndNeedsInstalledId() throws {
        let app = temp.appendingPathComponent("Payload/Sonar.app", isDirectory: true)
        try writePlist(["CFBundleIdentifier": "com.folzy.sonar"], to: app.appendingPathComponent("Info.plist"))
        try writePlist(["CFBundleIdentifier": "com.folzy.sonar.Widgets"], to: app.appendingPathComponent("PlugIns/Widgets.appex/Info.plist"))
        XCTAssertThrowsError(try BundlePreparer.prepare(app: app, installed: .init(bundleId: "", plugIns: [], hasWatch: false), profileURL: nil))
        try BundlePreparer.prepare(app: app, installed: .init(bundleId: "com.folzy.sonar", plugIns: [], hasWatch: false), profileURL: nil)
        XCTAssertFalse(FileManager.default.fileExists(atPath: app.appendingPathComponent("PlugIns").path))
        XCTAssertThrowsError(try BundlePreparer.prepare(app: temp, installed: .init(bundleId: "x", plugIns: [], hasWatch: false), profileURL: nil)) { error in
            XCTAssertEqual(error as? BundlePreparer.PrepareError, .badInfoPlist)
        }
    }

    func testInstallLinks() throws {
        XCTAssertEqual(InstallLinks.encode("a b/ё&=~"), "a%20b%2F%D1%91%26%3D~")
        XCTAssertEqual(InstallLinks.plainTitle("Sonar 0.1.0 — «бета»"), "Sonar 0.1.0")
        XCTAssertEqual(InstallLinks.plainTitle("«»"), "Sonar")
        let payload = InstallLinks.payloadURL(port: 8123)
        XCTAssertEqual(payload.absoluteString, "http://127.0.0.1:8123/sonar.ipa")
        XCTAssertEqual(InstallLinks.pageURL(port: 8123).absoluteString, "http://127.0.0.1:8123/install")
        let query = "bundleid=com.folzy.sonar&name=Sonar%200.1.0&version=42&fetchurl=http%3A%2F%2F127.0.0.1%3A8123%2Fsonar.ipa"
        let manifest = try XCTUnwrap(InstallLinks.serverManifestURL(bundleId: "com.folzy.sonar", bundleVersion: "42", title: "Sonar 0.1.0", payload: payload))
        XCTAssertEqual(manifest.absoluteString, "https://try-sonar.ru/api/updates/manifest.plist?" + query)
        XCTAssertEqual(InstallLinks.externalManifestURL(bundleId: "com.folzy.sonar", bundleVersion: "42", title: "Sonar 0.1.0", payload: payload)?.absoluteString,
                       "https://api.palera.in/genPlist?" + query)
        XCTAssertNil(InstallLinks.serverManifestURL(bundleId: "com.folzy.<x>", bundleVersion: "42", title: "", payload: payload))
        XCTAssertNil(InstallLinks.externalManifestURL(bundleId: "com.folzy.sonar", bundleVersion: "", title: "", payload: payload))
        let itms = try XCTUnwrap(InstallLinks.itmsURL(manifest: manifest))
        XCTAssertTrue(itms.absoluteString.hasPrefix("itms-services://?action=download-manifest&url=https%3A%2F%2Ftry-sonar.ru%2Fapi%2Fupdates%2Fmanifest.plist%3Fbundleid%3D"))
        let page = InstallLinks.installPage(itms: itms)
        XCTAssertTrue(page.contains("href=\"itms-services://?action=download-manifest&amp;url="))
        XCTAssertTrue(page.contains("window.location=\"itms-services://?action=download-manifest&url="))
    }

    /// Свой сервер не ответил — сначала palera, потом репо; на непостоянном порту репо нет.
    func testReserveManifestsOrder() {
        let fixed = InstallLinks.reserveManifests(bundleId: "com.folzy.sonar", bundleVersion: "981", title: "Sonar", port: 47231)
        XCTAssertEqual(fixed.map(\.kind), [.external, .repo])
        XCTAssertTrue(fixed[0].manifest.absoluteString.hasPrefix(InstallLinks.externalManifestBase + "?"))
        XCTAssertEqual(fixed[1].manifest, InstallLinks.fallbackManifestURL(bundleId: "com.folzy.sonar", port: 47231))
        XCTAssertLessThan(fixed[0].timeout, fixed[1].timeout)
        let random = InstallLinks.reserveManifests(bundleId: "com.folzy.sonar", bundleVersion: "981", title: "Sonar", port: 50000)
        XCTAssertEqual(random.map(\.kind), [.external])
        // `_` сервер не примет (BUNDLE_RE) — и palera тоже не спрашиваем: ссылки нет вовсе
        XCTAssertNil(InstallLinks.serverManifestURL(bundleId: "com.folzy_sonar", bundleVersion: "981", title: "Sonar",
                                                    payload: InstallLinks.payloadURL(port: 47231)))
    }

    /// Запасной манифест из репо — только для постоянных портов и нашего bundle id.
    func testFallbackManifest() {
        XCTAssertEqual(InstallLinks.fallbackManifestURL(bundleId: "com.folzy.sonar", port: 47231)?.absoluteString,
                       "https://raw.githubusercontent.com/folzy1092/Sonar/main/updates/ios-install/47231.plist")
        XCTAssertNil(InstallLinks.fallbackManifestURL(bundleId: "com.folzy.sonar", port: 50000))
        XCTAssertNil(InstallLinks.fallbackManifestURL(bundleId: "com.other.sonar", port: 47231))
        var diagnostics = InstallDiagnostics()
        diagnostics.server.isReady = true
        diagnostics.serverManifest = .failed("HTTP 502")
        diagnostics.externalManifest = .failed("HTTP 521")
        XCTAssertTrue(diagnostics.cause.hasPrefix("Не удалось получить манифест установки (HTTP 502)"))
        diagnostics.fallbackManifest = .ok
        XCTAssertFalse(diagnostics.cause.hasPrefix("Не удалось получить манифест"))
        XCTAssertTrue(diagnostics.line.contains("манифест ✗ HTTP 502 · palera ✗ HTTP 521 · репо ✓"))
    }

    /// Лист «выйди на рабочий стол» — только когда iOS уже забирает IPA, не поверх окна «Открыть в iTunes?».
    func testHomeHintOnlyAfterInstallStarted() {
        XCTAssertNil(HomeScreenHint.text(for: .startingServer))
        XCTAssertNil(HomeScreenHint.text(for: .waitingForConfirmation(hint: false)))
        XCTAssertNil(HomeScreenHint.text(for: .waitingForConfirmation(hint: true)))
        XCTAssertNotNil(HomeScreenHint.text(for: .sending(sent: 1, total: 2)))
        XCTAssertNotNil(HomeScreenHint.text(for: .installing))
    }

    func testManifestProblem() {
        let payload = InstallLinks.payloadURL(port: 1)
        XCTAssertEqual(InstallLinks.manifestProblem(data: nil, statusCode: nil, error: URLError(.timedOut), payload: payload), "нет ответа")
        XCTAssertEqual(InstallLinks.manifestProblem(data: nil, statusCode: nil, error: URLError(.cannotFindHost), payload: payload), "DNS")
        XCTAssertEqual(InstallLinks.manifestProblem(data: nil, statusCode: nil, error: URLError(.serverCertificateUntrusted), payload: payload), "TLS")
        XCTAssertEqual(InstallLinks.manifestProblem(data: nil, statusCode: 503, error: nil, payload: payload), "HTTP 503")
        XCTAssertEqual(InstallLinks.manifestProblem(data: Data("<html>".utf8), statusCode: 200, error: nil, payload: payload), "неверный ответ")
        let good = Data("<plist><string>software-package</string><string>\(payload.absoluteString)</string></plist>".utf8)
        XCTAssertNil(InstallLinks.manifestProblem(data: good, statusCode: 200, error: nil, payload: payload))
    }

    func testRange() {
        XCTAssertNil(HTTPRange.parse(nil, size: 100))
        XCTAssertEqual(HTTPRange.parse("bytes=0-9", size: 100), 0 ... 9)
        XCTAssertEqual(HTTPRange.parse("bytes=90-", size: 100), 90 ... 99)
        XCTAssertEqual(HTTPRange.parse("bytes=-10", size: 100), 90 ... 99)
        XCTAssertEqual(HTTPRange.parse("bytes=-500", size: 100), 0 ... 99)
        XCTAssertEqual(HTTPRange.parse("bytes=50-500", size: 100), 50 ... 99)
        XCTAssertNil(HTTPRange.parse("bytes=100-", size: 100))
        XCTAssertNil(HTTPRange.parse("bytes=9-3", size: 100))
        XCTAssertNil(HTTPRange.parse("items=0-1", size: 100))
    }

    func testDiagnosticsCauses() {
        var diagnostics = InstallDiagnostics()
        XCTAssertTrue(diagnostics.cause.hasPrefix("Локальный сервер не работает (запуск)."))
        XCTAssertTrue(diagnostics.cause.hasSuffix("Или «Поделиться подписанной IPA» и установить её через ESign."))
        diagnostics.server.isReady = true
        diagnostics.server.listener = "работает"
        XCTAssertTrue(diagnostics.cause.hasPrefix("Safari не открыл страницу установки"))
        diagnostics.serverManifest = .failed("DNS")
        XCTAssertTrue(diagnostics.cause.hasPrefix("Не удалось получить манифест установки (DNS)"))
        diagnostics.opener = .openURL
        diagnostics.openResult = false
        XCTAssertTrue(diagnostics.cause.hasPrefix("iOS отказалась открыть ссылку itms-services."))
        diagnostics.server.payloadRequested = true
        XCTAssertTrue(diagnostics.cause.hasPrefix("iOS начала загрузку, но не закончила."))

        var seen = InstallDiagnostics()
        seen.server.isReady = true
        seen.serverManifest = .ok
        seen.promptSeen = true
        XCTAssertTrue(seen.cause.hasPrefix("Окно установки было"))
        seen.promptSeen = false
        seen.server.pageRequested = true
        XCTAssertTrue(seen.cause.hasPrefix("Ссылка установки открыта, но iOS не показала окно."))
        XCTAssertEqual(seen.line, "HTTP 127.0.0.1 · манифест ✓ · Safari ✓ · сервер запуск · подкл. 0 · ipa —")
    }
}

/// Всплывашка «Доступно обновление»: правила один в один с Android `UpdatePopupRules`.
final class UpdatePopupRulesTests: XCTestCase {
    private func release(build: Int, required: Bool) -> UpdateRelease {
        UpdateRelease(build: build, version: nil, title: nil, pageURL: UpdateFeed.pageURL(build: build), notes: "", isRequired: required)
    }

    func testOptionalReleaseCanBePostponedAndIsRemembered() {
        let optional = release(build: 20, required: false)
        XCTAssertTrue(UpdatePopupRules.canPostpone(optional))
        XCTAssertTrue(UpdatePopupRules.remembersOnDismiss(optional))
    }

    func testRequiredReleaseHasNoPostponeAndIsNotRemembered() {
        let required = release(build: 20, required: true)
        XCTAssertFalse(UpdatePopupRules.canPostpone(required))
        XCTAssertFalse(UpdatePopupRules.remembersOnDismiss(required))
    }

    func testOptionalReleaseShownOncePerBuild() {
        let optional = release(build: 20, required: false)
        XCTAssertTrue(UpdatePopupRules.shouldShow(optional, dismissedBuild: 0))
        XCTAssertTrue(UpdatePopupRules.shouldShow(optional, dismissedBuild: 19))
        XCTAssertFalse(UpdatePopupRules.shouldShow(optional, dismissedBuild: 20))
    }

    func testRequiredReleaseAlwaysShown() {
        let required = release(build: 20, required: true)
        XCTAssertTrue(UpdatePopupRules.shouldShow(required, dismissedBuild: 0))
        XCTAssertTrue(UpdatePopupRules.shouldShow(required, dismissedBuild: 20))
    }
}
