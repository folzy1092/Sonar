// Android-зеркало: android/app/src/main/java/com/folzy/sonar/features/settings/SoundCloudLogin.kt (+ ServicesModel.kt, `SoundCloudSilent`) — менять в обоих местах.
import SwiftUI
import UIKit
import WebKit

/// Плашка «Войди в SoundCloud заново» (docs/POLISH_PROMPT.md п. 8): ядро не смогло починить ключи
/// (`SoundCloudRepair.reloginNeeded`) — показываем одну плашку сверху, по кнопке — окно входа SoundCloud.
@MainActor @Observable
final class SoundCloudRelogin {
    static let shared = SoundCloudRelogin()

    /// Плашка видна.
    private(set) var needed = false
    /// Окно входа открыто.
    var signingIn = false
    /// Токен, который SoundCloud больше не принимает, — окно входа его не возьмёт.
    private(set) var staleToken: String?
    @ObservationIgnored private var signInEpoch: UUID?

    @ObservationIgnored private var observer: (any NSObjectProtocol)?
    @ObservationIgnored private var servicesObserver: (any NSObjectProtocol)?

    private init() {}

    /// Ядру — тихий вход, приложению — плашка. Зовётся один раз при запуске.
    func start() async {
        await MusicCore.shared.setSoundCloudRelogin({ old in
            await SoundCloudSilentLogin.run(ignore: old)
        }, ready: {
            await MainActor.run { UIApplication.shared.applicationState == .active }
        })
        guard observer == nil else { return }
        observer = NotificationCenter.default.addObserver(forName: SoundCloudRepair.reloginNeeded, object: nil,
                                                          queue: .main) { _ in
            MainActor.assumeIsolated { SoundCloudRelogin.shared.show() }
        }
        servicesObserver = NotificationCenter.default.addObserver(forName: .servicesChanged, object: nil, queue: .main) { _ in
            MainActor.assumeIsolated {
                Task {
                    let epoch = MusicCore.shared.soundCloudSessionEpoch()
                    let needs = await MusicCore.shared.soundCloudShouldShowWarning()
                    guard epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                    if !needs { SoundCloudRelogin.shared.dismiss() }
                }
            }
        }
        if await MusicCore.shared.soundCloudShouldShowWarning() { show() }
    }

    private func show() {
        Task {
            let epoch = MusicCore.shared.soundCloudSessionEpoch()
            guard await MusicCore.shared.soundCloudShouldShowWarning() else { return }
            let token = await MusicCore.shared.soundCloudToken()
            guard epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
            staleToken = token
            withAnimation(Motion.spring) { needed = true }
        }
    }

    func dismiss() {
        withAnimation(Motion.spring) { needed = false }
    }

    func signIn() {
        dismiss()
        guard !OfflineFlag.isOn else { return }
        signInEpoch = MusicCore.shared.soundCloudSessionEpoch()
        signingIn = true
    }

    /// «Войти заново» со страницы, собранной из сохранённого (PACK_3 §2.5), — окно входа сразу, без плашки.
    func signInNow() {
        Task {
            let epoch = MusicCore.shared.soundCloudSessionEpoch()
            let token = await MusicCore.shared.soundCloudToken()
            guard epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
            staleToken = token
            signIn()
        }
    }

    /// Окно входа отдало новый `oauth_token`: свежий публичный client_id + токен → подключение.
    func connect(token: String, router: Router) {
        signingIn = false
        let epoch = signInEpoch
        signInEpoch = nil
        Task {
            do {
                guard epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                let id = try await SoundCloud.publicClientId()
                guard epoch == MusicCore.shared.soundCloudSessionEpoch() else { return }
                _ = try await MusicCore.shared.connectSoundCloud(SoundCloudCreds(clientId: id, oauthToken: token))
                CrashLog.note("SoundCloud: вход заново по плашке — подключено")
                router.say(t("SoundCloud снова подключён"))
            } catch {
                router.say(error.localizedDescription)
            }
        }
    }
}

