import XCTest
#if canImport(UIKit)
import UIKit
#endif
@testable import Sonar

final class CoverPaletteTests: XCTestCase {
    // Граница логотипа совпадает с ПК и Android. Прозрачная рамка не входит в площадь.
    func testLogoBoundaryUsesVisiblePixelsAndDoesNotEraseADarkField() {
        let gray: [UInt8] = [46, 46, 46, 255], pink: [UInt8] = [248, 10, 138, 255]
        func logo(_ count: Int) -> [UInt8] {
            let pixels = Array(repeating: gray, count: 100 - count) + Array(repeating: pink, count: count)
            let frame: [[UInt8]] = Array(repeating: [0, 255, 0, 128], count: 900)
            return (pixels + frame).flatMap { $0 }
        }
        let small = Palette.sample(logo(8))
        XCTAssertNil(small.accent)
        XCTAssertNil(small.base)
        XCTAssertNotNil(Palette.sample(logo(9)).accent)
        let dark = Palette.sample([42, 29, 33, 255])
        XCTAssertEqual(dark.accent, RGB(42, 29, 33))
        let cover = CoverShift(strength: .medium, lightness: dark.lightness)
        XCTAssertFalse(Palette.theme(from: dark.accent, surface: .classic, cover: cover).mono)
        XCTAssertTrue(Palette.theme(from: dark.accent, surface: .classic).mono)
        let cold = Palette.sample([15, 26, 34, 255])
        XCTAssertNil(cold.accent)
        XCTAssertEqual(cold.themeAccent, RGB(15, 26, 34))
        XCTAssertFalse(Palette.theme(from: cold.themeAccent, surface: .classic,
                                     cover: CoverShift(strength: .medium, lightness: cold.lightness)).mono)
    }

