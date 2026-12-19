import Foundation
import XCTest
@testable import Sonar

final class SettingsProfileTests: XCTestCase {
    private let fixture = "v1.ios.mode=focus~discovery=high~language=en~genre=rap~lyricsSize=XL~lyricsMode=lines~lyricsStyle=cinema~animations=off"

    func testCanonicalFileAndLinks() throws {
        let p = try XCTUnwrap(SettingsProfile(fixture))
        XCTAssertEqual(p.raw, fixture)
        XCTAssertEqual(p.link, "https://try-sonar.ru/settings-share/#" + fixture)
        XCTAssertEqual(SettingsProfile(appURL: try XCTUnwrap(URL(string: "sonar://settings/" + fixture))), p)
        XCTAssertEqual(SettingsProfile(file: p.fileData), p)
        XCTAssertEqual(SettingsProfile(file: Data((fixture + "\r\n").utf8)), p)
        XCTAssertEqual(SettingsProfile(file: Data(fixture.utf8)), p)
        XCTAssertEqual(p.updates["appearance.animations"], .bool(false))
    }

    func testMalformedUnknownOrMismatchedProfilesNeverProduceUpdates() {
        for raw in [
            "", "v1.ios.", "v2.ios.mode=own", "v1.android.mode=own", "v1.windows.mode=own",
            "v1.ios.mode=own~mode=focus", "v1.ios.mode=NEW", "v1.ios.mode=концентрация",
            "v1.ios.mode=own~pitchLinked=off", "v1.ios.mode=own~token=bare", "v1.ios.mode=own~__proto__=x",
            "v1.ios.mode=own~", "v1.ios.mode=own\n", "v1.ios.mode=own=focus", "v1.ios.mode= own",
            "v1.ios.mode=own~lyricsSize=",
            "v1.ios.mode=" + String(repeating: "a", count: 2048),
        ] { XCTAssertNil(SettingsProfile(raw), raw) }
        XCTAssertNil(SettingsProfile(file: Data((fixture + "\n\n").utf8)))
        XCTAssertNil(SettingsProfile(file: Data((fixture + "\r").utf8)))
        XCTAssertNil(SettingsProfile(file: Data([255, 254, 0])))
    }

    func testDeepLinkDoesNotDecodePathOrAcceptExtras() throws {
        for url in [
            "https://try-sonar.ru/settings-share/#v1.ios.mode=own",
            "sonar://track/v1.ios.mode=own",
            "sonar://settings/v1.ios.%6Dode=own",
            "sonar://settings/v1.ios.mode=own?apply=true",
            "sonar://settings/v1.ios.mode=own#apply",
            "sonar://user@settings/v1.ios.mode=own",
            "sonar://settings:80/v1.ios.mode=own",
            "sonar://settings//v1.ios.mode=own",
        ] {
            XCTAssertNil(SettingsProfile(appURL: try XCTUnwrap(URL(string: url))), url)
        }
    }

    func testReadFileRejectsOversizeAndWrongExtension() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        defer { try? FileManager.default.removeItem(at: folder) }
        let profileURL = folder.appendingPathComponent("profile.sonarprefs")
        let bytes = Data(fixture.utf8)
        try bytes.write(to: profileURL)
        XCTAssertEqual(try SettingsProfile.readLocal(from: profileURL), SettingsProfile(fixture))
        try (bytes + Data(repeating: 0, count: SettingsProfile.maxBytes)).write(to: profileURL)
        XCTAssertThrowsError(try SettingsProfile.readLocal(from: profileURL))
        let wrong = folder.appendingPathComponent("profile.txt")
        try bytes.write(to: wrong)
        XCTAssertThrowsError(try SettingsProfile.readLocal(from: wrong))
    }

    @MainActor
    func testImportUpdatesAtomicallyAndNeverExportsPrivateSettings() throws {
        let name = "settings-profile-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        store.set("server.url", .string("https://private.example.test"))
        store.set("wave.mode", .string("calm"))
        let before = SettingsProfile.snapshot(store)
        XCTAssertEqual(before.values.count, 8)
        XCTAssertFalse(before.raw.contains("private"))
        XCTAssertEqual(before.values[.mode], "calm")
        let imported = try XCTUnwrap(SettingsProfile("v1.ios.mode=focus~language=en~animations=off"))
        XCTAssertEqual(store.string("wave.mode"), "calm") // parsing only, no mutation
        var notifications: [String] = []
        store.onChange = { key in
            notifications.append(key)
            XCTAssertEqual(store.string("wave.mode"), "focus")
            XCTAssertEqual(store.string("wave.track_language"), "en")
            XCTAssertFalse(store.bool("appearance.animations"))
        }
        let revision = store.waveOptionsRevision
        store.apply(imported)
        XCTAssertEqual(store.waveOptionsRevision, revision + 1)
        XCTAssertEqual(notifications, ["appearance.animations", "wave.mode", "wave.track_language"])
        store.apply(imported)
        XCTAssertEqual(notifications.count, 3)
        let reopened = SettingsStore(storage: defaults)
        XCTAssertEqual(reopened.string("wave.mode"), "focus")
        XCTAssertEqual(reopened.string("wave.discovery"), "medium")
        XCTAssertEqual(reopened.string("server.url"), "https://private.example.test")
    }
}
