// Android-зеркало: android/app/src/main/java/com/folzy/sonar/features/settings/ServicesScreen.kt (+ ServiceCards.kt, ServicesController.kt) — менять в обоих местах.
import UserNotifications
import SwiftUI
import UIKit

/// Сервисы (`pc/Screenshot_12, 13`, как Windows «Сервисы»): SoundCloud — client_id и OAuth-токен
/// (без своих ключей поиск и открытые треки идут на публичном client_id с сайта), Яндекс Музыка —
/// токен `y0_…`, YouTube Music — вход Google или cookie music.youtube.com, Spotify — `sp_dc` (`SpotifyServiceSection`,
/// только метаданные). Ключи — только в Keychain этого iPhone. VK Музыка убрана 2026-11-25 — остаётся только плашка.
struct ServicesView: View {
    /// Только один сервис (Профиль → SoundCloud / Яндекс Музыка / YouTube Music — каждый на свой экран);
    /// nil — все.
    var only: Service?
    @AppStorage("service.yandex.censor_tracks") private var censorTracks = false
    @State private var status = MusicCore.Status()
    private enum CatalogStatus { case pending, guest, offline, failed, loaded(CatalogCapabilitySnapshot) }
    @State private var catalogStatus: CatalogStatus = .pending
    @State private var catalogScope: RemoteLibraryScope?
    @State private var catalogImport: ImportRequest?
    @State private var clientId = ""
    @State private var oauth = ""
    @State private var yandexToken = ""
    @State private var youTubeCookie = ""
    @State private var busy: Service?
    @State private var error: String?
    /// Вход в Яндекс по коду: код на экране, пока ждём подтверждения на ya.ru/device.
    @State private var deviceCode: YandexLogin.DeviceCode?
    @State private var login: Task<Void, Never>?
    @State private var showSoundCloudLogin = false
    @State private var soundCloudChange: FirstArtistsStore.ServiceChange?
    /// SoundCloud отверг сохранённый вход — вместо «Подключено» «Вход устарел» и «Войти заново».
    @State private var soundCloudStale = false
    @State private var soundCloudPending = false
    /// Токен, который SoundCloud уже не принимает, — окно входа его не возьмёт.
    @State private var staleToken: String?
    @State private var showYouTubeLogin = false
    @State private var youTubeChange: FirstArtistsStore.ServiceChange?
    @Environment(OfflineMode.self) private var offline
    @Environment(LibraryStore.self) private var library
    @Environment(\.openURL) private var openURL

