import SwiftUI
import XCTest
@testable import Sonar

final class PlaylistMenuLayerTests: XCTestCase {
    @MainActor
    func testOpeningMenuChangesOnlyItsOwnPixels() throws {
        func render(open: Bool) throws -> CGImage {
            // Контрастные границы ловят масштабирование, скругление краев и сдвиг,
            // а цветные участки — случайную полупрозрачную заливку всего экрана.
            let page = ZStack(alignment: .topLeading) {
                Color.green
                Color.yellow.frame(width: 8, height: 75)
                Color.blue.frame(width: 13, height: 37).offset(x: 28, y: 6)
            }
            let view = page.playerLayer(isPresented: open, animations: false) {
                PlaylistMenuPanel(preferredHeight: 90, close: {}) { Color.red }
            }
            .environment(SettingsStore.shared)
            .frame(width: 96, height: 180)
            .clipped()
            let renderer = ImageRenderer(content: view)
            renderer.scale = 1
            return try XCTUnwrap(renderer.cgImage)
        }
        let closed = try render(open: false)
        let opened = try render(open: true)
        let top = CGRect(x: 0, y: 0, width: 96, height: 80)
        XCTAssertEqual(try pixels(closed, in: top), try pixels(opened, in: top))
        let panel = CGRect(x: 24, y: 145, width: 48, height: 20)
        XCTAssertNotEqual(try pixels(closed, in: panel), try pixels(opened, in: panel))
    }

    @MainActor
    func testDismissAndActionBelongToOneOpening() {
        let presenter = PlaylistMenuPresenter()
        let old = UUID(), current = UUID()
        func show(_ id: UUID) {
            presenter.present(id: id) {
                PlaylistSheet(title: "Любимые", count: 0, canEdit: false, canDownload: false,
                              play: {}, shuffle: {}, download: {}, edit: {}, convert: {}, menuID: id)
            }
        }
        var calls = 0
        show(old)
        show(current)
        XCTAssertFalse(presenter.close(id: old) { calls += 1 })
        XCTAssertEqual(presenter.entry?.id, current)
        XCTAssertTrue(presenter.close(id: current) {
            XCTAssertNil(presenter.entry, "Сначала закрывается меню, потом действие может открыть следующий лист")
            calls += 1
        })
        XCTAssertFalse(presenter.close(id: current) { calls += 1 })
        XCTAssertEqual(calls, 1)
    }

    private func pixels(_ image: CGImage, in rect: CGRect) throws -> Data {
        let crop = try XCTUnwrap(image.cropping(to: rect))
        let context = try XCTUnwrap(CGContext(data: nil, width: crop.width, height: crop.height, bitsPerComponent: 8,
                                              bytesPerRow: crop.width * 4, space: CGColorSpaceCreateDeviceRGB(),
                                              bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(crop, in: CGRect(origin: .zero, size: rect.size))
        return Data(bytes: try XCTUnwrap(context.data), count: crop.width * crop.height * 4)
    }
}
