import SwiftUI

// Первый запуск на iPhone (docs/ONBOARDING.md §2 шаги 1–2, этап Э4): поток вместо голых ворот входа. Встаёт поверх
// приложения, когда сервер включён, а человек не вошёл (шаг 1), или когда вошёл, но ни одного сервиса нет (шаг 2).
// Какой шаг и показывать ли вообще — решает только `OnboardingCore.startStep` через `OnboardingStore.step`; здесь — вид.
// Подсказки (шаги `tipsOffer` / `tips`, Э5) здесь не рисуются: на них экран просто закрывается.
// ПК: `windows/src/app/onboarding/Onboarding.svelte` — тот же смысл (три точки, «Проверяю входы…» с задержкой 0,4 с).

/// Что сейчас на экране потока. `checking` — вошли, но шаг ещё не выбран (читаем сервисы или ждём первый синк).
enum OnboardingScreen: Equatable {
    case account, service, checking
    case artists(ServiceID, Int)

    /// Какая из трёх точек сверху горит.
    var dot: Int {
        switch self {
        case .account: 0
        case .service, .checking: 1
        case .artists: 2
        }
    }
}

struct OnboardingView: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Последний показанный экран: пока поток закрывается (шаг ушёл в подсказки), на нём остаёмся, а не мигаем пустотой.
    @State private var last: OnboardingScreen = .account

    private var store: OnboardingStore { .shared }
    private var starter: FirstArtistsStore { .shared }

    private var screen: OnboardingScreen {
        if let source = starter.source, let generation = starter.generation, Self.showArtists(store.step, requested: starter.requested) { return .artists(source, generation) }
        switch store.step {
        case .some(.account): return .account
        case .some(.service): return .service
        case .none: return .checking
        default: return last
        }
    }

    var body: some View {
        let screen = screen
        VStack(spacing: 0) {
            OnboardingDots(current: screen.dot, total: starter.decision?.status == .pending ? 4 : 3)
                .padding(.top, 14)
                .padding(.bottom, 6)
            ZStack {
                switch screen {
                case .account: OnboardingAccountStep().transition(stepTransition)
                case .service: OnboardingServiceStep().transition(stepTransition)
                case .checking: OnboardingChecking().transition(.opacity)
                case .artists(let source, let generation):
                    FirstArtistsStep(source: source, generation: generation).id("\(starter.accountID ?? ""):\(source.rawValue):\(generation)").transition(stepTransition)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Theme.background.ignoresSafeArea())
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: screen)
        .onChange(of: store.step, initial: true) { _, step in
            switch step {
            case .some(.account): last = .account
            case .some(.service): last = .service
            case .none: last = .checking
            default: break
            }
        }
        .preferredColorScheme(ThemeStore.shared.colorScheme)
    }

    static func showArtists(_ step: OnboardingCore.Step?, requested: Bool) -> Bool {
        guard step != .account, step != nil else { return false }
        return step != .service || requested
    }

    /// Шаг уходит влево, следующий приходит справа; «Меньше движения» — только прозрачность.
    private var stepTransition: AnyTransition {
        reduceMotion
            ? .opacity
            : .asymmetric(insertion: .opacity.combined(with: .move(edge: .trailing)),
                          removal: .opacity.combined(with: .move(edge: .leading)))
    }
}

/// Три точки сверху: текущая вытянута в капсулу, пройденные светлее будущих. «Меньше движения» — не вытягивается.
private struct OnboardingDots: View {
    let current: Int
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let total: Int

    var body: some View {
        HStack(spacing: 6) {
            ForEach(0 ..< total, id: \.self) { index in
                Capsule()
                    .fill(Theme.text.opacity(index == current ? 1 : (index < current ? 0.5 : 0.2)))
                    .frame(width: index == current && !reduceMotion ? 18 : 6, height: 6)
            }
        }
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: current)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(t("Шаг {n} из {total}", ["n": "\(current + 1)", "total": "\(total)"]))
    }
}