    var body: some View {
        SettingsScreen(title: only?.title ?? "Сервисы") {
            // окна входа (WKWebView) идут в сеть мимо сторожа — в офлайне сервисы не трогаем
            if offline.isOn {
                HintCard(icon: .cloudOff, text: t("Сервисы подключаются только с сетью."))
                    .cascade(0)
            }
            // VK убран (2026-11-25): плашку видят те, у кого в Любимых остались его треки — им и важно, куда они делись
            if only == nil, RetiredIntegrations.hasRetiredTracks(library.likedRefs) {
                HintCard(icon: .info, text: t("VK Музыка убрана из Sonar: после лимитов VK вход больше не проходит. Треки VK, что уже в медиатеке, играют через резервный сервис."))
                    .cascade(0)
            }
            Group {
            if only == nil || only == .soundcloud {
            let manualHint = "Без своих ключей поиск и открытые треки работают на публичном client_id с сайта. OAuth-токен нужен для лайков, плейлистов и закрытых треков."
            SettingsSection(title: VisualBeta.enabled && only != nil ? nil : "SoundCloud", footer: status.soundCloud == nil ? (VisualBeta.enabled ? t("Войди, чтобы видеть свои лайки и плейлисты.") : manualHint) : nil) {
                if let account = status.soundCloud {
                    connected(.soundcloud, account, stale: soundCloudStale)
                    if soundCloudPending && !soundCloudStale {
                        HintCard(icon: .info, text: t("SoundCloud: обновление библиотеки приостановлено"))
                    }
                    if soundCloudStale || soundCloudPending {
                        RowDivider()
                        Button {
                            error = nil
                            Task {
                                staleToken = await MusicCore.shared.soundCloudToken()
                                startWebLogin(.soundcloud)
                            }
                        } label: {
                            Text(t("Войти заново"))
                                .sonarFont(.body, weight: .semibold)
                                .foregroundStyle(Theme.accent)
                                .frame(maxWidth: .infinity, minHeight: 52)
                        }
                        .disabled(busy != nil)
                        .transition(.opacity)
                    }
                } else {
                    Button { error = nil; startWebLogin(.soundcloud) } label: {
                        Label("Войти в SoundCloud", systemImage: "person.badge.key")
                            .sonarFont(.body, weight: .semibold)
                            .foregroundStyle(Theme.accent)
                            .frame(maxWidth: .infinity, minHeight: 52)
                    }
                    .disabled(busy != nil)
                    RowDivider()
                    ManualServiceOptions(hint: manualHint) {
                        field("client_id", text: $clientId)
                        RowDivider()
                        field("OAuth-токен (необязательно)", text: $oauth, secure: true)
                        RowDivider()
                        connectButton(.soundcloud, enabled: clientId.count >= 20) {
                            try await MusicCore.shared.connectSoundCloud(SoundCloudCreds(clientId: clientId, oauthToken: oauth))
                        }
                    }
                }
            }
            .cascade(0)
            }

            if only == nil || only == .yandex {
            let manualHint = "«Войти через Яндекс» покажет код и откроет ya.ru/device. Подтверди вход там, Sonar заберёт токен сам. Или вставь токен y0_… вручную."
            SettingsSection(title: VisualBeta.enabled && only != nil ? nil : "Яндекс Музыка", footer: status.yandex == nil ? (VisualBeta.enabled ? t("Войди, чтобы видеть свои лайки и плейлисты.") : manualHint) : nil) {
                if let account = status.yandex {
                    connected(.yandex, account)
                } else if let deviceCode {
                    codeView(deviceCode)
                        .transition(.opacity.combined(with: .scale(scale: 0.98)))
                } else {
                    Button(action: startYandexLogin) {
                        Label("Войти через Яндекс", systemImage: "person.badge.key")
                            .sonarFont(.body, weight: .semibold)
                            .foregroundStyle(Theme.accent)
                            .frame(maxWidth: .infinity, minHeight: 52)
                    }
                    .disabled(busy != nil)
                    RowDivider()
                    ManualServiceOptions(hint: manualHint) {
                        field("Токен y0_…", text: $yandexToken, secure: true)
                        RowDivider()
                        connectButton(.yandex, enabled: !yandexToken.isEmpty) {
                            try await MusicCore.shared.connectYandex(token: yandexToken)
                        }
                    }
                }
                RowDivider()
                SystemToggle(icon: .info, title: t("Цензурить треки"),
                             subtitle: t("Предпочитать отмеченную чистую версию Яндекса при воспроизведении из сети."), isOn: $censorTracks)
                    .onChange(of: censorTracks) { _, _ in PlaybackEngine.shared.editionPreferenceChanged() }
            }
            .cascade(1)
            }

            if only == nil || only == .youtube {
            let manualHint = t("Без входа работают поиск, исполнители, альбомы и прослушивание. Вход нужен для «Лайков» и твоих плейлистов. Если Google не пустит во встроенный браузер, вставь cookie music.youtube.com вручную.")
            SettingsSection(title: VisualBeta.enabled && only != nil ? nil : "YouTube Music", footer: status.youtube == nil ? (VisualBeta.enabled ? t("Войди, чтобы видеть свои лайки и плейлисты.") : manualHint) : nil) {
                if let account = status.youtube {
                    connected(.youtube, account)
                } else {
                    Button { error = nil; startWebLogin(.youtube) } label: {
                        Label(t("Войти в YouTube Music"), systemImage: "person.badge.key")
                            .sonarFont(.body, weight: .semibold)
                            .foregroundStyle(Theme.accent)
                            .frame(maxWidth: .infinity, minHeight: 52)
                    }
                    .disabled(busy != nil)
                    RowDivider()
                    ManualServiceOptions(hint: manualHint) {
                        field(t("Cookie music.youtube.com"), text: $youTubeCookie, secure: true)
                        RowDivider()
                        connectButton(.youtube, enabled: !youTubeCookie.isEmpty) {
                            try await MusicCore.shared.connectYouTube(cookie: youTubeCookie)
                        }
                    }
                }
            }
            .cascade(2)
            }

            if only == nil {
                SpotifyServiceSection()
                    .cascade(4)
                catalogServices
                    .cascade(5)
            }

            if let error {
                Label(t(error), systemImage: "exclamationmark.triangle")
                    .sonarFont(.small)
                    .foregroundStyle(Theme.danger)
                    .padding(.horizontal, 4)
                    .transition(.opacity)
            }

            if only == nil {
                ServiceCheckCard()
                    .cascade(6)
            }
            }
            .disabled(offline.isOn)
            .opacity(offline.isOn ? 0.5 : 1)
        }
        .importSheet($catalogImport)
        .task(id: RemoteLibraryScope.ownerKey + ":" + String(offline.revision)) { await checkCatalogCapabilities() }
        .animation(Motion.spring, value: offline.isOn)
        .animation(Motion.spring, value: status)
        .animation(Motion.spring, value: deviceCode)
        .onDisappear { login?.cancel() }
        .animation(Motion.spring, value: error)
        .animation(Motion.spring, value: soundCloudStale)
        .task {
            status = await MusicCore.shared.status()
            guard !offline.isOn else { return }
            // «Подключено» — только если SoundCloud правда принимает вход (а не просто ключи сохранены)
            if status.soundCloud != nil, only == nil || only == .soundcloud {
                soundCloudStale = !(await MusicCore.shared.soundCloudSignedIn())
                soundCloudPending = await MusicCore.shared.soundCloudAccountRefreshPending()
                status = await MusicCore.shared.status()
            }
        }
        // вход пришёл или ушёл с другого устройства (`CredentialSync`)
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
            Task {
                status = await MusicCore.shared.status()
                soundCloudStale = await MusicCore.shared.soundCloudNeedsLogin()
                soundCloudPending = await MusicCore.shared.soundCloudAccountRefreshPending()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: SoundCloudRepair.reloginNeeded)) { _ in
            Task {
                soundCloudStale = await MusicCore.shared.soundCloudNeedsLogin()
                soundCloudPending = await MusicCore.shared.soundCloudAccountRefreshPending()
            }
        }
        .soundCloudLogin(isPresented: $showSoundCloudLogin, onDismiss: {
            FirstArtistsStore.shared.cancelServiceChange(soundCloudChange)
            soundCloudChange = nil
        }) {
            let change = soundCloudChange
            SoundCloudLoginSheet(ignore: staleToken) { token in
                guard showSoundCloudLogin, change?.serial == soundCloudChange?.serial else { return }
                soundCloudChange = nil
                showSoundCloudLogin = false
                connectSoundCloud(token: token, change: change)
            }
        }
        .sheet(isPresented: $showYouTubeLogin, onDismiss: {
            FirstArtistsStore.shared.cancelServiceChange(youTubeChange)
            youTubeChange = nil
        }) {
            let change = youTubeChange
            YouTubeLoginSheet { cookie in
                guard showYouTubeLogin, change?.serial == youTubeChange?.serial else { return }
                youTubeChange = nil
                showYouTubeLogin = false
                connectYouTube(cookie: cookie, change: change)
            }
            .presentationDragIndicator(.visible)
        }
    }

    private func startWebLogin(_ service: Service) {
        let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, service.id)
        switch service {
        case .soundcloud: soundCloudChange = change; showSoundCloudLogin = true
        case .youtube: youTubeChange = change; showYouTubeLogin = true
        case .yandex: return
        }
    }

    /// После входа в окне SoundCloud: публичный client_id с сайта + токен из cookie → подключение.
    private func connectSoundCloud(token: String, change: FirstArtistsStore.ServiceChange?) {
        busy = .soundcloud
        Task {
            defer { busy = nil }
            do {
                let id = try await SoundCloud.publicClientId()
                _ = try await MusicCore.shared.connectSoundCloud(SoundCloudCreds(clientId: id, oauthToken: token))
                FirstArtistsStore.shared.serviceEvent(change, connected: true)
                withAnimation(Motion.spring) { error = nil; soundCloudStale = false; soundCloudPending = false }
                SoundCloudRelogin.shared.dismiss()
                staleToken = nil
                status = await MusicCore.shared.status()
            } catch {
                FirstArtistsStore.shared.cancelServiceChange(change)
                withAnimation(Motion.spring) { self.error = error.localizedDescription }
            }
        }
    }

    /// После входа в окне Google: cookie music.youtube.com → проверка аккаунта → Keychain.
    private func connectYouTube(cookie: String, change: FirstArtistsStore.ServiceChange?) {
        busy = .youtube
        Task {
            defer { busy = nil }
            do {
                _ = try await MusicCore.shared.connectYouTube(cookie: cookie)
                FirstArtistsStore.shared.serviceEvent(change, connected: true)
                withAnimation(Motion.spring) { error = nil }
                status = await MusicCore.shared.status()
            } catch {
                FirstArtistsStore.shared.cancelServiceChange(change)
                withAnimation(Motion.spring) { self.error = error.localizedDescription }
            }
        }
    }

    /// Код устройства → ya.ru/device в Safari → ждём подтверждения → токен → подключение.
    private func startYandexLogin() {
        let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, .ym)
        error = nil
        busy = .yandex
        login?.cancel()
        login = Task {
            defer {
                FirstArtistsStore.shared.cancelServiceChange(change)
                busy = nil
                deviceCode = nil
            }
            do {
                let code = try await YandexLogin.start(deviceId: Self.deviceId)
                deviceCode = code
                await LoginCodeNotice.post(code.userCode)
                openURL(code.url)
                let token = try await YandexLogin.waitToken(code)
                LoginCodeNotice.clear()
                _ = try await MusicCore.shared.connectYandex(token: token)
                FirstArtistsStore.shared.serviceEvent(change, connected: true)
                status = await MusicCore.shared.status()
            } catch is CancellationError {
            } catch {
                self.error = error.localizedDescription
            }
        }
    }

    /// Постоянный id этого iPhone для входа по коду (Яндекс показывает его в списке устройств).
    private static var deviceId: String {
        let key = "sonar.device_id"
        if let id = UserDefaults.standard.string(forKey: key) { return id }
        let id = UUID().uuidString.lowercased()
        UserDefaults.standard.set(id, forKey: key)
        return id
    }

    private func codeView(_ code: YandexLogin.DeviceCode) -> some View {
        VStack(spacing: 12) {
            Text("Введи код на ya.ru/device")
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
            Text(code.userCode)
                .font(.system(size: 34, weight: .heavy, design: .monospaced))
                .foregroundStyle(Theme.text)
                .textSelection(.enabled)
            HStack(spacing: 10) {
                SecondaryButton(title: "Скопировать", icon: "doc.on.doc") { UIPasteboard.general.string = code.userCode }
                SecondaryButton(title: "Открыть", icon: "safari") { openURL(code.url) }
            }
            HStack(spacing: 8) {
                ProgressView().tint(Theme.textSecondary)
                Text("Жду подтверждения…").font(.system(size: 13)).foregroundStyle(Theme.textSecondary)
                Spacer()
                Button("Отмена") { login?.cancel() }
                    .sonarFont(.small, weight: .semibold)
                    .foregroundStyle(Theme.danger)
            }
        }
        .padding(16)
    }

    private func field(_ title: String, text: Binding<String>, secure: Bool = false) -> some View {
        Group {
            if secure {
                SecureField(title, text: text)
            } else {
                TextField(title, text: text)
            }
        }
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
        .font(.system(size: 15, design: .monospaced))
        .padding(.horizontal, 16)
        .frame(minHeight: 52)
    }

    private var catalogServices: some View {
        SettingsSection(title: t(CatalogSearchPresentation.catalogOnly), footer: t(CatalogSearchPresentation.noDirectPlayback)) {
            catalogService(.apple)
            RowDivider()
            catalogService(.deezer)
            RowDivider()
            catalogService(.vk)
            RowDivider()
            Button {
                guard !offline.isOn else { return }
                catalogImport = ImportRequest(link: nil)
            } label: {
                SettingsRowLabel(icon: "doc", title: t("Выбрать файл плейлиста"))
            }
            .buttonStyle(PressableStyle(scale: 0.98))
        }
    }

    private func catalogService(_ provider: ExternalCatalogLink.Provider) -> some View {
        HStack(spacing: 12) {
            Image(CatalogSearchPresentation.asset(provider)).renderingMode(.template).resizable().scaledToFit()
                .foregroundStyle(Theme.text).frame(width: 24, height: 24)
                .frame(width: 32)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(t(provider.name)).sonarFont(.body, weight: .medium).foregroundStyle(Theme.text)
                    if provider != .apple {
                        Text(t("Бета")).sonarFont(.meta).foregroundStyle(Theme.textSecondary)
                    }
                }
                Text(t(catalogSummary(provider)))
                    .sonarFont(.small).foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
        }
        .frame(minHeight: 52)
        .padding(.horizontal, 16)
        .padding(.vertical, 4)
        .accessibilityElement(children: .combine)
    }

    private func catalogSummary(_ provider: ExternalCatalogLink.Provider) -> String {
        if provider == .vk { return CatalogSearchPresentation.linksAndFile }
        if offline.isOn { return CatalogSearchPresentation.offline }
        switch catalogStatus {
        case .pending: return CatalogSearchPresentation.pending
        case .guest: return CatalogSearchPresentation.accountRequired
        case .offline: return CatalogSearchPresentation.offline
        case .failed: return CatalogSearchPresentation.statusError
        case .loaded(let capabilities):
            guard catalogScope?.isCurrent() == true else { return CatalogSearchPresentation.pending }
            return capabilities.summary(provider) ?? CatalogSearchPresentation.catalogUnknown
        }
    }

    @MainActor private func checkCatalogCapabilities() async {
        catalogStatus = .pending
        catalogScope = nil
        guard only == nil else { return }
        guard !offline.isOn else { catalogStatus = .offline; return }
        let owner = RemoteLibraryScope.ownerKey, revision = offline.revision
        let account = AccountStore.shared
        guard let base = account.apiBaseURL, let token = account.sessionToken,
              let scope = RemoteLibraryScope.capture(soundCloud: false) else { catalogStatus = .guest; return }
        let reply: CatalogCapabilitySnapshot? = try? await APIClient(base: base, token: token).send("GET", "catalog/capabilities")
        guard !Task.isCancelled, !offline.isOn, owner == RemoteLibraryScope.ownerKey,
              revision == offline.revision, scope.isCurrent(), account.sessionToken == token else { return }
        catalogScope = scope
        catalogStatus = reply.map(CatalogStatus.loaded) ?? .failed
    }

    private func connectButton(_ service: Service, enabled: Bool, _ connect: @escaping @MainActor () async throws -> ServiceAccount) -> some View {
        Button {
            let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, service.id)
            let hasCredentials = service != .soundcloud || !oauth.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            busy = service
            error = nil
            Task {
                defer { FirstArtistsStore.shared.cancelServiceChange(change) }
                do {
                    _ = try await connect()
                    FirstArtistsStore.shared.serviceEvent(change, connected: hasCredentials)
                    if service == .soundcloud {
                        soundCloudStale = false
                        soundCloudPending = false
                        SoundCloudRelogin.shared.dismiss()
                    }
                    status = await MusicCore.shared.status()
                } catch {
                    self.error = t(error.localizedDescription)
                }
                busy = nil
            }
        } label: {
            HStack {
                if busy == service { ProgressView().tint(Theme.accent) }
                Text(busy == service ? "Проверяю…" : "Подключить")
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(enabled ? Theme.accent : Theme.textTertiary)
            }
            .frame(maxWidth: .infinity, minHeight: 52)
        }
        .disabled(!enabled || busy != nil)
    }

    /// «Отключить» и «Другой аккаунт»: сервис отключаем, вход на сайте (SoundCloud — в своём постоянном
    /// хранилище окна входа) стираем; у YouTube и Spotify окно входа на временном хранилище, у Яндекса вход идёт
    /// по коду в Safari, окна нет — стирать нечего.
    private func disconnect(_ service: Service) async {
        let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, service.id)
        await MusicCore.shared.disconnect(service)
        FirstArtistsStore.shared.serviceEvent(change, connected: false)
        if service == .soundcloud {
            await SoundCloudWebStore.forget()
            soundCloudStale = false
            soundCloudPending = false
            SoundCloudRelogin.shared.dismiss()
            staleToken = nil
        }
        status = await MusicCore.shared.status()
    }

    /// «Другой аккаунт»: отключить, стереть и сразу открыть вход.
    private func switchAccount(_ service: Service) {
        guard busy == nil else { return }
        error = nil
        busy = service
        Task {
            await disconnect(service)
            busy = nil
            switch service {
            case .soundcloud: startWebLogin(.soundcloud)
            case .youtube: startWebLogin(.youtube)
            case .yandex: startYandexLogin()
            }
        }
    }

    private func connected(_ service: Service, _ account: ServiceAccount, stale: Bool = false) -> some View {
        VStack(spacing: 0) {
            connectedRow(service, account, stale: stale)
            RowDivider()
            Button { switchAccount(service) } label: {
                Text(t("Другой аккаунт"))
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.accent)
                    .frame(maxWidth: .infinity, minHeight: 52)
            }
            .disabled(busy != nil)
        }
    }

    private func connectedRow(_ service: Service, _ account: ServiceAccount, stale: Bool) -> some View {
        HStack(spacing: 12) {
            CoverImage(url: account.avatarURL, cornerRadius: 18).frame(width: 36, height: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(account.name ?? "Подключено")
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                Text(stale ? t("Вход устарел") : t("Подключено")).font(.system(size: 13))
                    .foregroundStyle(stale ? Theme.danger : Theme.success)
                    .contentTransition(.opacity)
            }
            Spacer()
            Button("Отключить", role: .destructive) {
                Task { await disconnect(service) }
            }
            .sonarFont(.small, weight: .semibold)
            .foregroundStyle(Theme.danger)
        }
        .padding(16)
    }
}

/// Пуш с кодом входа Яндекса: пользователь уходит в Safari и видит код сверху, не ищет «СМС».
enum LoginCodeNotice {
    static let id = "sonar.yandex.code"

    static func post(_ code: String) async {
        let center = UNUserNotificationCenter.current()
        _ = try? await center.requestAuthorization(options: [.alert, .sound])
        let content = UNMutableNotificationContent()
        content.title = "Код для входа в Яндекс"
        content.body = "Ваш код: \(code). Введите его на сайте. Код также можно скопировать в Sonar."
        content.sound = .default
        content.interruptionLevel = .timeSensitive
        let request = UNNotificationRequest(identifier: id, content: content,
                                            trigger: UNTimeIntervalNotificationTrigger(timeInterval: 1, repeats: false))
        try? await center.add(request)
    }

    static func clear() {
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: [id])
        center.removePendingNotificationRequests(withIdentifiers: [id])
    }
}
