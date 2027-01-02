import SwiftUI
import UIKit
import WebKit

/// Вход в сервис обычной страницей сайта внутри Sonar (как `login.rs` на ПК): после входа сайт ставит
/// cookie — забираем её и закрываем окно. Так входим в SoundCloud (`oauth_token`) и Spotify (`sp_dc`):
/// своего OAuth-приложения с адресом возврата у них нет. Значение cookie никуда, кроме `done`, не уходит.
/// Хранилище: у Spotify — временное (не путается со старым входом); у SoundCloud — постоянное своё
/// (`SoundCloudWebStore`), чтобы при 401 скрытое окно тихо взяло свежий `oauth_token` (п. 8 POLISH_PROMPT).
struct CookieLoginSheet: View {
    /// Заголовок уже переведён (`t(...)`).
    let title: String
    let url: URL
    /// Имя cookie и домен, на котором её ждём (`soundcloud.com`, `spotify.com`).
    let cookie: String
    let domain: String
    /// Постоянное хранилище входа — nil: временное.
    var store: WKWebsiteDataStore? = nil
    /// Старое значение cookie (устаревший вход) — его не принимаем, ждём новое.
    var ignore: String? = nil
    let done: @MainActor (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var feedback = SoundCloudLoginFeedback()

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text(title)
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.text)
                Spacer()
                Button(t("Отмена")) { dismiss() }
                    .foregroundStyle(Theme.accent)
            }
            .padding(.horizontal, 18)
            .frame(height: 52)
            if feedback.showRetry {
                VStack(alignment: .leading, spacing: 4) {
                    Text(t("Sonar пока не подтвердил вход в SoundCloud."))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.text)
                    Button(t(feedback.checking ? "Проверяю…" : "Проверить вход")) { feedback.retry() }
                        .disabled(feedback.checking)
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(Theme.accent)
                        .frame(minHeight: 44)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 18)
            }
            CookieLoginWebView(url: url, cookie: cookie, domain: domain, store: store, ignore: ignore,
                               feedback: feedback, done: done)
        }
        .background(Theme.background.ignoresSafeArea())
    }
}

extension View {
    /// При смене поля WebKit системный лист пересчитывал высоту вместе с экраном под ним
    /// и блокировал ввод. В обоих сценариях входа прокруткой к полю управляет сам WebKit.
    func soundCloudLogin<Login: View>(isPresented: Binding<Bool>, onDismiss: (() -> Void)? = nil,
                                      @ViewBuilder content: @escaping () -> Login) -> some View {
        modifier(SoundCloudLoginPresentation(isPresented: isPresented, onDismiss: onDismiss, login: content))
    }
}

private struct SoundCloudLoginPresentation<Login: View>: ViewModifier {
    @Binding var isPresented: Bool
    let onDismiss: (() -> Void)?
    let login: () -> Login
    @Environment(RootKeyboard.self) private var keyboard: RootKeyboard?

    func body(content: Content) -> some View {
        content.fullScreenCover(isPresented: $isPresented, onDismiss: {
            // В момент onDismiss дочерняя страница ещё может не получить onDisappear.
            keyboard?.setCovered(false)
            onDismiss?()
        }) {
            login()
                .ignoresSafeArea(.keyboard, edges: .bottom)
                .onAppear { keyboard?.setCovered(true) }
        }
    }
}

/// Вход в SoundCloud: cookie `oauth_token` с soundcloud.com.
struct SoundCloudLoginSheet: View {
    /// Токен, который SoundCloud уже не принимает (вход заново по плашке).
    var ignore: String? = nil
    let done: @MainActor (String) -> Void

    var body: some View {
        CookieLoginSheet(title: t("Вход в SoundCloud"), url: URL(string: "https://soundcloud.com/signin")!,
                         cookie: SoundCloudWebStore.cookie, domain: SoundCloudWebStore.domain,
                         store: SoundCloudWebStore.shared, ignore: ignore, done: done)
    }
}

/// Постоянное хранилище страниц входа SoundCloud — одно на окно входа и скрытый тихий вход.
@MainActor
enum SoundCloudWebStore {
    static let cookie = "oauth_token"
    static let domain = "soundcloud.com"
    /// Своё хранилище (не общее с другими сервисами), id постоянный — переживает перезапуск.
    static let shared = WKWebsiteDataStore(forIdentifier: UUID(uuidString: "6F1C2E8A-5B0D-4C3E-9A7F-2D41B8C6E903")!)

    /// Свежая cookie входа, если она не `ignore`.
    static func token(in store: WKWebsiteDataStore, ignore: String?) async -> String? {
        let cookies = await store.httpCookieStore.allCookies()
        return cookies.first {
            $0.name == cookie && $0.domain.hasSuffix(domain) && !$0.value.isEmpty && $0.value != ignore
        }?.value
    }
}

/// Мобильный сайт может открыть ленту через history.pushState без новой загрузки.
/// Адрес нужен только для повторной проверки. Сам по себе он не завершает вход.
@MainActor @Observable
final class SoundCloudLoginFeedback {
    private(set) var showRetry = false
    private(set) var checking = false
    @ObservationIgnored var check: (() -> Void)?
    @ObservationIgnored private var pending: Task<Void, Never>?
    @ObservationIgnored private var onFeed = false