/// «Проверяю входы…»: входы с другого устройства приезжают первым синком. Надпись — через 0,4 с: быстрый ответ не мигает.
private struct OnboardingChecking: View {
    @State private var visible = false

    nonisolated static let delay = Duration.milliseconds(400)

    var body: some View {
        VStack(spacing: 12) {
            ProgressView().tint(Theme.textSecondary)
            Text(t("Проверяю входы…"))
                .sonarFont(.small)
                .foregroundStyle(Theme.textSecondary)
        }
        .opacity(visible ? 1 : 0)
        .task {
            try? await Task.sleep(for: Self.delay)
            guard !Task.isCancelled else { return }
            withAnimation(Motion.quick) { visible = true }
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Показ поверх приложения

/// Обновляет чтение сервисов в `OnboardingStore` по одному запросу за раз: пока идёт чтение (и ожидание первого синка,
/// до 8 с), новые просьбы сливаются в одно повторное чтение. Иначе второй `refresh` оборвал бы ожидание первого.
@MainActor
final class OnboardingRefresher {
    static let shared = OnboardingRefresher()

    private var running = false
    private var again = false

    func kick() {
        guard !running else {
            again = true
            return
        }
        running = true
        Task {
            repeat {
                again = false
                await OnboardingStore.shared.refresh()
            } while again
            running = false
        }
    }
}

/// Показывает `OnboardingView` вместо прежних ворот входа и зовёт `refresh()` там, где меняется то, что знает стор:
/// при появлении и после входа или регистрации, когда пришли входы с другого устройства (`.servicesChanged`), когда
/// выключили офлайн-режим. Бан и проверка сервера (`checkServer`) остаются в `RootView`.
struct OnboardingPresenter: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(OfflineMode.self) private var offline
    /// Экран потока уже был на виду: пока шаг не выбран (`step == nil`), он остаётся, а не закрывается и открывается заново.
    @State private var shown = false

    func body(content: Content) -> some View {
        let step = OnboardingStore.shared.step
        let starter = FirstArtistsStore.shared
        let showArtists = !offline.isOn && scenePhase == .active && starter.source != nil
            && OnboardingView.showArtists(step, requested: starter.requested)
        content
            .fullScreenCover(isPresented: .constant(!offline.isOn && (showArtists || Self.isOpen(step, shown: shown)))) {
                OnboardingView()
                    .interactiveDismissDisabled()
            }
            .onChange(of: step, initial: true) { _, step in
                switch step {
                case .some(.account), .some(.service): shown = true
                case .none: break
                default: shown = false
                }
            }
            .onChange(of: AccountStore.shared.user?.id, initial: true) { _, id in
                starter.selectAccount(id)
                if id != nil { refresh() }
            }
            .onChange(of: scenePhase) { _, phase in
                if phase == .active { refresh() }
            }
            .onChange(of: offline.isOn) { _, on in
                if !on { refresh() }
            }
            .onReceive(NotificationCenter.default.publisher(for: .servicesChanged)) { _ in
                refresh()
            }
    }

    /// Поток на экране: шаги 1–2, а между ними (вошли, шаг ещё не выбран) — пока экран уже был на виду.
    static func isOpen(_ step: OnboardingCore.Step?, shown: Bool) -> Bool {
        switch step {
        case .some(.account), .some(.service): true
        case .none: shown
        default: false
        }
    }

    /// Офлайн-режим сеть не трогает — читать входы не нужно, вернёмся к этому при выходе из него.
    private func refresh() {
        guard !offline.isOn else { return }
        OnboardingRefresher.shared.kick()
        FirstArtistsStore.shared.refresh()
    }
}

extension View {
    /// Поток первого запуска поверх приложения (`RootView`).
    func onboardingFlow() -> some View {
        modifier(OnboardingPresenter())
    }
}
