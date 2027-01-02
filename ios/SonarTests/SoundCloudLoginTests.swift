import SwiftUI
import WebKit
import XCTest
@testable import Sonar

@MainActor
final class SoundCloudLoginTests: XCTestCase {
    @MainActor @Observable final class LoginState {
        var presented = false
        var dismissals = 0
        let keyboard = RootKeyboard()
    }

    private struct Host: View {
        @Bindable var state: LoginState

        var body: some View {
            Color.clear.soundCloudLogin(isPresented: $state.presented, onDismiss: { state.dismissals += 1 }) {
                // Настоящий WebKit с пустой страницей и временным хранилищем, без сети и учётной записи.
                CookieLoginSheet(title: "SoundCloud", url: URL(string: "about:blank")!,
                                 cookie: "fixture", domain: SoundCloudWebStore.domain) { _ in
                    XCTFail("Пустая страница не должна завершать вход")
                }
            }
            .environment(state.keyboard)
        }
    }

    private func webView(in view: UIView) -> WKWebView? {
        if let web = view as? WKWebView { return web }
        for child in view.subviews {
            if let web = webView(in: child) { return web }
        }
        return nil
    }

    private func waitUntil(timeout: Duration = .seconds(5), file: StaticString = #filePath,
                           line: UInt = #line, _ ready: () -> Bool) async throws {
        let clock = ContinuousClock()
        let deadline = clock.now + timeout
        while clock.now < deadline {
            if ready() { return }
            try await Task.sleep(for: .milliseconds(20))
        }
        XCTAssertTrue(ready(), file: file, line: line)
    }

    func testKeyboardFocusAndReopenWithoutSheetLayout() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.keyWindow
        let window = UIWindow(windowScene: scene)
        let state = LoginState()
        let host = UIHostingController(rootView: Host(state: state))
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer {
            window.isHidden = true
            previous?.makeKey()
        }

        for attempt in 1...2 {
            state.presented = true
            // Холодный запуск процесса WebKit на раннере иногда занимает больше пяти секунд.
            try await waitUntil(timeout: .seconds(15)) {
                guard let login = host.presentedViewController, !login.isBeingPresented,
                      let web = webView(in: login.view) else { return false }
                return web.url != nil && !web.isLoading
            }
            XCTAssertTrue(state.keyboard.covered)
            state.keyboard.setVisible(true)
            XCTAssertFalse(state.keyboard.visible)
            let login = try XCTUnwrap(host.presentedViewController)
            // В 1492 именно пересчёт UISheetPresentationController на смене клавиатуры удерживал главный поток.
            XCTAssertFalse(login.presentationController is UISheetPresentationController)
            let page = try XCTUnwrap(webView(in: login.view))
            let web = attempt == 1 ? page : try await openPopup(from: page)
            let initialHeight = web.bounds.height
            XCTAssertGreaterThan(initialHeight, 0)
            _ = try await web.evaluateJavaScript("""
                document.body.innerHTML = '<input type="email"><input type="password">';
                """)
            for type in ["email", "password", "email"] {
                let focused = try await web.evaluateJavaScript("""
                    document.querySelector('input[type="\(type)"]').focus();
                    document.activeElement.type
                    """) as? String
                XCTAssertEqual(focused, type)
                window.layoutIfNeeded()
                XCTAssertEqual(web.bounds.height, initialHeight, accuracy: 1)
            }
            if web !== page {
                _ = try await page.evaluateJavaScript("window.panel.close(); true")
                try await waitUntil { web.superview == nil }
                XCTAssertFalse(page.accessibilityElementsHidden)
                XCTAssertTrue(page.isUserInteractionEnabled)
            }
            state.presented = false
            try await waitUntil { state.dismissals >= attempt && host.presentedViewController == nil }
            XCTAssertEqual(state.dismissals, attempt)
            XCTAssertFalse(state.keyboard.covered)
            state.keyboard.setVisible(true)
            XCTAssertTrue(state.keyboard.visible)
            state.keyboard.setVisible(false)
        }
    }

    func testFeedChecksOnceThenOffersRetryAndStopsOnCancel() async throws {
        let state = SoundCloudLoginFeedback()
        var checks = 0
        state.check = { checks += 1 }
        let feed = URL(string: "https://m.soundcloud.com/discover")
        for page in ["https://soundcloud.com/signin", "https://example.org/", "about:blank"] {
            state.update(url: URL(string: page), popup: false)
        }
        state.update(url: feed, popup: true)
        XCTAssertEqual(checks, 0)
        state.update(url: feed, popup: false)
        state.update(url: feed, popup: false)
        XCTAssertEqual(checks, 1)
        XCTAssertFalse(state.showRetry)
        try await waitUntil { state.showRetry }
        XCTAssertEqual(checks, 2)
        state.retry()
        XCTAssertTrue(state.checking)
        XCTAssertTrue(state.showRetry)
        state.retry()
        XCTAssertEqual(checks, 3)
        state.stop()
        XCTAssertFalse(state.checking)
        state.retry()
        XCTAssertFalse(state.showRetry)
        XCTAssertNil(state.check)
        XCTAssertEqual(checks, 3)
    }

    func testSamePageNavigationOffersRetryWithoutConfirmingLogin() async throws {
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let previous = scene.keyWindow
        let window = UIWindow(windowScene: scene)
        let state = LoginState()
        let host = UIHostingController(rootView: Host(state: state))
        window.rootViewController = host
        window.makeKeyAndVisible()
        defer {
            window.isHidden = true
            previous?.makeKey()
        }
        state.presented = true
        try await waitUntil(timeout: .seconds(15)) {
            guard let login = host.presentedViewController, !login.isBeingPresented,
                  let page = webView(in: login.view) else { return false }
            return page.url != nil && !page.isLoading
        }
        let login = try XCTUnwrap(host.presentedViewController)
        let page = try XCTUnwrap(webView(in: login.view))
        // Локальная страница без запросов и аккаунта. Навигация внутри документа не вызывает didFinish.
        page.loadHTMLString("<html><body>test</body></html>", baseURL: URL(string: "https://m.soundcloud.com/signin"))
        try await waitUntil { page.url?.path == "/signin" && !page.isLoading }
        let height = page.bounds.height
        _ = try await page.evaluateJavaScript("history.pushState({}, '', '/'); true")
        try await waitUntil { page.bounds.height < height - 40 }
        XCTAssertTrue(state.presented)
        _ = try await page.evaluateJavaScript("history.replaceState({}, '', '/signin'); true")
        try await waitUntil { abs(page.bounds.height - height) < 1 }
        state.presented = false
        try await waitUntil { state.dismissals == 1 }
    }

    /// При входе через провайдера его поля должны быть поверх основной страницы и доступны для касаний.
    private func openPopup(from page: WKWebView) async throws -> WKWebView {
        _ = try await page.evaluateJavaScript("window.panel = window.open('about:blank'); true")
        let host = try XCTUnwrap(page.superview)
        try await waitUntil {
            guard let popup = host.subviews.last as? WKWebView, popup !== page else { return false }
            return !popup.isLoading && popup.url != nil
        }
        let popup = try XCTUnwrap(host.subviews.last as? WKWebView)
        XCTAssertFalse(popup === page)
        XCTAssertTrue(page.accessibilityElementsHidden)
        XCTAssertFalse(page.isUserInteractionEnabled)
        XCTAssertEqual(popup.frame, page.frame)
        return popup
    }
}
