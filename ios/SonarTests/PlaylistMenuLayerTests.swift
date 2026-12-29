import SwiftUI
import UIKit
import XCTest
@testable import Sonar

final class PlaylistMenuLayerTests: XCTestCase {
    @MainActor
    func testMenuHeightFitsShortContentAndLimitsLongContent() {
        typealias Panel = PlaylistMenuPanel<Color>
        XCTAssertEqual(Panel.height(available: 740, preferred: 470, content: 240, expanded: false), 284)
        XCTAssertEqual(Panel.height(available: 740, preferred: 470, content: 240, expanded: true), 284)
        XCTAssertEqual(Panel.height(available: 610, preferred: 760, content: 1_000, expanded: false), 610)
        XCTAssertEqual(Panel.height(available: 980, preferred: 760, content: 1_000, expanded: false), 760)
        XCTAssertEqual(Panel.height(available: 980, preferred: 760, content: 1_000, expanded: true), 980)
        XCTAssertEqual(Panel.height(available: 170, preferred: 470, content: 240, expanded: true), 170)
        XCTAssertEqual(Panel.height(available: 740, preferred: 470, content: 0, expanded: false), 470)
    }

    @MainActor
    func testMenuScrollBoundsAreLocalAndRestored() {
        let underlay = UIScrollView()
        let menu = UIScrollView()
        let sibling = UIScrollView()
        underlay.bounces = true
        menu.bounces = true
        sibling.bounces = false
        underlay.addSubview(menu)
        underlay.addSubview(sibling)
        let marker = PlaylistMenuScrollBounds.Marker(frame: .zero)
        menu.addSubview(marker)
        XCTAssertFalse(menu.bounces)
        XCTAssertTrue(underlay.bounces, "Список за меню не изменяется")
        XCTAssertTrue(menu.isScrollEnabled)
        // SwiftUI может обновить настройку прокрутки при новой раскладке.
        menu.bounces = true
        marker.refresh()
        XCTAssertFalse(menu.bounces)
        sibling.addSubview(marker)
        XCTAssertTrue(menu.bounces, "При смене контейнера возвращается его исходное поведение")
        XCTAssertFalse(sibling.bounces)
        marker.detach()
        XCTAssertFalse(sibling.bounces)
        XCTAssertTrue(underlay.bounces)
    }

    @MainActor
    func testActualPlaylistMenuScrollsWithoutRubberBand() throws {
        for width: CGFloat in [320, 393] {
            let presenter = PlaylistMenuPresenter()
            let rows = (0..<24).map { index in
                PlaylistSheet.Row(icon: .queue, title: "Трек \(index)", subtitle: "В очередь") {}
            }
            let page = PlaylistMenuPanel(preferredHeight: PlaylistSheet.height(rows: rows.count + 2), close: {}) {
                PlaylistSheet(title: "Любимые", count: 283, canEdit: true, canDownload: true,
                              play: {}, shuffle: {}, download: {}, edit: {}, convert: {},
                              rows: rows, menuID: UUID())
            }
            .environment(presenter)
            .environment(SettingsStore.shared)
            let host = UIHostingController(rootView: page)
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: width, height: 720))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()

            func findMarker(_ view: UIView) -> PlaylistMenuScrollBounds.Marker? {
                if let marker = view as? PlaylistMenuScrollBounds.Marker { return marker }
                return view.subviews.lazy.compactMap(findMarker).first
            }
            let marker = try XCTUnwrap(findMarker(host.view))
            var ancestor = marker.superview
            while let view = ancestor, !(view is UIScrollView) { ancestor = view.superview }
            let scroll = try XCTUnwrap(ancestor as? UIScrollView)
            XCTAssertFalse(scroll.bounces, "Длинное меню не тянет заголовок вниз")
            XCTAssertTrue(scroll.isScrollEnabled)
            XCTAssertGreaterThan(scroll.contentSize.height, scroll.bounds.height)
            let start = scroll.contentOffset.y
            scroll.setContentOffset(CGPoint(x: 0, y: start + 140), animated: false)
            XCTAssertEqual(scroll.contentOffset.y, start + 140, accuracy: 1)
        }
    }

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