    #if canImport(UIKit)
    @MainActor
    func testLocalCoverThroughImageLoaderAndCoreGraphics() async throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("\(UUID()).png")
        defer { try? FileManager.default.removeItem(at: file) }
        let bounds = CGRect(x: 0, y: 0, width: 12, height: 12)
        let data = UIGraphicsImageRenderer(bounds: bounds).pngData { context in
            UIColor(red: 1, green: 0, blue: 0, alpha: 0.6).setFill()
            context.fill(bounds)
        }
        try data.write(to: file)
        let sampled = await ThemeStore.sample(of: file)
        let accent = try XCTUnwrap(sampled?.accent)
        XCTAssertEqual(accent.r, 255, accuracy: 2)
        XCTAssertEqual(accent.g, 0, accuracy: 2)
        XCTAssertEqual(accent.b, 0, accuracy: 2)
    }
    #endif

    func testPremultipliedPixelsAndMonochromeFallbacks() throws {
        XCTAssertNil(Palette.samplePremultipliedRGBA([]))
        XCTAssertNil(Palette.samplePremultipliedRGBA([0, 0, 0, 0, 128, 0, 0, 128]))
        let red = try XCTUnwrap(Palette.samplePremultipliedRGBA([0, 0, 0, 0, 153, 15, 30, 153]))
        XCTAssertEqual(red, Palette.sample([255, 25, 50, 255]))
        for white in [false, true] {
            let v: UInt8 = white ? 153 : 0
            let sample = try XCTUnwrap(Palette.samplePremultipliedRGBA([v, v, v, 153, 128, 0, 0, 128]))
            XCTAssertNil(sample.accent)
            XCTAssertNil(sample.base)
            XCTAssertEqual(sample.lightness, white ? 1 : 0, accuracy: 1e-6)
            let theme = Palette.theme(from: sample.accent, surface: .classic,
                                      cover: CoverShift(strength: .medium, lightness: sample.lightness))
            XCTAssertTrue(theme.mono)
            XCTAssertTrue(white ? theme.shift > 0 : theme.shift < 0)
        }
    }

    @MainActor
    func testRetrySameSourceAfterMissOrWhileCacheReadIsPending() async {
        let source = URL(fileURLWithPath: "/fixture/retry")
        let blue = Palette.sample([0, 80, 255, 255])
        for pending in [false, true] {
            let loader = CoverPaletteLoader()
            var displayed: [CoverSample?] = []
            var finish: CheckedContinuation<CoverSample?, Never>?
            var old: Task<Void, Never>?
            await withCheckedContinuation { (started: CheckedContinuation<Void, Never>) in
                old = loader.follow(source, sample: { _ in
                    await withCheckedContinuation { reply in
                        finish = reply
                        started.resume()
                    }
                }, apply: { displayed.append($0) })
            }
            if !pending {
                finish?.resume(returning: nil)
                await old?.value
            }
            let retry = loader.follow(source, retryPending: true, sample: { _ in blue }, apply: { displayed.append($0) })
            if pending { finish?.resume(returning: nil) }
            await old?.value
            await retry?.value
            XCTAssertEqual(displayed.compactMap { $0 }, [blue])
            XCTAssertEqual(displayed.last ?? nil, blue)
        }
    }

    @MainActor
    func testTenSkipsAndLateReturnToTheSameURL() async {
        let loader = CoverPaletteLoader()
        var requests: [CheckedContinuation<CoverSample?, Never>] = []
        var tasks: [Task<Void, Never>] = []
        var displayed: [CoverSample?] = []
        let latest = Palette.sample([0, 80, 255, 255])
        let old = Palette.sample([255, 30, 20, 255])
        let first = URL(fileURLWithPath: "/fixture/0")
        // A → B → … → A. Каждый запрос успел начаться, общая загрузка не прерывается при отмене.
        for index in 0 ... 10 {
            let source = URL(fileURLWithPath: "/fixture/\(index % 10)")
            await withCheckedContinuation { (started: CheckedContinuation<Void, Never>) in
                let task = loader.follow(source, sample: { _ in
                    await withCheckedContinuation { reply in
                        requests.append(reply)
                        started.resume()
                    }
                }, apply: { displayed.append($0) })
                if let task { tasks.append(task) } else { started.resume() }
            }
        }
        XCTAssertEqual(requests.count, 11)
        XCTAssertEqual(displayed, Array(repeating: nil, count: 11))
        for index in requests.indices.reversed() {
            requests[index].resume(returning: index == 10 ? latest : old)
            await tasks[index].value
        }
        XCTAssertEqual(displayed.compactMap { $0 }, [latest])
        loader.follow(nil, sample: { _ in old }, apply: { displayed.append($0) })
        XCTAssertNil(displayed.last ?? nil)
        // Поздний ответ не испортил и кеш той же ссылки.
        let hit = loader.follow(first, sample: { _ in old }, apply: { displayed.append($0) })
        XCTAssertNil(hit)
        XCTAssertEqual(displayed.last ?? nil, latest)
    }

    // Те же разделители, что в windows/src/theme/cover-neutral.test.ts. Начальные точки k-means
    // лежат на серых полосах, а две равные по площади половины в среднем тоже дают серый.
    func testGrayStripesDoNotEraseTheTwoColoredFields() {
        let warm: [UInt8] = [72, 20, 23, 255], cold: [UInt8] = [20, 72, 69, 255], gray: [UInt8] = [46, 46, 46, 255]
        let pixels = (0 ..< 4096).map { i -> [UInt8] in
            let x = i % 64
            return x == 0 || x == 63 || x % 13 == 12 ? gray : i < 2048 ? warm : cold
        }
        for order in [pixels, Array(pixels.reversed())] {
            let sample = Palette.sample(order.flatMap { $0 })
            XCTAssertTrue(sample.accent == RGB(72, 20, 23) || sample.accent == RGB(20, 72, 69))
            XCTAssertNotNil(sample.base)
        }
    }

    func testQueueAccentIsReadableAsTextOnMatteAndGlass() {
        func rounded(_ c: RGB) -> RGB { RGB(c.r.rounded(), c.g.rounded(), c.b.rounded()) }
        let backgrounds = [RGB(0, 0, 0), RGB(255, 255, 255)]
        for source in [RGB(17, 75, 0), RGB(0, 143, 173), RGB(244, 121, 70), RGB(130, 130, 130)] {
            let cover = CoverShift(strength: .strong, lightness: Palette.oklch(source).l)
            for surface in Surface.allCases {
                for light in [true, false] {
                    let t = Palette.theme(from: source, surface: surface, light: light, cover: cover, tint: .full)
                    let matte = PlayerSurfacePalette.matte(t, role: .queue)
                    let secondaryAlpha = Palette.labelOpacity(t).secondary
                    for alpha in [0.05, 0.35, 0.8, 1] {
                        let accent = PlayerSurfacePalette.queueTextAccent(t, tintAlpha: alpha)
                        let safety = PlayerSurfacePalette.scrimAlpha(t, role: .queue, tintAlpha: alpha)
                        for base in backgrounds {
                            let background = PlayerSurfacePalette.mix(base, backgrounds[light ? 1 : 0], by: safety)
                            let actual = rounded(PlayerSurfacePalette.mix(background, matte, by: alpha))
                            let secondary = rounded(PlayerSurfacePalette.mix(actual, t.t2, by: secondaryAlpha))
                            XCTAssertGreaterThanOrEqual(Palette.contrast(actual, accent), 4.5)
                            XCTAssertGreaterThanOrEqual(Palette.contrast(actual, secondary), 4.5)
                        }
                        if alpha == 1, Palette.contrast(t.accent, matte) >= 4.6 {
                            XCTAssertEqual(accent, t.accent)
                        }
                    }
                }
            }
        }
    }

    // Контраст нужен видимому тексту — после наложения с прозрачностью на поверхность.
    func testRenderedContrastAcrossCoversAndSurfaces() {
        let covers: [[UInt8]] = [
            [0, 0, 0, 255], [255, 255, 255, 255], [255, 0, 0, 0],
            [255, 0, 0, 255], [0, 255, 0, 255], [0, 0, 255, 255],
            [0, 255, 255, 255], [255, 0, 255, 255], [255, 255, 0, 255],
            [245, 140, 160, 255], [14, 233, 178, 255], [19, 92, 212, 255],
            [47, 239, 190, 255], [32, 45, 143, 255],
        ]
        func contrast(_ foreground: RGB, _ background: RGB, _ opacity: Double) -> Double {
            func channel(_ f: Double, _ b: Double) -> Double { b + (f - b) * opacity }
            let visible = RGB(channel(foreground.r, background.r), channel(foreground.g, background.g),
                              channel(foreground.b, background.b))
            let rounded = RGB(visible.r.rounded(), visible.g.rounded(), visible.b.rounded())
            return min(Palette.contrast(visible, background), Palette.contrast(rounded, background))
        }
        for surface in Surface.allCases {
            var secondary = 21.0, tertiary = 21.0, ink = 21.0
            for sample in covers.map(Palette.sample) {
                for strength in CoverStrength.allCases {
                    for light in [true, false] {
                        for tint in Tint.allCases {
                            let shift = CoverShift(strength: strength, lightness: sample.lightness)
                            let t = Palette.theme(from: sample.themeAccent, surface: surface, light: light,
                                                  cover: shift, tint: tint, tone: sample.base)
                            let alpha = Palette.labelOpacity(t)
                            secondary = min(secondary, contrast(t.t2, t.s3, alpha.secondary))
                            tertiary = min(tertiary, contrast(t.t3, t.s1, alpha.tertiary))
                            ink = min(ink, Palette.contrast(t.accent, t.ink))
                            XCTAssertGreaterThanOrEqual(Palette.contrast(t.text, t.bg), 12)
                            XCTAssertGreaterThanOrEqual(Palette.contrast(t.accent, t.s1), 3)
                            // «Ранее»: заголовок доступного трека, исполнитель и недоступный заголовок.
                            let queue = PlayerSurfacePalette.matte(t, role: .queue)
                            XCTAssertGreaterThanOrEqual(contrast(t.text, queue, QueueHistoryStyle.replayable.titleOpacity), 4.5)
                            XCTAssertGreaterThanOrEqual(contrast(t.t2, queue, alpha.secondary), 4.5)
                            XCTAssertGreaterThanOrEqual(contrast(t.t2, queue, alpha.secondary * QueueHistoryStyle.unavailable.titleOpacity), 4.5)
                        }
                    }
                }
            }
            XCTAssertGreaterThanOrEqual(secondary, 4.5, "\(surface)")
            XCTAssertGreaterThanOrEqual(tertiary, 4.5, "\(surface)")
            XCTAssertGreaterThanOrEqual(ink, 4.5, "\(surface)")
        }
    }
}
