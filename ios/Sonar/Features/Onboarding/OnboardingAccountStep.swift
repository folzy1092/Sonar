import SwiftUI

/// Шаг 1 первого запуска (docs/ONBOARDING.md §2): знак Sonar полем точек, одна строка о том, что это, и два пути —
/// «Создать аккаунт» и «Войти». Формы те же, что в воротах (`LoginForm`, `RegisterForm`, `LinkLoginView`), логика входа
/// в `AccountStore`: регистрация сама ставит в `OnboardingStore` метку «создан здесь». Пропустить нельзя; выход один —
/// «Слушать офлайн без входа». Заблокированному приветствие не нужно: сразу срок, причина и вход.
struct OnboardingAccountStep: View {
    enum Page: Hashable {
        case welcome, login, register, link
    }

    @State private var page: Page = .welcome
    @State private var retrying = false
    @State private var account = AccountStore.shared
    @Environment(OfflineMode.self) private var offline
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var banned: Bool { account.banned != nil }

    /// Заблокированному приветствие не показываем: «Назад» с формы ведёт сюда же, на вход.
    private var shown: Page { banned && page == .welcome ? .login : page }

    var body: some View {
        Group {
            switch shown {
            case .welcome: welcome
            case .login, .register, .link: form
            }
        }
        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.98)))
        .id(shown)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: shown)
    }

    private func go(_ next: Page) {
        Haptics.tap()
        page = next
    }

    // MARK: приветствие

    /// Сверху поле точек на всё свободное место, снизу текст и кнопки под большим пальцем.
    private var welcome: some View {
        VStack(spacing: 0) {
            SonarField(active: true, playing: false, color: Theme.accent)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .accessibilityHidden(true)
            ViewThatFits(in: .vertical) {
                welcomeActions.fixedSize(horizontal: false, vertical: true)
                ScrollView { welcomeActions }
            }
        }
    }

    private var welcomeActions: some View {
            VStack(spacing: 10) {
                Text("Sonar")
                    .font(.system(size: 32, weight: .bold))
                    .foregroundStyle(Theme.text)
                Text(t("Один плеер для SoundCloud, Яндекс Музыки, Spotify и YouTube Music."))
                    .sonarFont(.body)
                    .foregroundStyle(Theme.textSecondary)
                    .multilineTextAlignment(.center)
                    .padding(.bottom, 14)
                connectionStatus
                PrimaryButton(title: t("Создать аккаунт")) { go(.register) }
                    .cascade(0)
                SecondaryButton(title: t("Войти")) { go(.login) }
                    .cascade(1)
                textLink(t("Войти через Telegram"), icon: .telegram) { go(.link) }
                    .cascade(2)
                offlineLink
                    .cascade(3)
            }
            .padding(.horizontal, 24)
            .padding(.bottom, 20)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
    }

    // MARK: формы

    private var form: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                BanNotice(account: account)
                VStack(alignment: .leading, spacing: 6) {
                    Text(title)
                        .font(.system(size: 28, weight: .bold))
                        .foregroundStyle(Theme.text)
                    Text(subtitle)
                        .sonarFont(.body)
                        .foregroundStyle(Theme.textSecondary)
                }
                connectionStatus
                formBody
                if !banned {
                    offlineLink
                        .frame(maxWidth: .infinity)
                        .padding(.top, 8)
                }
            }
            .padding(.horizontal, 24)
            .padding(.top, 24)
            .padding(.bottom, 40)
            .frame(maxWidth: 520)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .scrollIndicators(.hidden)
    }

    @ViewBuilder
    private var formBody: some View {
        let back: @MainActor () -> Void = { go(.welcome) }
        let loginBack: (@MainActor () -> Void)? = banned ? nil : back
        switch shown {
        case .login: LoginForm(account: account, back: loginBack, register: { go(.register) })
        case .register: RegisterForm(account: account, back: back)
        case .link: LinkLoginView(account: account, back: back)
        case .welcome: EmptyView()
        }
    }

    private var title: String {
        switch shown {
        case .login: t("Вход")
        case .register: t("Регистрация")
        case .link: t("Вход через Telegram")
        case .welcome: "Sonar"
        }
    }

    private var subtitle: String {
        switch shown {
        case .login: t("Логин и пароль от аккаунта Sonar")
        case .register: t("Логин — навсегда, имя и @username поменяешь потом")
        case .link: t("Подтверди вход в боте @SonarMusicApp или на устройстве, где ты уже вошёл")
        case .welcome: ""
        }
    }

    // MARK: общее

    /// «Слушать офлайн без входа»: выход из потока, пока не вошёл; офлайн-режим сам прячет поток (правило в ядре).
    @ViewBuilder private var connectionStatus: some View {
        if !account.reachable {
            HStack(spacing: 8) {
                if retrying || account.healthChecking {
                    Text(t("Проверяю…"))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                } else if account.healthChecked {
                    Text(t(account.healthError ?? "Сервер Sonar сейчас недоступен. Войти можно, когда он ответит."))
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                        .multilineTextAlignment(.leading)
                }
                Spacer(minLength: 0)
                Button(t("Повторить")) {
                    retrying = true
                    Task {
                        await account.checkServer()
                        retrying = false
                    }
                }
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(Theme.accent)
                .disabled(retrying || account.healthChecking || offline.isOn)
            }
        }
    }

    private var offlineLink: some View {
        textLink(t("Слушать офлайн без входа"), icon: nil) {
            Haptics.tap()
            offline.set(true)
        }
    }

    private func textLink(_ title: String, icon: IconName?, action: @escaping @MainActor () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                if let icon { SonarIcon(icon, filled: true, size: 18) }
                Text(title)
            }
            .sonarFont(.small, weight: .medium)
            .foregroundStyle(Theme.textSecondary)
            .frame(maxWidth: .infinity, minHeight: 44)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}
