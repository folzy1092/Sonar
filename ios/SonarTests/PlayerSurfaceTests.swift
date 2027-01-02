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

    func testUnifiedSettingPrecedenceAndFade() {
        let fresh = PlayerSurfacePreferences.unified(appearanceGlass: nil, appearanceOpacity: nil,
                                                     legacyMaterial: nil, legacyOpacity: nil)
        XCTAssertEqual(fresh.material, .matte)
        XCTAssertEqual(fresh.opacity, 80)
        let legacy = PlayerSurfacePreferences.unified(appearanceGlass: nil, appearanceOpacity: nil,
                                                      legacyMaterial: "glass", legacyOpacity: 35)
        XCTAssertEqual(legacy.material, .glass)
        XCTAssertEqual(legacy.opacity, 35)
        XCTAssertEqual(PlayerSurfacePreferences.unified(appearanceGlass: nil, appearanceOpacity: nil,
                                                        legacyMaterial: "glass", legacyOpacity: nil).opacity, 35)
        let chosen = PlayerSurfacePreferences.unified(appearanceGlass: true, appearanceOpacity: 15,
                                                      legacyMaterial: "matte", legacyOpacity: 100)
        XCTAssertEqual(chosen.material, .glass)
        XCTAssertEqual(chosen.opacity, 15)
        XCTAssertEqual(chosen.chromeFadeAlpha(reduceTransparency: false, increasedContrast: false), 0.138, accuracy: 1e-9)
        XCTAssertEqual(chosen.chromeFadeAlpha(reduceTransparency: true, increasedContrast: false), 0.92)
        XCTAssertEqual(chosen.chromeFadeAlpha(reduceTransparency: false, increasedContrast: true), 0.92)
        let matte = PlayerSurfacePreferences.unified(appearanceGlass: false, appearanceOpacity: nil,
                                                     legacyMaterial: "glass", legacyOpacity: 55)
        XCTAssertEqual(matte.material, .matte)
        XCTAssertEqual(matte.opacity, 55)
        XCTAssertEqual(matte.chromeFadeAlpha(reduceTransparency: false, increasedContrast: false), 0.92)
        XCTAssertEqual(PlayerSurfacePreferences.unified(appearanceGlass: true, appearanceOpacity: .nan,
                                                        legacyMaterial: nil, legacyOpacity: 20).opacity, 20)
    }

    @MainActor
    func testUnifiedSettingPersistsWithoutChangingLayoutOrLegacySettings() {
        let suite = "PlayerSurfaceTests-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: defaults)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).material, VisualBeta.enabled ? .glass : .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).opacity, 80)
        settings.set("appearance.mini_background", .string("cover"))
        settings.set("player.style", .string("vinyl"))
        settings.set(PlayerSurfaceMaterial.key, .string("glass"))
        settings.set(PlayerSurfacePreferences.opacityKey, .int(25))
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).material, .glass)
        XCTAssertEqual(PlayerSurfacePreferences.current(settings).opacity, 25)
        PlayerSurfacePreferences.setOpacity(75, in: settings)
        PlayerSurfacePreferences.setMaterial(.matte, in: settings)
        let reread = SettingsStore(storage: defaults)
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).material, .matte)
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 75)
        PlayerSurfacePreferences.setMaterial(.glass, in: reread)
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 75)
        XCTAssertEqual(reread.string("appearance.mini_background"), "cover")
        XCTAssertTrue(reread.bool("appearance.glass"))
        XCTAssertEqual(reread.double("appearance.opacity"), 75)
        XCTAssertEqual(reread.string(PlayerSurfaceMaterial.key), "glass")
        XCTAssertEqual(reread.double(PlayerSurfacePreferences.opacityKey), 25)
        XCTAssertEqual(reread.string("player.style"), "vinyl")
        XCTAssertTrue(SyncPolicy.settingSyncs(LookKey.glass))
        XCTAssertTrue(SyncPolicy.settingSyncs(LookKey.opacity))
        for key in [PlayerSurfaceMaterial.key, PlayerSurfacePreferences.opacityKey] {
            XCTAssertFalse(SyncPolicy.settingSyncs(key))
            XCTAssertNil(SettingsProfile.snapshot(reread).updates[key])
        }
        reread.set(LookKey.opacity, .int(15))
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 15)
        reread.set(LookKey.opacity, .string("wrong"))
        XCTAssertEqual(PlayerSurfacePreferences.current(reread).opacity, 25)
    }

    func testPaletteContrastForMatteAndWorstCaseGlass() {
        let sources: [RGB?] = [nil, RGB(30, 95, 235), RGB(245, 100, 25), RGB(154, 30, 145),
                              RGB(225, 209, 94), RGB(120, 120, 120)]
        let roles: [PlayerSurfaceRole] = [.context, .lyrics, .controls, .next, .theme, .queue, .miniPalette, .chrome, .chromePalette]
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
                        if role.isChrome {
                            for alpha in [0.05, 0.15, 0.35, 1.0] {
                                let worst = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: alpha)
                                let safety = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: alpha,
                                                                             knownThemeBackdrop: true)
                                XCTAssertLessThanOrEqual(safety, worst)
                                for background in PlayerSurfacePalette.themeBackdrops(tokens) {
                                    let substrate = PlayerSurfacePalette.mix(background, scrim, by: safety)
                                    let glass = PlayerSurfacePalette.mix(substrate, matte, by: alpha)
                                    XCTAssertTrue(PlayerSurfacePalette.readable(glass, tokens: tokens, role: role))
                                }
                            }
                        }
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

    func testChromeLowOpacityDoesNotRequireOpaqueWorstCaseScrimOnTheme() {
        // Репродукция: Sonar, тёмная тема под обложку, 15% без размытия.
        let tokens = Palette.theme(from: RGB(72, 20, 23), surface: .echo, light: false, tint: .full)
        let role = PlayerSurfaceRole.chrome
        let lowAlpha = 0.15
        let worst = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: lowAlpha)
        let safety = PlayerSurfacePalette.scrimAlpha(tokens, role: role, tintAlpha: lowAlpha, knownThemeBackdrop: true)
        XCTAssertLessThan(safety, worst)
        let tint = PlayerSurfacePalette.matte(tokens, role: role)
        let underlying = PlayerSurfacePalette.mix(tokens.s3, RGB(0, 0, 0), by: safety)
        let actual = PlayerSurfacePalette.mix(underlying, tint, by: lowAlpha)
        XCTAssertNotEqual(actual, tint)
        XCTAssertTrue(PlayerSurfacePalette.readable(actual, tokens: tokens, role: role))
    }

    func testTranslationsArePresent() {
        for lang in [Lang.en, .uk, .es, .de, .pl] {
            for key in ["player-surface::Материал плеера", "player-surface::Материал интерфейса и плеера", "player-surface::Матовый", "player-surface::Стекло",
                        "player-surface::Системные настройки требуют матовый фон"] {
                XCTAssertNotNil(I18n.dictionaries[lang]?[key])
            }
        }
    }
}
