import SwiftUI

/// Шаг 2 первого запуска (docs/ONBOARDING.md §2): первый сервис. Четыре карточки по реестру (сервис без входа в нём не
/// показывается); тап открывает те же окна входа, что в «Сервисах» (`ServicesView(only:)`, у Spotify — его раздел
/// `SpotifyServiceSection`), логику входа здесь не повторяем. Пока ни один не подключён, «Дальше» нет. Подключили (или
/// вход приехал с другого устройства) — карточки сворачиваются в строку «Подключено: …», рядом «Дальше» и «Подключить
/// ещё». «Позже» — только старому аккаунту (поток вернётся при следующем запуске). «Слушать офлайн без входа» — у всех.
struct OnboardingServiceStep: View {
    @State private var sheet: ServiceSheetItem?
    /// Человек сам подключил сервис на этом шаге (иначе вход пришёл с сервера: «Уже подключено»).
    @State private var touched = false
    /// «Подключить ещё»: карточки снова на экране и больше не сворачиваются.
    @State private var more = false
    @Environment(OfflineMode.self) private var offline
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var store: OnboardingStore { .shared }

    /// Что подключено — читаем из стора (он единственный считает), по порядку реестра.
    private var connected: [ServiceID] {
        let ids = Set(store.connectedServices ?? [])
        return Self.services.map(\.id).filter(ids.contains)
    }

    /// Сервисы с входом, по порядку реестра.
    private static var services: [ServiceInfo] {
        ServiceRegistry.all.filter { $0.implemented && ($0.caps.login || $0.caps.key) }
    }

    /// Карточки сворачиваются в одну строку, пока человек не нажал «Подключить ещё».
    private var summary: Bool { store.canContinue && !more }

    private var names: String {
        connected.map { t(ServiceRegistry.info($0).name) }.joined(separator: ", ")
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 24) {
                    header
                    Group {
                        if summary { summaryCard } else { cards }
                    }
                    .transition(.opacity)
                }
                .padding(.horizontal, 24)
                .padding(.top, 24)
                .padding(.bottom, 16)
                .frame(maxWidth: 520)
                .frame(maxWidth: .infinity)
            }
            .scrollIndicators(.hidden)
            footer
        }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: summary)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: connected)
        // вход пришёл с другого устройства (`.servicesChanged`) — стор перечитывает `OnboardingPresenter`, экран следит за ним
        .sheet(item: $sheet, onDismiss: sheetClosed) { item in
            connectSheet(item.id)
        }
    }

    // MARK: части экрана

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(summary ? t("Можно идти дальше") : t("Подключи сервис"))
                .font(.system(size: 28, weight: .bold))
                .foregroundStyle(Theme.text)
                .contentTransition(.opacity)
            Text(t("Нужен хотя бы один. Остальные можно добавить позже в настройках."))
                .sonarFont(.body)
                .foregroundStyle(Theme.textSecondary)
        }
    }

    private var cards: some View {
        VStack(spacing: 10) {
            ForEach(Array(Self.services.enumerated()), id: \.element.id) { index, info in
                card(info, isConnected: connected.contains(info.id))
                    .cascade(index)
            }
        }
    }

    private func card(_ info: ServiceInfo, isConnected: Bool) -> some View {
        Button {
            sheet = ServiceSheetItem(id: info.id)
        } label: {
            HStack(spacing: 14) {
                ServiceBadge(id: info.id, size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(t(info.name))
                        .sonarFont(.body, weight: .semibold)
                        .foregroundStyle(Theme.text)
                    if isConnected {
                        Text(t("Подключено"))
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.success)
                    }
                }
                Spacer(minLength: 8)
                SonarIcon(isConnected ? .check : .chevronRight, size: 18)
                    .foregroundStyle(isConnected ? Theme.success : Theme.textTertiary)
            }
            .padding(14)
            .frame(maxWidth: .infinity)
            .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.line))
        }
        .buttonStyle(PressableStyle())
    }

    private var summaryCard: some View {
        HStack(spacing: 12) {
            SonarIcon(.check, size: 20)
                .foregroundStyle(Theme.success)
            Text(touched ? t("Подключено: {names}", ["names": names]) : t("Уже подключено: {names}", ["names": names]))
                .sonarFont(.body, weight: .medium)
                .foregroundStyle(Theme.text)
                .contentTransition(.opacity)
            Spacer(minLength: 0)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.line))
    }

    /// Кнопки внизу, под большим пальцем: «Дальше» (и «Подключить ещё» на свёрнутом виде), «Позже», офлайн.
    private var footer: some View {
        VStack(spacing: 10) {
            if store.canContinue {
                PrimaryButton(title: t("Дальше")) { store.finishService() }
                    .transition(.opacity)
                if summary {
                    SecondaryButton(title: t("Подключить ещё")) { more = true }
                        .transition(.opacity)
                }
            } else {
                Text(t("Кнопка «Дальше» появится, когда подключишь первый сервис."))
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textTertiary)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: .infinity)
                    .transition(.opacity)
            }
            HStack(spacing: 8) {
                if !store.createdHere {
                    textLink(t("Позже")) { store.postpone() }
                }
                textLink(t("Слушать офлайн без входа")) {
                    Haptics.tap()
                    offline.set(true)
                }
            }
        }
        .padding(.horizontal, 24)
        .padding(.top, 8)
        .padding(.bottom, 20)
        .frame(maxWidth: 520)
        .frame(maxWidth: .infinity)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: store.canContinue)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: more)
    }

    private func textLink(_ title: String, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .sonarFont(.small, weight: .medium)
                .foregroundStyle(Theme.textSecondary)
                .frame(maxWidth: .infinity, minHeight: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    // MARK: вход

    /// Окно входа сервиса. Те же экраны, что в Профиле и Медиатеке: SoundCloud, Яндекс и YouTube Music — `ServicesView(only:)`,
    /// у Spotify (его на общем экране «Сервисы» отдельный раздел) — `SpotifyServiceSection`.
    @ViewBuilder
    private func connectSheet(_ id: ServiceID) -> some View {
        NavigationStack {
            if let service = LibraryServices.settingsService(id) {
                ServicesView(only: service)
            } else {
                SettingsScreen(title: ServiceRegistry.info(id).name) {
                    SpotifyServiceSection()
                        .cascade(0)
                }
            }
        }
        .presentationDragIndicator(.visible)
        .presentationBackground(Theme.background)
    }

    /// Окно входа закрыли: стор перечитывает сервисы (на этом шаге выбор шага уже сделан, ждать синк он не станет) и сам
    /// решает, показывать ли «Дальше»; прибавилось — значит, человек подключил сам.
    private func sheetClosed() {
        Task {
            let before = connected.count
            await store.refresh()
            if connected.count > before { touched = true }
        }
    }
}
