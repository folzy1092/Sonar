import SwiftUI
import UIKit
import XCTest
@testable import Sonar

final class PlayerTimeRowLayoutTests: XCTestCase {
    @MainActor
    func testProductionLayoutCentersTheButtonOrPlacesItBelowBothTimes() throws {
        for (width, leadingWidth, trailingWidth, inline, expectedWidth) in [
            (272.0, 23.0, 32.0, true, 192.0),
            (272.0, 72.0, 81.0, false, 272.0),
            (345.0, 25.0, 32.0, true, 265.0),
            (393.0, 25.0, 32.0, true, 280.0),
        ] {
            let footer = PlayerTimeRowLayout {
                Marker(id: "elapsed").frame(width: leadingWidth, height: 18)
                Marker(id: "total").frame(width: trailingWidth, height: 18)
                Marker(id: "next").frame(maxWidth: .infinity).frame(height: 44)
            }
            .frame(width: width)
            let host = UIHostingController(rootView: footer)
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 720))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()

            func frame(_ id: String) throws -> CGRect {
                let found = try XCTUnwrap(view(in: host.view, withID: id))
                return found.convert(found.bounds, to: window)
            }
            let left = try frame("elapsed")
            let right = try frame("total")
            let next = try frame("next")
            XCTAssertEqual(next.midX, (left.minX + right.maxX) / 2, accuracy: 1)
            XCTAssertEqual(left.midY, right.midY, accuracy: 1)
            XCTAssertEqual(next.width, CGFloat(expectedWidth), accuracy: 1)
            if inline {
                XCTAssertEqual(left.midY, next.midY, accuracy: 1)
                XCTAssertGreaterThan(next.minX, left.maxX)
                XCTAssertLessThan(next.maxX, right.minX)
            } else {
                XCTAssertGreaterThan(next.minY, max(left.maxY, right.maxY))
            }
        }
    }

    @MainActor
    func testShortNextTrackFitsItsContentBetweenTimestamps() {
        let footer = PlayerNextFooter(title: "VVS", artist: "Yanix", coverURL: nil, openQueue: {})
            .dynamicTypeSize(.medium)
        let host = UIHostingController(rootView: footer)
        let wide = host.sizeThatFits(in: CGSize(width: 280, height: 100))
        let narrow = host.sizeThatFits(in: CGSize(width: 220, height: 100))
        XCTAssertLessThan(wide.width, 220)
        XCTAssertEqual(wide.width, narrow.width, accuracy: 1)
    }

    @MainActor
    func testRealNextFooterStaysWithinItsSingleLineTouchRowForLongTrack() {
        let width: CGFloat = 280
        let names = ["Один", String(repeating: "Очень длинное название следующего трека ", count: 8)]
        for title in names {
            let footer = PlayerNextFooter(title: title, artist: "Исполнитель", coverURL: nil,
                                          openQueue: {})
            // Геометрия именно боевой кнопки, включая обложку, название и исполнителя, без отсчета.
            let host = UIHostingController(rootView: footer.environment(SettingsStore.shared))
            let size = host.sizeThatFits(in: CGSize(width: width, height: 300))
            XCTAssertGreaterThan(size.width, 23)
            XCTAssertLessThanOrEqual(size.width, width + 1)
            XCTAssertGreaterThanOrEqual(size.height, 44)
            XCTAssertLessThanOrEqual(size.height, 52)
        }
    }

    @MainActor
    func testMaterialsAtBothEndsAndMatteInCompactAndLargeTextLayouts() throws {
        let suite = "sonar.test.chrome." + UUID().uuidString
        let storage = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { storage.removePersistentDomain(forName: suite) }
        let settings = SettingsStore(storage: storage)
        settings.set(LookKey.glassType, .string(GlassType.noBlur.rawValue))
        settings.set(LookKey.background, .string(BackdropMode.standard.rawValue))
        let title = "Длинное название следующей записи на узком экране"
        for large in [false, true] {
            let width: CGFloat = large ? 320 : 390
            var surfaces = [Data]()
            for (material, opacity) in [(PlayerSurfaceMaterial.glass, 5), (.glass, 100), (.matte, 5)] {
                PlayerSurfacePreferences.setMaterial(material, in: settings)
                PlayerSurfacePreferences.setOpacity(Double(opacity), in: settings)
                let prefs = PlayerSurfacePreferences.current(settings)
                XCTAssertEqual(prefs.material, material)
                XCTAssertEqual(prefs.opacity, opacity)
                let footer = PlayerTimeRowLayout {
                    Text("1:20").background(Marker(id: "elapsed"))
                    Text("4:02").background(Marker(id: "total"))
                    PlayerNextFooter(title: title, artist: "Группа и солист", coverURL: nil, openQueue: {})
                        .background(Marker(id: "next"))
                }
                let sample = VStack(spacing: 14) {
                    ScrollView {
                        VStack(spacing: 0) {
                            PinnedBarSlot(height: 60)
                            Marker(id: "body").frame(width: 44, height: 44)
                            Color.clear.frame(height: 1500)
                        }
                    }
                    .pinnedTopBar {
                        Text("Настройки").background(Marker(id: "header"))
                    }
                    .frame(height: 150)
                    footer
                    HStack {
                        GlassFill(shape: Circle(), overScrollingContent: true).frame(width: 52, height: 52)
                        GlassFill(shape: Capsule(), overScrollingContent: true).frame(height: 52)
                    }
                    MiniPlayerSurface(height: 54, pageTrack: makeTrack("sc:7", "A"))
                        .frame(height: 54)
                }
                .padding(12)
                .frame(width: width)
                .background(LinearGradient(colors: [.orange, .purple, .blue], startPoint: .topLeading, endPoint: .bottomTrailing))
                .environment(settings)
                .environment(PlaybackEngine.shared)
                .dynamicTypeSize(large ? .accessibility2 : .large)
                .preferredColorScheme(.dark)
                let host = UIHostingController(rootView: sample)
                let window = UIWindow(frame: CGRect(x: 0, y: 0, width: width, height: 560))
                window.rootViewController = host
                window.isHidden = false
                defer { window.isHidden = true }
                window.layoutIfNeeded()
                host.view.layoutIfNeeded()
                func frame(_ id: String) throws -> CGRect {
                    let marker = try XCTUnwrap(view(in: host.view, withID: id))
                    return marker.convert(marker.bounds, to: window)
                }
                let next = try frame("next")
                XCTAssertGreaterThanOrEqual(next.height, 44)
                XCTAssertFalse(next.intersects(try frame("elapsed")))
                XCTAssertFalse(next.intersects(try frame("total")))
                XCTAssertGreaterThanOrEqual(next.minX, 0)
                XCTAssertLessThanOrEqual(next.maxX, window.bounds.width)
                let header = try frame("header")
                let row = try frame("body")
                var ancestor = view(in: host.view, withID: "body")?.superview
                while let here = ancestor, !(here is UIScrollView) { ancestor = here.superview }
                let scroll = try XCTUnwrap(ancestor as? UIScrollView)
                scroll.setContentOffset(CGPoint(x: 0, y: 180), animated: false)
                host.view.layoutIfNeeded()
                XCTAssertEqual(try frame("header").minY, header.minY, accuracy: 1)
                XCTAssertLessThan(try frame("body").minY, row.minY - 100)
                let image = UIGraphicsImageRenderer(bounds: host.view.bounds).image { _ in
                    host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
                }
                let attachment = XCTAttachment(image: image)
                attachment.name = "IOS07-\(Int(width))-\(material.rawValue)-\(opacity)"
                attachment.lifetime = .keepAlways
                add(attachment)
                surfaces.append(try XCTUnwrap(image.pngData()))
            }
            XCTAssertNotEqual(surfaces[0], surfaces[1])
            XCTAssertNotEqual(surfaces[0], surfaces[2])
        }
    }

    @MainActor
    private func view(in root: UIView, withID id: String) -> UIView? {
        if root.accessibilityIdentifier == id { return root }
        for child in root.subviews {
            if let match = view(in: child, withID: id) { return match }
        }
        return nil
    }

    private struct Marker: UIViewRepresentable {
        let id: String

        func makeUIView(context: Context) -> UIView {
            let view = UIView()
            view.accessibilityIdentifier = id
            return view
        }

        func updateUIView(_ uiView: UIView, context: Context) {}
    }
}
