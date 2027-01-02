import SwiftUI

/// Профиль (`photo_1..3`, SETTINGS.md «Меню настроек iOS»): шапка — аватар, имя, «Поделиться» и ✎;
/// ниже разделы в стеклянных карточках, порядок и названия — как вкладки настроек на Windows. «Безопасность»
/// и «Ключ API» без входа предлагают войти; «Приватность» —
/// настройки `privacy.*`, «Подписка» (Sonar Deep) ведёт на оплату на сайте. Сверху — поиск по настройкам
/// (`SettingsSearch`, как на ПК): пока в строке что-то есть, вместо разделов — найденные пункты с путём.
struct ProfileView: View {
    @Environment(ChromeState.self) private var chrome
    @Environment(UpdateChecker.self) private var checker
    @Environment(SettingsStore.self) private var settings
    @Environment(Router.self) private var router
    @State private var account = AccountStore.shared

    @State private var query = ""
    @FocusState private var searchFocused: Bool
    /// Тап по вкладке (и по левому кругу свёрнутой панели) — к профилю наверху, поиск сбрасывается.
    @State private var scroll = ScrollPosition(edge: .top)
    /// Этот экземпляр корня — для `Router.profileOnTop`.
    @State private var instance = UUID()

    /// Идёт поиск — вместо разделов список найденных пунктов.
    private var isSearching: Bool { !SettingsSearch.tokens(query).isEmpty }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: VisualBeta.enabled ? Sp.s4 : 22) {
                if VisualBeta.enabled {
                    VStack(spacing: Sp.s2) {
                        HStack(spacing: Sp.s2) {
                            VisualPageTitle("Профиль")
                            ShareLink(item: LocalProfile.shareURL(account: account.user?.username, local: settings.string(LookKey.profileUsername)),
                                      message: Text("Слушаю музыку в Sonar")) {
                                SonarIcon(.share, size: 21).foregroundStyle(Theme.text).visualTool()
                            }
                            .accessibilityLabel(t("Поделиться"))
                        }
                        searchField
                    }
                } else { searchField.cascade(0) }
                if isSearching {
                    results
                        .transition(.opacity.combined(with: .offset(y: 10)))
                } else {
                    sections
                        .transition(.opacity.combined(with: .offset(y: 10)))
                }
            }
            .padding(.horizontal, VisualBeta.enabled ? Sp.gutter : Theme.gutter)
            .padding(.top, 8)
            .padding(.bottom, BottomChrome.rootListInset)
        }
        .scrollIndicators(.hidden)
        .scrollDismissesKeyboard(.interactively)
        .scrollPosition($scroll)
        .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
            if chrome.tab == .profile { chrome.scrolled(to: offset) }
        }
        .onChange(of: router.topTick[.profile]) {
            searchFocused = false
            withAnimation(Motion.settle) {
                query = ""
                scroll.scrollTo(edge: .top)
            }
        }
        .onAppear { router.profileOnTop = instance }
        .onDisappear { if router.profileOnTop == instance { router.profileOnTop = nil } }
        .background { ProfileBackdrop() }
        .pageBackground()
        .toolbar(.hidden, for: .navigationBar)
        .animation(Motion.spring, value: checker.available)
        .animation(Motion.spring, value: isSearching)
    }

    /// Шапка и разделы — обычный Профиль, пока строка поиска пустая.
    private var accountSection: some View {
        section("Аккаунт", 2) {
            link(.stats)
            divider
            link(.security)
            divider
            link(.privacy)
            divider
            link(.subscription, value: SonarDeep.name)
        }
    }

    private var sections: some View {
        VStack(alignment: .leading, spacing: VisualBeta.enabled ? Sp.s4 : 22) {
            header
                .cascade(1)
            if !VisualBeta.enabled { accountSection }
            section("Интерфейс", 3) {
                link(.look)
                divider
                link(.tabs)
                if VisualBeta.enabled {
                    divider
                    link(.playerView)
                    divider
                    link(.miniPlayer)
                }
            }
            section("Плеер", 4) {
                link(.audio)
                divider
                if !VisualBeta.enabled {
                    link(.playerView)
                    divider
                }
                link(.queue)
                divider
                link(.taste)
                if !VisualBeta.enabled {
                    divider
                    link(.miniPlayer)
                }
                divider
                link(.gestures)
            }
            if VisualBeta.enabled { accountSection }
            section("Сервисы", 5) {
                link(.soundcloud)
                divider
                link(.yandex)
                divider
                link(.youtube)
                divider
                link(.spotify)
            }
            section("Интеграции", 6) {
                link(.apiKey)
            }
            section("Сообщество", 7) {
                if VisualBeta.enabled { link(.communityEQ) } else { link(.community, value: t("Эквалайзер")) }
            }
            section("Система", 8) {
                link(.general)
                divider
                link(.updates, badge: checker.available != nil)
                divider
                link(.storage)
            }
        }
    }

    /// Строка поиска по настройкам (как в Медиатеке); ✕ — очистить и вернуть разделы.
    private var searchField: some View {
        HStack(spacing: 10) {
            SonarIcon(.search, size: 20).foregroundStyle(Theme.textSecondary)
            TextField(t("Найти настройку"), text: $query)
                .focused($searchFocused)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .submitLabel(.search)
                .foregroundStyle(Theme.text)
                .accessibilityLabel(t("Поиск по настройкам"))
            if !query.isEmpty {
                Button {
                    withAnimation(Motion.spring) { query = "" }
                } label: {
                    SonarIcon(.close, size: 18)
                        .foregroundStyle(Theme.textSecondary)
                        .frame(width: VisualBeta.enabled ? 44 : 32, height: VisualBeta.enabled ? 44 : 32)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.85))
                .accessibilityLabel(t("Очистить поиск"))
                .transition(.scale(scale: 0.6).combined(with: .opacity))
            }
        }
        .padding(.leading, 18)
        .padding(.trailing, query.isEmpty ? 18 : 8)
        .frame(height: 48)
        .background(Theme.raised.opacity(0.92), in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 14 : 24))
        .animation(Motion.quick, value: query.isEmpty)
    }

    /// Найденные пункты одной карточкой, по очереди каскадом; ничего — подсказка, какие слова пробовать.
    @ViewBuilder
    private var results: some View {
        let lang = currentLang()
        let hits = SettingsSearch.search(query) { I18n.translate($0, lang: lang) }
        if hits.isEmpty {
            HintCard(icon: .search, text: t("Ничего не нашлось — попробуй другое слово: «тема», «эквалайзер» или «кэш»"))
        } else {
            VStack(spacing: 0) {
                ForEach(Array(hits.enumerated()), id: \.element) { index, item in
                    if index > 0 { divider }
                    SettingsHitRow(item: item, query: query)
                }
            }
            .background(Theme.card, in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 24, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 24, style: .continuous).strokeBorder(Theme.line))
            .animation(Motion.spring, value: hits)
        }
    }

    /// Подпись под именем: кто вошёл. Без входа (сервер недоступен или офлайн) — так и пишем.
    private var accountLine: String {
        if let user = account.user { return "@\(user.username)" + (user.number.map { " · #\($0)" } ?? "") }
        return account.enabled() ? t("Нет входа в аккаунт Sonar") : t("Аккаунт Sonar выключен")
    }

    /// Разработчик Sonar — значок «Dev» справа от строки @ника (флаг аккаунта с сервера).
    @MainActor private var isDev: Bool {
        SonarDeep.amDev
    }

    /// Значок подписки Sonar Deep справа от большого имени (решение владельца 2026-12-06): тариф или «Deep»;
    /// Dev без настоящей подписки — без значка (`SonarDeep.deepBadgeText`, ПК `profile-badges.ts`).
    private var deepBadge: String? {
        SonarDeep.deepBadgeText(SonarDeep.minePaid())
    }

    /// Цвет профиля из оформления на ПК (`profile.color`); не задан — цвета темы.
    private var profileTint: Color? { ProfileLook.color(settings.string(LookKey.profileColor)) }

    /// Шапка (`photo_1`): аватар в обводке акцентом, имя, подпись; «Поделиться» — широкая кнопка акцентом, ✎ — профиль.
    private var editProfile: some View {
        NavigationLink { SettingsDestination(pane: .profile) } label: {
            SonarIcon(.edit, size: VisualBeta.enabled ? 20 : 24)
                .foregroundStyle(Theme.text)
                .frame(width: VisualBeta.enabled ? 44 : 52, height: VisualBeta.enabled ? 44 : 52)
                .background(Theme.raised, in: Circle())
        }
        .buttonStyle(PressableStyle(scale: 0.9))
        .accessibilityLabel("Изменить профиль")
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 16) {
                ProfileAvatar(size: VisualBeta.enabled ? 64 : 76, ring: profileTint)
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 10) {
                        Text(LocalProfile.name(settings))
                            .font(.system(size: 24, weight: .bold))
                            .foregroundStyle(profileTint ?? Theme.text)
                            .lineLimit(1)
                        if let deepBadge { DevBadge(size: 12, label: deepBadge, hint: t("Подписка Sonar Deep")) }
                    }
                    HStack(spacing: 8) {
                        Text(accountLine)
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(2)
                        if isDev { DevBadge(size: 10) }
                    }
                }
                Spacer(minLength: 0)
                if VisualBeta.enabled { editProfile }
            }
            if !VisualBeta.enabled {
                HStack(spacing: 12) {
                    ShareLink(item: LocalProfile.shareURL(account: account.user?.username, local: settings.string(LookKey.profileUsername)),
                              message: Text("Слушаю музыку в Sonar")) {
                        HStack(spacing: 10) {
                            SonarIcon(.share, size: 22)
                            Text("Поделиться")
                                .font(.system(size: 18, weight: .semibold))
                        }
                        .foregroundStyle(Theme.accentInk)
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background(Theme.accent, in: Capsule())
                    }
                    .buttonStyle(PressableStyle(scale: 0.97))
                    editProfile
                }
            }
        }
        .padding(VisualBeta.enabled ? 0 : 18)
        .background(VisualBeta.enabled ? Color.clear : Theme.card, in: RoundedRectangle(cornerRadius: 28, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 28, style: .continuous).strokeBorder(VisualBeta.enabled ? Color.clear : Theme.line))
    }

    private func section<Content: View>(_ title: String, _ index: Int, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(t(title))
                .font(VisualBeta.enabled ? .title2.bold() : .system(size: 15, weight: .medium))
                .foregroundStyle(VisualBeta.enabled ? Theme.text : Theme.textSecondary)
                .padding(.leading, VisualBeta.enabled ? 0 : 8)
            VStack(spacing: 0) { content() }
                .background(Theme.card, in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 24, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 24, style: .continuous).strokeBorder(Theme.line))
        }
        .cascade(index)
    }

    private var divider: some View {
        Rectangle().fill(Theme.line).frame(height: 1).padding(.leading, 58)
    }

    /// Строка раздела: значок MingCute, название, значение / бейдж, › — открывает экран (`SettingsDestination`).
    private func link(_ pane: SettingsPane, value: String? = nil, badge: Bool = false) -> some View {
        NavigationLink {
            SettingsDestination(pane: pane)
        } label: {
            HStack(spacing: 16) {
                SonarIcon(pane.icon, size: VisualBeta.enabled ? 22 : 24)
                    .foregroundStyle(VisualBeta.enabled ? VisualBeta.accent : Theme.textSecondary)
                    .frame(width: 28)
                Text(t(pane.title))
                    .font(.system(size: 17))
                    .foregroundStyle(Theme.text)
                Spacer(minLength: 8)
                if badge {
                    Circle().fill(Theme.accent).frame(width: 9, height: 9)
                        .transition(.scale.combined(with: .opacity))
                }
                if let value {
                    Text(value)
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.textTertiary)
                }
                SonarIcon(.chevronRight, size: 20)
                    .foregroundStyle(Theme.textTertiary)
            }
            .padding(.horizontal, 16)
            .frame(minHeight: VisualBeta.enabled ? 51 : 58)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.99))
        .simultaneousGesture(TapGesture().onEnded {
            Journal.shared.action(.open, DiagnosticAction(rawValue: pane.rawValue))
        })
    }
}
