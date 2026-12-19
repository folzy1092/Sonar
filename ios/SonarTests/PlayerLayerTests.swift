import SwiftUI
import XCTest
@testable import Sonar

/// Проверяем картинку той же композиции, что у RootView. Цвет «страницы» меняем:
/// тест не пройдёт, если вместо композиции с исходной страницей оставить сплошную подложку.
final class PlayerLayerTests: XCTestCase {
    @MainActor
    func testPlayerRevealsActualPreviousScreenOnlyDuringPull() throws {
        for page in [Color.green, Color.blue] {
            func render(open: Bool, offset: CGFloat) throws -> CGImage {
                let view = page.playerLayer(isPresented: open, animations: false) {
                    Color.red.offset(y: offset)
                }
                .frame(width: 80, height: 100)
                .clipped()
                let renderer = ImageRenderer(content: view)
                renderer.scale = 1
                return try XCTUnwrap(renderer.cgImage)
            }
            let closed = try render(open: false, offset: 0)
            let idle = try render(open: true, offset: 0)
            let pulled = try render(open: true, offset: 60)
            let under = try pixel(closed, y: 25), panel = try pixel(idle, y: 25)
            XCTAssertNotEqual(under, panel)
            XCTAssertEqual(try pixel(pulled, y: 25), under)
            XCTAssertEqual(try pixel(pulled, y: 75), panel)
            XCTAssertEqual(try pixel(idle, y: 75), panel)
        }
    }

    @MainActor
    func testTrackSheetShortContentFillsBottomButRevealsTopDuringPull() throws {
        for page in [Color.green, Color.blue] {
            func render(offset: CGFloat, showSheet: Bool = true) throws -> CGImage {
                let viewportHeight: CGFloat = 100
                // ImageRenderer не отрисовывает содержимое системного ScrollView в этом тесте.
                // Сдвигаем тот же backing в чистой композиции SwiftUI.
                let view = page.overlay(alignment: .top) {
                    if showSheet {
                        Color.clear.frame(height: 20)
                            .trackSheetContentBacking(.red, viewportHeight: viewportHeight)
                            .offset(y: offset)
                    }
                }
                .frame(width: 80, height: viewportHeight)
                .clipped()
                let renderer = ImageRenderer(content: view)
                renderer.scale = 1
                return try XCTUnwrap(renderer.cgImage)
            }
            let under = try render(offset: 0, showSheet: false)
            let idle = try render(offset: 0)
            let pulled = try render(offset: 30)
            let backing = try pixel(idle, y: 10)
            XCTAssertNotEqual(backing, try pixel(under, y: 10))
            XCTAssertEqual(try pixel(idle, y: 90), backing, "Короткий лист залит до низа")
            XCTAssertEqual(try pixel(pulled, y: 10), try pixel(under, y: 10), "Сверху виден экран под листом")
            XCTAssertEqual(try pixel(pulled, y: 90), backing, "Снизу просвета нет")
        }
    }

    private func pixel(_ image: CGImage, y: Int) throws -> [UInt8] {
        let crop = try XCTUnwrap(image.cropping(to: CGRect(x: 40, y: CGFloat(y), width: 1, height: 1)))
        let context = try XCTUnwrap(CGContext(data: nil, width: 1, height: 1, bitsPerComponent: 8,
                                              bytesPerRow: 4, space: CGColorSpaceCreateDeviceRGB(),
                                              bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(crop, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        let bytes = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
        return Array(UnsafeBufferPointer(start: bytes, count: 4))
    }
}
