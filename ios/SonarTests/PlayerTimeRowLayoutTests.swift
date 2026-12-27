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
            let host = UIHostingController(rootView: footer)
            let size = host.sizeThatFits(in: CGSize(width: width, height: 300))
            XCTAssertGreaterThan(size.width, 23)
            XCTAssertLessThanOrEqual(size.width, width + 1)
            XCTAssertGreaterThanOrEqual(size.height, 44)
            XCTAssertLessThanOrEqual(size.height, 52)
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
