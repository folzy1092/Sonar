import SwiftUI

/// Spotify в «Сервисах» (как Windows «Сервисы»): вход в окне accounts.spotify.com (Sonar сам заберёт cookie
/// `sp_dc`) или ключ `sp_dc` вручную — с `sp_dc=` или без. На iPhone Spotify — только медиатека и ссылки:
/// трек играет резервный сервис (этап 4). Ключ — только в Keychain, на экран и в ошибки не попадает.
struct SpotifyServiceSection: View {
    var standalone = false
    @State private var account: ServiceAccount?
    @State private var spDc = ""
    @State private var busy = false
    @State private var error: String?
    @State private var showLogin = false
    @State private var webChange: FirstArtistsStore.ServiceChange?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            SettingsSection(title: VisualBeta.enabled && standalone ? nil : "Spotify", footer: VisualBeta.enabled ? t("Плейлисты и лайки Spotify появятся здесь. Музыку воспроизведёт другой сервис.") : t("Лайки, плейлисты и поиск Spotify работают здесь, но сам трек на iPhone сыграет резервный сервис. На ПК с Premium Spotify играет сам.")) {
                if let account {
                    connectedRow(account)
                        .transition(.opacity)
                } else {
                    loginForm
                        .transition(.opacity)
                }
            }
            if let error {
                Label {
                    Text(error)
                } icon: {
                    SonarIcon(.info, size: 16)
                }
                .sonarFont(.small)
                .foregroundStyle(Theme.danger)
                .padding(.horizontal, 4)
                .transition(.opacity)
            }
        }
        .animation(Motion.spring, value: account)
        .animation(Motion.spring, value: error)
        .task { account = await SpotifyCore.shared.account }
        .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
            Task { account = await SpotifyCore.shared.account }
        }
        .sheet(isPresented: $showLogin, onDismiss: {
            FirstArtistsStore.shared.cancelServiceChange(webChange)
            webChange = nil
        }) {
            let change = webChange
            CookieLoginSheet(title: t("Вход в Spotify"), url: Spotify.loginURL, cookie: "sp_dc", domain: "spotify.com") { value in
                guard showLogin, change?.serial == webChange?.serial else { return }
                webChange = nil
                showLogin = false
                connect(value, change: change)
            }
            .presentationDragIndicator(.visible)
        }
    }

    @ViewBuilder private var loginForm: some View {
        // подписка Sonar-у не нужна: звук берётся из других сервисов (на ПК — то же в «Сервисах»)
        if !VisualBeta.enabled {
            Text(t("Premium не нужен: звук берётся из других сервисов"))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
            RowDivider()
        }
        Button { error = nil; showWebLogin() } label: {
            HStack(spacing: 8) {
                SonarIcon(.enterDoor, size: 20)
                Text(t("Войти в Spotify"))
            }
            .sonarFont(.body, weight: .semibold)
            .foregroundStyle(Theme.accent)
            .frame(maxWidth: .infinity, minHeight: 52)
        }
        .buttonStyle(PressableStyle(scale: 0.97))
        .disabled(busy)
        RowDivider()
        ManualServiceOptions {
            SecureField(t("Ключ sp_dc"), text: $spDc)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.system(size: 15, design: .monospaced))
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
            RowDivider()
            Button { connect(spDc, change: FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, .sp)) } label: {
                HStack {
                    if busy { ProgressView().tint(Theme.accent) }
                    Text(busy ? t("Проверяю…") : t("Подключить"))
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(spDc.isEmpty ? Theme.textTertiary : Theme.accent)
                }
                .frame(maxWidth: .infinity, minHeight: 52)
            }
            .disabled(spDc.isEmpty || busy)
        }
    }

    /// Окно входа Spotify на временном хранилище (`CookieLoginSheet` без `store`): каждый раз чистое, стирать нечего.
    private func connectedRow(_ account: ServiceAccount) -> some View {
        VStack(spacing: 0) {
            accountRow(account)
            RowDivider()
            Button {
                error = nil
                let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, .sp)
                Task {
                    await SpotifyCore.shared.disconnect()
                    FirstArtistsStore.shared.serviceEvent(change, connected: false)
                    self.account = nil
                    showWebLogin()
                }
            } label: {
                Text(t("Другой аккаунт"))
                    .sonarFont(.body, weight: .semibold)
                    .foregroundStyle(Theme.accent)
                    .frame(maxWidth: .infinity, minHeight: 52)
            }
            .disabled(busy)
        }
    }

    private func accountRow(_ account: ServiceAccount) -> some View {
        HStack(spacing: 12) {
            CoverImage(url: account.avatarURL, cornerRadius: 18).frame(width: 36, height: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(account.name ?? t("Подключено"))
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                Text(account.premium == true ? t("Подключено · Premium") : t("Подключено"))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.success)
            }
            Spacer()
            Button(t("Отключить"), role: .destructive) {
                let change = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, .sp)
                Task {
                    await SpotifyCore.shared.disconnect()
                    FirstArtistsStore.shared.serviceEvent(change, connected: false)
                    self.account = nil
                }
            }
            .sonarFont(.small, weight: .semibold)
            .foregroundStyle(Theme.danger)
        }
        .padding(16)
    }

    private func showWebLogin() {
        webChange = FirstArtistsStore.shared.beginServiceChange(AccountStore.shared.user?.id, .sp)
        showLogin = true
    }

    /// Ключ из окна входа или из поля → проверка токеном и `/me` → Keychain; после подключения поле очищается.
    private func connect(_ raw: String, change: FirstArtistsStore.ServiceChange?) {
        busy = true
        error = nil
        Task {
            defer { FirstArtistsStore.shared.cancelServiceChange(change); busy = false }
            do {
                account = try await SpotifyCore.shared.connect(spDc: raw)
                FirstArtistsStore.shared.serviceEvent(change, connected: true)
                spDc = ""
            } catch {
                self.error = t(error.localizedDescription)
            }
        }
    }
}
