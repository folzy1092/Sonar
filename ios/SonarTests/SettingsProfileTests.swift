import Foundation
import XCTest
@testable import Sonar

final class SettingsProfileTests: XCTestCase {
    private let fixture = "v1.ios.mode=focus~discovery=high~language=en~genre=rap~lyricsSize=XL~lyricsMode=lines~lyricsStyle=cinema~animations=off"

    @MainActor
    func testV2DropsRetiredAudioSettingsAndKeepsCurrentChoices() throws {
        let old = #"["sonarprefs",2,"ios",[["audio.quality","low"],["audio.yt_quality","normal"],["audio.blend_length",16],["audio.blend_type","filter"]]]"#
        let profile = try XCTUnwrap(SettingsProfile(file: Data(old.utf8)))
        XCTAssertEqual(profile.updates, ["audio.blend_type": .string("filter")])
        XCTAssertTrue(SettingsFileV2.keys.isDisjoint(with: RetiredAudioSettings.keys))
    }

    @MainActor
    func testFullProfileV2PreviewCancelApplyRestartAndRestore() throws {
        let suite = "local-profile-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let source = SettingsStore(storage: defaults)
        source.set("player.surface_material", .string("glass"))
        source.set("player.surface_opacity", .int(65))
        source.set("appearance.mode", .string("light"))
        source.set("audio.eq", .string("-3,2,1,-1,0,1,-1,-4,-2,3,0,0"))
        source.set("audio.eq_enabled", false)
        source.set(EqualizerUserPresets.key, .string(EqualizerUserPresets.encode([
            .init(name: "Бас", gains: Array(repeating: 2, count: 12))
        ])))
        source.set("profile.name", .string("private-sentinel"))
        let data = try SettingsFileV2.export(source)
        XCTAssertFalse(String(decoding: data, as: UTF8.self).contains("private-sentinel"))
        let invalid = String(decoding: data, as: UTF8.self).replacingOccurrences(of: "Бас", with: "file:///name")
        XCTAssertNil(SettingsProfile(file: Data(invalid.utf8)))
        let file = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString).appendingPathExtension(SettingsProfile.fileExtension)
        defer { try? FileManager.default.removeItem(at: file) }
        try data.write(to: file, options: .atomic)
        let profile = try SettingsProfile.readLocal(from: file)
        XCTAssertEqual(Set(profile.updates.keys), SettingsFileV2.keys)
        source.reset()
        let target = SettingsStore(storage: defaults, owner: { "A" })
        // Отменённый просмотр не пишет ни одного ключа.
        _ = try SettingsProfile.readLocal(from: file)
        XCTAssertFalse(target.hasLocalProfile)
        var writes = 0
        target.onChange = { _ in writes += 1 }
        target.apply(profile)
        XCTAssertEqual(writes, 0)
        XCTAssertTrue(target.storedValues.isEmpty)
        let restarted = SettingsStore(storage: defaults, owner: { "A" })
        XCTAssertEqual(try SettingsFileV2.export(restarted), data)
        XCTAssertFalse(SettingsStore(storage: defaults, owner: { "B" }).hasLocalProfile)
        restarted.set("appearance.mode", .string("system"), fromSync: true)
        XCTAssertEqual(restarted.string("appearance.mode"), "light")
        restarted.set("player.surface_opacity", .int(85))
        XCTAssertEqual(restarted.double("player.surface_opacity"), 85)
        XCTAssertFalse(restarted.bool("audio.eq_enabled"))
        restarted.clearProfile()
        XCTAssertEqual(restarted.string("appearance.mode"), "system")
        XCTAssertTrue(restarted.bool("audio.eq_enabled"))
        XCTAssertFalse(SettingsStore(storage: defaults, owner: { "A" }).hasLocalProfile)
    }

    @MainActor
    func testUnifiedSurfaceLocalFileMigratesAliasesAndExportsEffectiveChoice() throws {
        let suite = "unified-surface-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults, owner: { "A" })
        settings.set(LookKey.glass, false)
        settings.set(LookKey.opacity, .int(80))
        let legacy = #"["sonarprefs",2,"ios",[["player.surface_material","glass"],["player.surface_opacity",15]]]"#
        let profile = try XCTUnwrap(SettingsProfile(file: Data(legacy.utf8)))
        // Preview receives the same canonical changes which apply will use.
        XCTAssertEqual(profile.updates[LookKey.glass], .bool(true))
        XCTAssertEqual(profile.updates[LookKey.opacity], .int(15))
        XCTAssertEqual(SettingsFileV2.previewKeys(profile.updates), [LookKey.glass, LookKey.opacity].sorted())
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).material, .matte)
        let storedBefore = settings.storedValues
        settings.apply(profile)
        XCTAssertEqual(settings.storedValues, storedBefore)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).material, .glass)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).opacity, 15)
        let reopened = SettingsStore(storage: defaults, owner: { "A" })
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).opacity, 15)
        let full = try XCTUnwrap(SettingsFileV2.decode(SettingsFileV2.export(reopened)))
        XCTAssertEqual(full[LookKey.glass], .bool(true))
        XCTAssertEqual(full[LookKey.opacity], .int(15))
        XCTAssertEqual(full[PlayerSurfaceMaterial.key], .string("glass"))
        XCTAssertEqual(full[PlayerSurfacePreferences.opacityKey], .int(15))
        reopened.clearProfile()
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).opacity, 80)
        let conflicting = #"["sonarprefs",2,"ios",[["appearance.glass",false],["appearance.opacity",20],["player.surface_material","glass"],["player.surface_opacity",90]]]"#
        reopened.apply(try XCTUnwrap(SettingsProfile(file: Data(conflicting.utf8))))
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).opacity, 20)
        PlayerSurfacePreferences.setMaterial(.glass, in: reopened)
        PlayerSurfacePreferences.setOpacity(35, in: reopened)
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).material, .glass)
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).opacity, 35)
        let afterRestart = SettingsStore(storage: defaults, owner: { "A" })
        XCTAssertEqual(PlayerSurfacePreferences.current(afterRestart).material, .glass)
        XCTAssertEqual(PlayerSurfacePreferences.current(afterRestart).opacity, 35)
        let otherAccount = SettingsStore(storage: defaults, owner: { "B" })
        XCTAssertFalse(otherAccount.hasLocalProfile)
        XCTAssertEqual(PlayerSurfacePreferences.current(otherAccount).opacity, 35)
    }

    @MainActor
    func testCachedLegacySurfaceOverridesSurviveUntilEdited() throws {
        let suite = "cached-legacy-surface-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults, owner: { "A" })
        settings.set(LookKey.glass, false)
        settings.set(LookKey.opacity, .int(80))
        let legacy: [String: SettingValue] = [PlayerSurfaceMaterial.key: .string("glass"),
            PlayerSurfacePreferences.opacityKey: .int(15), "wave.mode": .string("calm")]
        defaults.set(try JSONEncoder().encode(legacy), forKey: "sonar.local.profile.2.A")
        let reopened = SettingsStore(storage: defaults, owner: { "A" })
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).material, .glass)
        XCTAssertEqual(PlayerSurfacePreferences.current(reopened).opacity, 15)
        let other = SettingsStore(storage: defaults, owner: { "B" })
        XCTAssertEqual(PlayerSurfacePreferences.current(other).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(other).opacity, 80)
        PlayerSurfacePreferences.setMaterial(.matte, in: reopened)
        PlayerSurfacePreferences.setOpacity(40, in: reopened)
        let restarted = SettingsStore(storage: defaults, owner: { "A" })
        XCTAssertEqual(PlayerSurfacePreferences.current(restarted).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(restarted).opacity, 40)
        XCTAssertEqual(restarted.string("wave.mode"), "calm")
        XCTAssertEqual(other.string("wave.mode"), "own")
    }

    @MainActor
    func testFullProfilePreservesSavedStyleAndRejectsUnsafeOrDanglingValues() throws {
        let name = "style-profile-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let store = SettingsStore(storage: defaults)
        let axes = CustomStyleAxes(preset: StylePreset.all[1])
        let own = CustomStyle(id: "abc123", name: "Вечер", axes: axes)
        store.set(CustomStyles.key, .string(CustomStyles.encode([own])))
        CustomStyles.apply(own, store)
        let data = try SettingsFileV2.export(store)
        let text = String(decoding: data, as: UTF8.self)
        XCTAssertTrue(text.contains("Вечер"))
        XCTAssertFalse(text.contains("{"))
        let imported = try XCTUnwrap(SettingsProfile(file: data))
        store.reset()
        store.apply(imported)
        XCTAssertEqual(store.string(LookKey.style), own.styleID)
        XCTAssertEqual(CustomStyles.load(store), [own])
        XCTAssertEqual(CustomStyles.currentAxes(store), axes)
        let orphan = #"["sonarprefs",2,"ios",[["appearance.custom_styles",[]]]]"#
        XCTAssertNil(SettingsProfile(file: Data(orphan.utf8)))
        XCTAssertEqual(try SettingsFileV2.export(store), data)
        XCTAssertTrue(store.storedValues.isEmpty)
        for (old, bad) in [("Вечер", "../private"), ("custom:abc123", "custom:zzzzzz"),
                           ("Golos Text Variable", "/tmp/a.ttf"), ("anim_track", "anim_like")] {
            let changed = text.replacingOccurrences(of: old, with: bad)
            XCTAssertNotEqual(changed, text)
            XCTAssertNil(SettingsProfile(file: Data(changed.utf8)))
        }
        store.clearProfile()
        XCTAssertTrue(CustomStyles.load(store).isEmpty)
        store.set(LookKey.style, .string(own.styleID))
        XCTAssertThrowsError(try SettingsFileV2.export(store))
    }

    @MainActor
    func testV2AllowsCommaAndClosingBracketInQuotedStyleNameOnly() throws {
        let suite = "style-punctuation-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults)
        let style = CustomStyle(id: "abc123", name: #"Вечер ", ]"#, axes: .classic)
        store.set(CustomStyles.key, .string(CustomStyles.encode([style])))
        let data = try SettingsFileV2.export(store)
        store.reset()
        let profile = try XCTUnwrap(SettingsProfile(file: data))
        store.apply(profile)
        XCTAssertEqual(CustomStyles.load(store), [style])
        store.clearProfile()
        XCTAssertTrue(CustomStyles.load(store).isEmpty)

        let invalid = #"["sonarprefs",2,"ios",[["wave.mode","own"], ]]"#
        XCTAssertNil(SettingsProfile(file: Data(invalid.utf8)))
    }

    @MainActor
    func testV2RoundTripsPresetNamesWithBrackets() throws {
        let suite = "preset-punctuation-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let store = SettingsStore(storage: defaults)
        let gains = Array(repeating: 2.0, count: 12)
        let first = EqualizerUserPresets.adding(#"Бас "[, }""#, gains: gains, to: [])
        let presets = EqualizerUserPresets.adding("Вечер, ]", gains: gains, to: first)
        XCTAssertEqual(presets.first?.name, "Вечер, ]")
        let key = EqualizerUserPresets.key
        store.set(key, .string(EqualizerUserPresets.encode(presets)))
        let data = try SettingsFileV2.export(store)
        store.reset()
        store.apply(try XCTUnwrap(SettingsProfile(file: data)))
        let imported = EqualizerUserPresets.parse(store.string(key))
        XCTAssertEqual(imported.map(\.name), ["Вечер, ]", #"Бас "[, }""#])
        XCTAssertEqual(imported.first?.gains, gains)
        store.clearProfile()
        XCTAssertTrue(EqualizerUserPresets.parse(store.string(key)).isEmpty)

        let raw = String(decoding: data, as: UTF8.self)
        for bad in ["a/b", #"a\\b"#, "a:b", "a@b", #"a\nb"#] {
            let invalid = raw.replacingOccurrences(of: "Вечер, ]", with: bad)
            XCTAssertNil(SettingsProfile(file: Data(invalid.utf8)))
        }
    }

    func testInvalidV2IsRejectedAsAWhole() {
        for extra in [#""profile.name","x""#, #""appearance.mode","dark""#, #""audio.eq",[1,2]"#,
                      #""audio.eq_enabled",1"#, #""player.surface_opacity",4"#, #""audio.eq",{}"#] {
            XCTAssertNil(SettingsProfile(file: Data(#"["sonarprefs",2,"ios",[["appearance.mode","light"],[\#(extra)]]]"#.utf8)))
        }
    }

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
