import SwiftUI
import UIKit
import XCTest
@testable import Sonar

final class TimelineTouchSurfaceTests: XCTestCase {
    @MainActor
    func testRealSliderAttachesOneRecognizerAtItsRenderedWidth() throws {
        for style in SliderStyle.allCases {
            let slider = PlayerSlider(style: style, fraction: 0.5, playing: false, touch: .init(
                playback: { .init(key: .init(ref: "song", generation: 1), position: 60, duration: 120) },
                preview: { _ in XCTFail("Layout must not preview") },
                seek: { _, _ in XCTFail("Layout must not seek") }
            ))
            let host = UIHostingController(rootView: slider.frame(width: 240))
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 393, height: 720))
            window.rootViewController = host
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()

            let views = surfaces(in: host.view)
            XCTAssertEqual(views.count, 1)
            let surface = try XCTUnwrap(views.first)
            XCTAssertEqual(surface.bounds.width, 240, accuracy: 1)
            XCTAssertGreaterThan(surface.bounds.height, 0)
            XCTAssertFalse(surface.isAccessibilityElement)
        }
    }

    @MainActor
    private func surfaces(in root: UIView) -> [UIView] {
        let own = root.gestureRecognizers?.contains { $0 is TimelineTouchRecognizer } == true ? [root] : []
        return own + root.subviews.flatMap { surfaces(in: $0) }
    }
}