    func update(url: URL?, popup: Bool) {
        let feed = !popup && url?.scheme == "https"
            && ["soundcloud.com", "www.soundcloud.com", "m.soundcloud.com"].contains(url?.host?.lowercased() ?? "")
            && ["", "/", "/discover", "/feed", "/stream", "/you/library"].contains(url?.path ?? "")
        guard feed != onFeed else { return }
        onFeed = feed
        pending?.cancel()
        checking = false
        showRetry = false
        if feed { retry() }
    }

    func retry() {
        guard onFeed, !checking, let check else { return }
        checking = true
        check()
        pending = Task { [weak self] in
            // Дать WebKit закончить переход, не опрашивая его во время ввода.
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            guard let self, self.onFeed, !Task.isCancelled else { return }
            self.check?()
            self.checking = false
            self.showRetry = true
        }
    }

    func stop() {
        pending?.cancel()
        check = nil
        onFeed = false
        checking = false
        showRetry = false
    }
}

private struct CookieLoginWebView: UIViewRepresentable {
    let url: URL
    let cookie: String
    let domain: String
    let store: WKWebsiteDataStore?
    let ignore: String?
    let feedback: SoundCloudLoginFeedback
    let done: @MainActor (String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(cookie: cookie, domain: domain, ignore: ignore, done: done) }

    func makeUIView(context: Context) -> UIView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = store ?? .nonPersistent()
        // Google / Apple / Facebook открывают вход всплывающим окном — разрешаем
        config.preferences.javaScriptCanOpenWindowsAutomatically = true
        // Общий контейнер позволяет отключать ввод и доступность на нижней странице
        // на время показа окна провайдера, сохраняя интерактивность его полей.
        let host = UIView()
        let view = WKWebView(frame: host.bounds, configuration: config)
        view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        host.addSubview(view)
        // мобильный Safari: со «встроенным браузером» Google и Apple вход иногда не пускают
        view.customUserAgent = HTTP.browserAgent
        view.navigationDelegate = context.coordinator
        view.uiDelegate = context.coordinator
        context.coordinator.start(view, feedback: feedback)
        view.load(URLRequest(url: url))
        return host
    }

    func updateUIView(_ view: UIView, context: Context) {}

    static func dismantleUIView(_ view: UIView, coordinator: Coordinator) {
        coordinator.stop()
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate, WKHTTPCookieStoreObserver {
        let cookie: String
        let domain: String
        let ignore: String?
        let done: @MainActor (String) -> Void
        /// Всплывающее окно входа (Google / Apple / Facebook) — поверх страницы сервиса.
        private var popup: WKWebView?
        private var observedStore: WKHTTPCookieStore?
        private var pageObservation: NSKeyValueObservation?
        private var feedback: SoundCloudLoginFeedback?
        private var timer: Timer?
        private weak var view: WKWebView?
        private var finished = false

        init(cookie: String, domain: String, ignore: String?, done: @escaping @MainActor (String) -> Void) {
            self.cookie = cookie
            self.domain = domain
            self.ignore = ignore
            self.done = done
        }

        /// Основная страница SoundCloud и окно Apple используют общее хранилище.
        /// Пока пользователь печатает, не опрашиваем WebKit по таймеру.
        func start(_ view: WKWebView, feedback: SoundCloudLoginFeedback) {
            self.view = view
            if domain == SoundCloudWebStore.domain {
                observedStore = view.configuration.websiteDataStore.httpCookieStore
                observedStore?.add(self)
                self.feedback = feedback
                feedback.check = { [weak self] in self?.check() }
                pageObservation = view.observe(\.url) { [weak self] _, _ in
                    Task { @MainActor [weak self] in self?.pageChanged() }
                }
                return
            }
            timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.check() }
            }
        }

        private func pageChanged() {
            guard !finished else { return }
            feedback?.update(url: view?.url, popup: popup != nil)
        }

        nonisolated func cookiesDidChange(in cookieStore: WKHTTPCookieStore) {
            Task { @MainActor [weak self] in self?.check() }
        }

        func stop() {
            finished = true
            pageObservation?.invalidate()
            pageObservation = nil
            feedback?.stop()
            feedback = nil
            observedStore?.remove(self)
            observedStore = nil
            timer?.invalidate()
            timer = nil
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            check()
        }

        /// window.open → своё окно поверх: та же конфигурация (общие cookie), закроется само по window.close.
        func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                     for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
            guard !finished, let view, let host = view.superview else { return nil }
            let child = WKWebView(frame: host.bounds, configuration: configuration)
            child.customUserAgent = webView.customUserAgent
            child.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            child.navigationDelegate = self
            child.uiDelegate = self
            view.endEditing(true)
            view.accessibilityElementsHidden = true
            view.isUserInteractionEnabled = false
            popup?.removeFromSuperview()
            host.addSubview(child)
            popup = child
            pageChanged()
            return child
        }

        func webViewDidClose(_ webView: WKWebView) {
            guard webView === popup else { return }
            webView.removeFromSuperview()
            popup = nil
            pageChanged()
            view?.isUserInteractionEnabled = true
            view?.accessibilityElementsHidden = false
            check()
        }

        private func check() {
            guard !finished, let store = view?.configuration.websiteDataStore.httpCookieStore else { return }
            let name = cookie
            let domain = domain
            let ignore = ignore
            store.getAllCookies { [weak self] cookies in
                let value = cookies.first {
                    $0.name == name && $0.domain.hasSuffix(domain) && !$0.value.isEmpty && $0.value != ignore
                }?.value
                guard let value else { return }
                MainActor.assumeIsolated {
                    guard let self, !self.finished else { return }
                    self.stop()
                    self.done(value)
                }
            }
        }
    }
}
