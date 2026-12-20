import SwiftUI
import UIKit
import XCTest
@testable import Sonar

/// У глубоко прокрученного списка проверяем координаты окна, не вычисленные константы.
final class PlaylistToolbarTests: XCTestCase {
    @MainActor
    func testScrollMovesTracksButNotToolbarOrOpenSearch() throws {
        for width in [320, 393] as [CGFloat] {
            let screen = ScrollView {
                VStack(spacing: 0) {
                    Marker(id: "track").frame(height: 52)
                    Color.clear.frame(height: 2_500)
                }
            }
            .playlistToolbar {
                HStack {
                    ForEach(["back", "search", "filter", "more"], id: \.self) { id in
                        Marker(id: id).frame(width: 50, height: 50)
                    }
                }
                Marker(id: "field").frame(height: 48)
            }

            let host = UIHostingController(rootView: screen)
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: width, height: 720))
            window.rootViewController = host
            host.additionalSafeAreaInsets.top = 48
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()

            func marker(_ id: String) throws -> UIView {
                try XCTUnwrap(view(in: host.view, withID: id), "Не отрисовался \(id)")
            }
            func frame(_ view: UIView) -> CGRect { view.convert(view.bounds, to: window) }
            let buttons = try ["back", "search", "filter", "more", "field"].map { try marker($0) }
            let track = try marker("track")
            var parent = track.superview
            while let next = parent, !(next is UIScrollView) { parent = next.superview }
            let scroll = try XCTUnwrap(parent as? UIScrollView)
            let safeTop = host.view.convert(host.view.safeAreaLayoutGuide.layoutFrame, to: window).minY
            let initial = buttons.map(frame)
            let firstY = frame(track).minY
            XCTAssertGreaterThanOrEqual(initial[0].minY, safeTop)
            XCTAssertGreaterThanOrEqual(firstY, initial[4].maxY)
            XCTAssertGreaterThan(scroll.contentSize.height, 1_000)
            let start = scroll.contentOffset.y
            for delta in [980, 420, 0] as [CGFloat] {
                scroll.setContentOffset(CGPoint(x: 0, y: start + delta), animated: false)
                scroll.layoutIfNeeded()
                XCTAssertEqual(frame(track).minY, firstY - delta, accuracy: 1)
                for (button, original) in zip(buttons, initial) {
                    XCTAssertEqual(frame(button), original, "Панель не должна двигаться со строками")
                    XCTAssertFalse(button.isDescendant(of: scroll))
                    XCTAssertTrue(window.bounds.contains(original))
                }
            }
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
