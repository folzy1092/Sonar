import SwiftUI
import UIKit
import XCTest
@testable import Sonar

/// MPL-04. Проверяем маршрут приложения без загрузки сервисного списка и записи в медиатеку.
final class PlaylistToolbarRouteTests: XCTestCase {
    @MainActor
    func testPlaylistRoutesScrollUnderControlsButStartBelowThem() throws {
        let dir = tempDirectory()
        defer { try? FileManager.default.removeItem(at: dir) }
        let library = LibraryStore(file: dir.appendingPathComponent("library.json"))
        library.applySynced(liked: (1...60).map { makeTrack("sc:\($0)", "Sonar") })
        // Неизвестный тип списка останавливается в MusicCore до запроса к провайдеру.
        let service = ServicePlaylist(ref: "local:mpl04", title: String(repeating: "Новое для тебя ", count: 6),
                                      owner: "Sonar", coverURL: nil, trackCount: 0)
        let scope = try XCTUnwrap(RemoteLibraryScope.capture(soundCloud: false))
        let routes: [Route] = [
            .homeMix(.discoveries), .liked, .downloaded, .recent,
            .sonarPlaylist(id: "mpl04"), .smartPlaylist(id: "mpl04"), .playlist(service, scope: scope),
        ]
        for route in routes {
            let page = RouteScreen(route: route)
                .environment(ChromeState())
                .environment(Router())
                .environment(PlaylistMenuPresenter())
                .environment(SettingsStore.shared)
                .environment(PlaybackEngine.shared)
                .environment(library)
                .environment(OfflineMode.shared)
            let host = UIHostingController(rootView: page)
            let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 320, height: 568))
            window.rootViewController = host
            host.additionalSafeAreaInsets.top = 48
            window.isHidden = false
            defer { window.isHidden = true }
            window.layoutIfNeeded()
            host.view.layoutIfNeeded()

            let scroll = try XCTUnwrap(firstScroll(in: host.view), "\(route)")
            let safeTop = host.view.convert(host.view.safeAreaLayoutGuide.layoutFrame, to: window).minY
            let side = ListenCapsuleMetrics.circleSide
            let buttonY = safeTop + 8 + side / 2
            let viewport = scroll.convert(scroll.bounds, to: window)
            XCTAssertLessThanOrEqual(viewport.minY, safeTop + 1, "\(route)")
            XCTAssertGreaterThanOrEqual(scroll.convert(CGPoint.zero, to: window).y, buttonY + side / 2, "\(route)")

            // В офлайне тестовые треки без локального файла отфильтрованы.
            if route == .liked, !OfflineMode.shared.isOn {
                // У системного списка между «Назад» и поиском вместо заголовка свободное место.
                let gap = CGPoint(x: Theme.gutter + side + 16, y: buttonY)
                let start = scroll.contentOffset.y
                let distance = 3 * viewport.height
                XCTAssertGreaterThan(scroll.contentSize.height, distance + viewport.height)
                for delta in [distance, 0] {
                    scroll.setContentOffset(CGPoint(x: 0, y: start + delta), animated: false)
                    window.layoutIfNeeded()
                    let hit = try XCTUnwrap(window.hitTest(gap, with: nil))
                    XCTAssertTrue(hit.isDescendant(of: scroll), "Промежуток должен пропускать касания к списку")
                }
            }
        }
    }

    @MainActor
    private func firstScroll(in view: UIView) -> UIScrollView? {
        if let scroll = view as? UIScrollView { return scroll }
        for child in view.subviews {
            if let scroll = firstScroll(in: child) { return scroll }
        }
        return nil
    }
}