/// Тихий вход: скрытое окно soundcloud.com на постоянном хранилище входа (`SoundCloudWebStore`). Если
/// SoundCloud ещё помнит сессию, сайт сам ставит свежую cookie `oauth_token` — забираем её.
@MainActor
enum SoundCloudSilentLogin {
    private static let wait: Duration = .seconds(20)
    private static let poll: Duration = .seconds(1)

    /// Антибот SoundCloud (DataDome) рисует «Проверку устройства» во фрейме с этого хоста — как ПК `DEVICE_CHECK_JS`.
    private static let deviceCheckJS = #"document.querySelector('[src*="captcha-delivery.com"]') !== null"#

    static func run(ignore: String?) async -> SoundCloudRepair.Silent {
        // WKWebView ходит мимо сторожа URLSession — в офлайне не открываем вовсе
        guard !OfflineFlag.isOn else { return .windowFailed }
        // вне окна WebKit может не выполнять скрипты страницы — без окна приложения вход не выйдет
        guard let window = keyWindow() else { return .windowFailed }
        let store = SoundCloudWebStore.shared
        let config = WKWebViewConfiguration()
        config.websiteDataStore = store
        // во весь экран под содержимым и почти прозрачное (IOS_COMPACT Э9): окно 1×1 с alpha 0 WebKit считает невидимым
        // и придерживает скрипты страницы — сайт не успевал обновить cookie за 20 с
        let view = WKWebView(frame: window.bounds, configuration: config)
        view.customUserAgent = HTTP.browserAgent
        view.alpha = 0.01
        view.isUserInteractionEnabled = false
        window.insertSubview(view, at: 0)
        defer {
            view.stopLoading()
            view.removeFromSuperview()
        }
        view.load(URLRequest(url: URL(string: "https://soundcloud.com/")!))
        var fresh: String?
        var deviceCheck = false
        var seenSame = false
        let deadline = ContinuousClock.now + wait
        while ContinuousClock.now < deadline {
            if let token = await SoundCloudWebStore.token(in: store, ignore: ignore) {
                fresh = token
                break
            }
            if let ignore, await SoundCloudWebStore.token(in: store, ignore: nil) == ignore { seenSame = true }
            // «Проверку устройства» скрыто не пройти, но сразу не сдаёмся: иногда она уходит сама
            if !deviceCheck, (try? await view.evaluateJavaScript(deviceCheckJS)) as? Bool == true { deviceCheck = true }
            try? await Task.sleep(for: poll)
        }
        return SoundCloudRepair.Silent.outcome(fresh: fresh, deviceCheck: deviceCheck, seenSame: seenSame)
    }

    private static func keyWindow() -> UIWindow? {
        UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap(\.windows)
            .first { $0.isKeyWindow }
    }
}

extension SoundCloudWebStore {
    /// «Отключить» SoundCloud — забываем и вход на сайте, иначе следующее окно входа сразу возьмёт его.
    static func forget() async {
        await shared.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
    }
}

/// Сама плашка — сверху, закрывается только кнопкой.
struct SoundCloudReloginBanner: View {
    let relogin: SoundCloudRelogin

    var body: some View {
        HStack(spacing: 12) {
            Text(t("SoundCloud: обновление библиотеки приостановлено"))
                .sonarFont(.small, weight: .medium)
                .foregroundStyle(Theme.text)
                .lineLimit(2)
            Spacer(minLength: 4)
            Button(t("Войти заново")) { relogin.signIn() }
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.accent)
                .buttonStyle(PressableStyle(scale: 0.95))
            Button { relogin.dismiss() } label: {
                SonarIcon(.close, size: 16)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(width: 28, height: 28)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PressableStyle(scale: 0.9))
            .accessibilityLabel(t("Закрыть"))
        }
        .padding(.leading, 16)
        .padding(.trailing, 8)
        .padding(.vertical, 8)
        .background(.ultraThinMaterial, in: Capsule())
        .overlay(Capsule().strokeBorder(Theme.line))
    }
}
