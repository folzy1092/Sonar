import Foundation
import XCTest
@testable import Sonar

final class PlayerSurfaceTests: XCTestCase {
    func testMaterialAndOpacityContract() {
        for raw in ["", "legacy", "standard", "MATTE", "anything"] {
            XCTAssertEqual(PlayerSurfacePreferences(material: raw, opacity: nil).material, .matte)
        }
        let glass = PlayerSurfacePreferences(material: "glass", opacity: 35)
        XCTAssertEqual(glass.material, .glass)
        XCTAssertEqual(glass.tintAlpha, 0.35)
        XCTAssertEqual(glass.effectiveMaterial(reduceTransparency: false, increasedContrast: false), .glass)
        XCTAssertEqual(glass.effectiveMaterial(reduceTransparency: true, increasedContrast: false), .matte)
        XCTAssertEqual(glass.effectiveMaterial(reduceTransparency: false, increasedContrast: true), .matte)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(nil), 35)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(.nan), 35)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(.infinity), 35)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(-1e100), 5)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(1e100), 100)
        XCTAssertEqual(PlayerSurfacePreferences.clampOpacity(36.8), 37)
    }

    @MainActor
    func testLocalSettingPersistsWithoutChangingLayoutOrSync() {
        let suite = "PlayerSurfaceTests-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).opacity, 35)
        settings.set("appearance.mini_background", .string("cover"))
        settings.set("appearance.glass", false)
        settings.set("player.style", .string("vinyl"))
        settings.set(PlayerSurfaceMaterial.key, .string("glass"))
        PlayerSurfacePreferences.setOpacity(75, in: settings)
        settings.set(PlayerSurfaceMaterial.key, .string("matte"))
        let reread = SettingsStore(storage: defaults)
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 75)
        reread.set(PlayerSurfaceMaterial.key, .string("glass"))
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 75)
        XCTAssertEqual(reread.string("appearance.mini_background"), "cover")
        XCTAssertFalse(reread.bool("appearance.glass"))
        XCTAssertEqual(reread.string("player.style"), "vinyl")
        for key in [PlayerSurfaceMaterial.key, PlayerSurfacePreferences.opacityKey] {
            XCTAssertFalse(SyncPolicy.settingSyncs(key))
            XCTAssertNil(SettingsProfile.snapshot(reread).updates[key])
        }
        reread.set(PlayerSurfacePreferences.opacityKey, .string("wrong"))
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 35)
    }

    func testPaletteContrastForMatteAndWorstCaseGlass() {
        let sources: [RGB?] = [nil, RGB(30, 95, 235), RGB(245, 100, 25), RGB(154, 30, 145),
                              RGB(225, 209, 94), RGB(120, 120, 120)]
        let roles: [PlayerSurfaceRole] = [.context, .lyrics, .controls, .next, .theme, .miniPalette]
        let extremes = [RGB(0, 0, 0), RGB(255, 255, 255)]
        for source in sources {
            for light in [false, true] {
                for surface in [Surface.classic, .echo, .signal, .monolith] {
                    let tokens = Palette.theme(from: source, surface: surface, light: light)
                    for role in roles {
                        let matte = PlayerSurfacePalette.matte(tokens, role: role)
                        XCTAssertTrue(PlayerSurfacePalette.readable(matte, tokens: tokens, role: role))
                        if role.onArtwork && !tokens.mono {
                            XCTAssertGreaterThan(Palette.oklch(matte).c, 0.01)
                        }
                        let scrim = PlayerSurfacePalette.darkInk(tokens: tokens, role: role) ? extremes[1] : extremes[0]
                        let coverSafety = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: 0)
                        for background in extremes {
                            for alpha in [0.05, 0.35, 0.70, 1.0] {
                                for artwork in extremes {
                                    let coverMix = PlayerSurfacePalette.mix(background, artwork, by: alpha)
                                    let covered = PlayerSurfacePalette.mix(coverMix, scrim, by: coverSafety)
                                    XCTAssertTrue(PlayerSurfacePalette.readable(covered, tokens: tokens, role: role))
                                }
                                let safety = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: alpha)
                                let substrate = PlayerSurfacePalette.mix(background, scrim, by: safety)
                                let glass = PlayerSurfacePalette.mix(substrate, matte, by: alpha)
                                XCTAssertTrue(PlayerSurfacePalette.readable(glass, tokens: tokens, role: role))
                            }
                        }
                    }
                }
            }
        }
    }

    func testTranslationsArePresent() {
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            for key in ["player-surface::Материал плеера", "player-surface::Матовый", "player-surface::Стекло",
                        "player-surface::Системные настройки требуют матовый фон"] {
                XCTAssertNotNil(I18n.dictionaries[lang]?[key])
            }
        }
    }
}
