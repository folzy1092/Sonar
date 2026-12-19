import SwiftUI

enum PersonalInstallCopy {
    static let title = "Новая копия Sonar"
    static let detail = "iOS получила обновление для отдельной копии Sonar. Если на экране «Домой» появилась вторая иконка, открой её: это новая сборка. Старая копия осталась на месте. Не удаляй её, пока не проверишь свои данные в новой."
}

/// Система → «Обновления» (SETTINGS.md «Автообновление», как вкладка «Обновления» в Windows): версия и
/// статус, «Проверять автоматически», канал, сертификат для подписи, архив версий.
struct UpdatesSettingsView: View {
    @Environment(UpdateChecker.self) private var checker
    @Environment(SelfUpdater.self) private var updater
    @Environment(SigningModel.self) private var signing
    @Environment(SettingsStore.self) private var settings
    @State private var account = AccountStore.shared

    /// Каналы из кэша последнего /me (`AccountStore.buildChannels`): переключатель виден и без связи с сервером.
    private var allowedChannels: [String] { UpdateFeed.allowedChannels(account.buildChannels) }

    /// Канал, выбранный в настройках и понижённый до доступного.
    private var selectedChannel: String {
        UpdateFeed.channel(setting: settings.string("update.channel"), allowed: allowedChannels)
    }

    /// Плитка канала: «Для всех» (release), «Бета», «Только мне» (dev). Выбранной считается понижённая до прав.
    private func channelTile(_ channel: String) -> some View {
        let current = UpdateChecker.reviewedAccountID == nil ? selectedChannel : "reviewed"
        let look: (icon: String, title: String, subtitle: String) = switch channel {
        case "dev": ("hammer", t("Только мне"), t("Сборка, выбранная владельцем на сервере Sonar"))
        case "beta": ("flask", t("Бета"), t("Раньше всех, могут быть сырыми"))
        default: ("checkmark.shield", t("Для всех"), t("Выпущенные сборки"))
        }
        return OptionTile(icon: look.icon, title: look.title, subtitle: look.subtitle, selected: current == channel) {
            checker.selectReviewed(false)
            settings.set("update.channel", .string(UpdateFeed.setting(forChannel: channel)))
        }
    }

    var body: some View {
        SettingsScreen(title: "Обновления") {
            VStack(alignment: .leading, spacing: 14) {
                HStack(spacing: 14) {
                    Image(systemName: "waveform")
                        .sonarFont(.h2, weight: .bold)
                        .foregroundStyle(Theme.accentInk)
                        .frame(width: 52, height: 52)
                        .background(Theme.accent, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    VStack(alignment: .leading, spacing: 3) {
                        Text("Sonar \(UpdateChecker.installedLabel)")
                            .font(.system(size: 18, weight: .bold).monospacedDigit())
                            .foregroundStyle(Theme.text)
                            .textSelection(.enabled)
                        Text("для iPhone")
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.textSecondary)
                    }
                }
                if SelfUpdateText.row(updater) != nil {
                    NavigationLink { UpdateView() } label: { ProgressCard() }
                        .buttonStyle(PressableStyle(scale: 0.99))
                        .transition(.opacity)
                } else if let release = checker.available {
                    NavigationLink {
                        UpdateView()
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Доступно обновление")
                                    .sonarFont(.body, weight: .semibold)
                                    .foregroundStyle(Theme.text)
                                Text("\(release.label) · \(UpdateCounts(release).text)")
                                    .sonarFont(.meta)
                                    .foregroundStyle(Theme.textSecondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right")
                                .foregroundStyle(Theme.textTertiary)
                        }
                        .padding(16)
                        .background(Theme.accent.opacity(0.14), in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.accent.opacity(0.5)))
                    }
                    .buttonStyle(PressableStyle())
                    .transition(.opacity.combined(with: .scale(scale: 0.98)))
                } else {
                    StatusLine()
                }
                if updater.personalInstallNotice != nil {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(t(PersonalInstallCopy.title)).font(.headline)
                        Text(t(PersonalInstallCopy.detail))
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.textSecondary)
                    }
                    .fixedSize(horizontal: false, vertical: true)
                }
                // бета без права: проверили релиз — говорим прямо, а не молча меняем канал
                if let notice = checker.channelNotice, SelfUpdateText.row(updater) == nil {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(t(notice))
                            .sonarFont(.meta, weight: .medium)
                            .foregroundStyle(Theme.textSecondary)
                        Text(t("Проверен канал «Для всех»"))
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.textTertiary)
                    }
                    .fixedSize(horizontal: false, vertical: true)
                    .transition(.opacity)
                }
            }
            .cascade(0)

            SettingsSection(title: "Автообновление") {
                SettingsToggle(title: "Проверять автоматически", subtitle: "При запуске и раз в 6 часов",
                               isOn: Binding(get: { settings.bool("update.auto_check") },
                                             set: { settings.set("update.auto_check", $0) }))
            }
            .cascade(1)

            // Канал — только тем, у кого сервер открыл больше одного (`build_channels`); у остальных блока нет
            if UpdateFeed.showsPicker(allowed: allowedChannels) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(t("Канал"))
                        .sonarFont(.small, weight: .medium)
                        .foregroundStyle(Theme.textSecondary)
                        .padding(.leading, 4)
                    HStack(spacing: 10) {
                        ForEach(allowedChannels.reversed(), id: \.self) { channel in
                            channelTile(channel)
                        }
                    }
                    // откуда придёт обновление выбранного канала
                    Text(t(UpdateChecker.reviewedAccountID != nil ? "Бета для подписчиков" : UpdateFeed.sourceLine(channel: selectedChannel)))
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.leading, 4)
                }
                .cascade(2)
            }

            if checker.offersReviewedBeta || UpdateChecker.reviewedAccountID != nil {
                SettingsSection(title: t("Бета для подписчиков")) {
                    SettingsToggle(title: t("Получать проверенные бета-версии"),
                                   subtitle: t("Только на этом iPhone. Доступ к закрытым тестам не меняется."),
                                   isOn: Binding(get: { UpdateChecker.reviewedAccountID != nil },
                                                 set: { checker.selectReviewed($0) }))
                }
            }

            SettingsSection(title: "Установка", footer: "Сертификат нужен, чтобы Sonar сам ставил обновления, без ESign. Без него «Обновить» откроет ссылку на IPA.") {
                NavigationLink { SigningPairView() } label: {
                    SettingsRowLabel(icon: "key", title: "Сертификат для подписи", value: signing.summary)
                }
                .buttonStyle(PressableStyle(scale: 0.99))
                RowDivider()
                NavigationLink { VersionArchiveView() } label: {
                    SettingsRowLabel(icon: "clock.arrow.circlepath", title: "Архив версий")
                }
                .buttonStyle(PressableStyle(scale: 0.99))
            }
            .cascade(3)
        }
        .animation(Motion.spring, value: checker.status)
        .animation(Motion.spring, value: checker.channelNotice)
        .animation(Motion.spring, value: updater.stage)
        .onAppear {
            signing.reload()
            if signing.isConfigured, signing.check == .idle { signing.recheck() }
        }
        .task(id: account.sessionToken) { await checker.refreshReviewedCapability() }
        .task {
            if checker.status == nil { await checker.check() }
        }
    }
}
