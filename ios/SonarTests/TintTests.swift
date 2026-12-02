import XCTest
@testable import Sonar

/// «Подкраска» (`appearance.tint`) — те же правила, что ПК `theme/palette.ts`: «Спокойно» — как раньше,
/// «Весь интерфейс» — подписи и наведение в оттенке, «Два цвета» — фон из основного цвета обложки.
final class TintTests: XCTestCase {
    private let pink = RGB(220, 40, 120)
    private let teal = RGB(20, 150, 140)

    private func pixels(_ c: RGB, count: Int = 64) -> [UInt8] {
        (0 ..< count).flatMap { _ in [UInt8(c.r), UInt8(c.g), UInt8(c.b), 255] }
    }

    private func hueGap(_ a: Double, _ b: Double) -> Double {
        let d = abs(a - b).truncatingRemainder(dividingBy: 360)
        return min(d, 360 - d)
    }

    func testCalmIsDefaultTheme() {
        for light in [false, true] {
            XCTAssertEqual(Palette.theme(from: pink, light: light, tint: .calm), Palette.theme(from: pink, light: light))
        }
    }

    func testCalmWashIsNeutral() {
        let dark = Palette.theme(from: pink, tint: .calm)
        XCTAssertEqual(dark.wash, RGB(255, 255, 255))
        XCTAssertNil(dark.phWash)
        XCTAssertEqual(dark.phInk, dark.t3)
        XCTAssertEqual(Palette.theme(from: pink, light: true, tint: .calm).wash, RGB(0, 0, 0))
    }

    func testFullTintsLabelsAndWash() {
        let calm = Palette.theme(from: pink, tint: .calm)
        let full = Palette.theme(from: pink, tint: .full)
        XCTAssertGreaterThan(Palette.oklch(full.t2).c, Palette.oklch(calm.t2).c)
        XCTAssertNotEqual(full.wash, RGB(255, 255, 255))
        XCTAssertNotNil(full.phWash)
        XCTAssertLessThan(hueGap(Palette.oklch(full.wash).h, Palette.oklch(full.accent).h), 30)
    }

    func testDuoTakesBackgroundFromTone() {
        let duo = Palette.theme(from: pink, tint: .duo, tone: teal)
        let full = Palette.theme(from: pink, tint: .full)
        XCTAssertEqual(duo.accent, full.accent)
        XCTAssertLessThan(hueGap(Palette.oklch(duo.bg).h, Palette.oklch(teal).h), 30)
        XCTAssertNotEqual(duo.bg, full.bg)
    }

    func testDuoWithoutToneIsFull() {
        XCTAssertEqual(Palette.theme(from: pink, tint: .duo, tone: nil), Palette.theme(from: pink, tint: .full))
    }

    func testMonoCoverStaysNeutral() {
        let mono = Palette.theme(from: nil, tint: .full)
        XCTAssertTrue(mono.mono)
        XCTAssertEqual(mono.wash, RGB(255, 255, 255))
        XCTAssertNil(mono.phWash)
    }

    func testPickBaseTakesBiggestCluster() {
        let px = pixels(teal, count: 48) + pixels(pink, count: 16)
        XCTAssertEqual(Palette.pickBase(px), teal)
        XCTAssertNil(Palette.pickBase(pixels(RGB(128, 128, 128))))
        XCTAssertEqual(Palette.sample(px).base, teal)
    }

    func testSettingFallsBackToFull() {
        XCTAssertEqual(Tint(setting: "duo"), .duo)
        XCTAssertEqual(Tint(setting: "calm"), .calm)
        XCTAssertEqual(Tint(setting: "x"), .full)
        XCTAssertEqual(Tint(setting: nil), .full)
    }

    func testDuoNeedsCoverTheme() {
        XCTAssertEqual(LookTheme.effectiveTint(LookInputs(coverTheme: true, tint: .duo)), .duo)
        XCTAssertEqual(LookTheme.effectiveTint(LookInputs(coverTheme: false, tint: .duo)), .full)
        XCTAssertEqual(LookTheme.effectiveTint(LookInputs(coverTheme: false, tint: .calm)), .calm)
        let preset = LookTheme.tokens(LookInputs(coverTheme: false, preset: "neutral", tint: .duo), coverAccent: nil,
                                      coverBase: teal, systemDark: true)
        let full = LookTheme.tokens(LookInputs(coverTheme: false, preset: "neutral", tint: .full), coverAccent: nil,
                                    systemDark: true)
        XCTAssertEqual(preset, full)
    }

    func testCoverDuoUsesBase() {
        let inputs = LookInputs(coverTheme: true, tint: .duo)
        let withBase = LookTheme.tokens(inputs, coverAccent: pink, coverBase: teal, systemDark: true)
        let without = LookTheme.tokens(inputs, coverAccent: pink, systemDark: true)
        XCTAssertNotEqual(withBase.bg, without.bg)
        XCTAssertEqual(withBase.accent, without.accent)
    }

    func testTintStringsTranslated() {
        let keys = ["Подкраска"] + Tint.allCases.flatMap { [$0.title, $0.hint] }
        for lang in Lang.allCases where lang != .ru {
            let dict = I18n.dictionaries[lang] ?? [:]
            for key in keys { XCTAssertNotNil(dict[key], "\(lang): \(key)") }
        }
    }
}
