import SwiftUI

// Подсказки первого запуска (docs/ONBOARDING.md §2 шаг 3, этап Э5): поверх настоящего интерфейса затемнение с вырезом
// вокруг нужного элемента, рядом карточка «заголовок · текст · N из M · Пропустить · Дальше». Старому аккаунту сначала
// плашка «Показать, что где?». Смысл — как на ПК (`windows/src/app/onboarding/Tips.svelte`), вид свой, под палец.
// Какие подсказки и в каком порядке — `OnboardingCore.nextTip` (через `OnboardingStore.pickTip`); подсказка на
// элемент, которого сейчас нет на экране, пропускается. Элемент находим по рамке: `.onboardingTip("search")` кладёт
// её в `TipFrames` (только пока идут подсказки), `RootView` читает через `.onboardingTips(...)`. Элемента у id нет (на
// iPhone нет такого, как «sync») — подсказка просто не показывается. Ни одного видимого элемента дольше ~1,5 с — конец.
// «Меньше движения»: вырез и карточка не переезжают, а появляются на новом месте прозрачностью.

/// Рамки элементов, у которых есть подсказка, в координатах экрана: id → рамка. Заполняются, только пока идут подсказки
/// (`OnboardingStore.tipsOn`), чтобы прокрутка Главной не пересчитывала слой у всех остальных.
@Observable @MainActor
final class TipFrames {
    static let shared = TipFrames()

    private(set) var frames: [String: CGRect] = [:]

    func set(_ id: String, _ frame: CGRect?) {
        guard frames[id] != frame else { return }
        frames[id] = frame
    }
}

/// Последняя рамка элемента и «публикуем ли сейчас». Обычный класс без наблюдения: прокрутка не перерисовывает элемент.
private final class TipFrameBox {
    var frame = CGRect.zero
    var publishing = false
}

private struct TipFrameReporter: ViewModifier {
    let id: String?
    let active: Bool

    @State private var box = TipFrameBox()

    func body(content: Content) -> some View {
        let publishing = id != nil && active && OnboardingStore.shared.tipsOn
        // Рамку мерим `onGeometryChange`, а не якорем-предпочтением: предпочтение из корня `NavigationStack` (Главная,
        // «Sonar Mix») наверх может не дойти, а замер от стека не зависит.
        content
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { frame in
                box.frame = frame
                if box.publishing, let id { TipFrames.shared.set(id, frame) }
            }
            .onChange(of: publishing, initial: true) { _, now in
                box.publishing = now
                guard let id else { return }
                TipFrames.shared.set(id, now ? box.frame : nil)
            }
            .onDisappear {
                if let id { TipFrames.shared.set(id, nil) }
            }
    }
}

extension View {
    /// Отметить элемент, на который есть подсказка (`OnboardingCore.tipIDs`). `active: false` — элемента на экране сейчас
    /// нет (спрятан, сжат в круг, под другой вкладкой), хотя в иерархии он остался: тогда подсказка пропускается.
    func onboardingTip(_ id: String?, active: Bool = true) -> some View {
        modifier(TipFrameReporter(id: id, active: active))
    }

    /// Слой подсказок поверх приложения. `blocked` — открыт лист, плеер, клавиатура или панель спрятана: слой молчит.
    /// `lift` — высота нижней панели: плашка «Показать, что где?» стоит над ней.
    func onboardingTips(blocked: Bool, lift: CGFloat) -> some View {
        overlay { OnboardingTipsLayer(blocked: blocked, lift: lift) }
    }
}

/// Тексты подсказок — те же, что на ПК (`ONBOARDING_TIPS` в `windows/src/lib/onboarding-core.ts`).
enum OnboardingTipText {
    nonisolated static func title(_ id: String) -> String {
        switch id {
        case "search": "Поиск"
        case "mix": "Sonar Mix"
        case "library": "Любимые и плейлисты"
        case "player": "Плеер"
        case "settings": "Настройки"
        case "sync": "Синк и пульт"
        default: ""
        }
    }

    nonisolated static func text(_ id: String) -> String {
        switch id {
        case "search": "Ищет сразу по всем подключённым сервисам, результаты идут одним списком."
        case "mix": "Своя волна под настроение. Дизлайк подсказывает ей, что тебе не подходит."
        case "library": "Свои списки из разных сервисов. Плейлисты сервисов можно перенести к себе."
        case "player": "Тексты песен, свой звук для каждого трека и очередь."
        case "settings": "Качество звука, переходы между треками, тема под обложку и сведение."
        case "sync": "iPhone и ПК видят одно и то же, а телефон работает пультом для ПК."
        default: ""
        }
    }
}

/// Паузы подсказок.
enum TipTiming {
    /// Нет ни одного видимого элемента дольше этого — подсказки заканчиваются (как `NONE_GRACE_MS` на ПК).
    nonisolated static let noAnchorGrace: Duration = .milliseconds(1500)
    /// Плашка «Показать, что где?» появляется не сразу: шаг 2 ещё закрывается.
    nonisolated static let offerDelay: Duration = .milliseconds(500)
    /// Экран ещё перестраивается: VoiceOver дочитывает прежнее, потом фокус на новую подсказку.
    nonisolated static let focusDelay: Duration = .milliseconds(350)
}

/// Геометрия подсказок: что считается «на экране», где вырез и с какой стороны от него карточка.
enum TipLayout {
    /// Запас вокруг элемента: вырез чуть шире него.
    nonisolated static let holePadding: CGFloat = Sp.s2
    /// Зазор между вырезом и карточкой.
    nonisolated static let cardGap: CGFloat = Sp.s3
    nonisolated static let maxCardWidth: CGFloat = 360
    nonisolated static let maxRadius: CGFloat = 20

    /// Элемент на экране: рамка не пустая и целиком внутри экрана (допуск 1 pt). Частично ушедший за край — не виден.
    nonisolated static func isVisible(_ rect: CGRect, in screen: CGRect) -> Bool {
        guard rect.width > 0, rect.height > 0 else { return false }
        return screen.insetBy(dx: -1, dy: -1).contains(rect)
    }

    /// Вырез: рамка элемента с запасом, но не за краем экрана.
    nonisolated static func hole(for rect: CGRect, in screen: CGRect) -> CGRect {
        rect.insetBy(dx: -holePadding, dy: -holePadding).intersection(screen)
    }

    /// Карточка над вырезом, если он в нижней половине экрана (таб-бар, мини-плеер), иначе под ним.
    nonisolated static func cardAbove(_ hole: CGRect, in screen: CGRect) -> Bool {
        hole.midY > screen.midY
    }

    /// Скругление выреза: у узкого элемента — капсула, у широкого — не больше `maxRadius`.
    nonisolated static func radius(_ hole: CGRect) -> CGFloat {
        min(maxRadius, min(hole.width, hole.height) / 2)
    }
}

/// Затемнение с вырезом: весь экран минус скруглённый прямоугольник (заливка even-odd). Вырез едет плавно.
struct TipDim: Shape {
    var hole: CGRect

    var animatableData: AnimatablePair<AnimatablePair<CGFloat, CGFloat>, AnimatablePair<CGFloat, CGFloat>> {
        get { .init(.init(hole.origin.x, hole.origin.y), .init(hole.size.width, hole.size.height)) }
        set {
            hole = CGRect(x: newValue.first.first, y: newValue.first.second,
                          width: newValue.second.first, height: newValue.second.second)
        }
    }

    func path(in rect: CGRect) -> Path {
        var path = Path(rect)
        let radius = TipLayout.radius(hole)
        path.addRoundedRect(in: hole, cornerSize: CGSize(width: radius, height: radius), style: .continuous)
        return path
    }
}

/// Слой подсказок: читает рамки элементов, переводит их в координаты слоя и рисует то, что просит `OnboardingStore`
/// (`tips` — подсветка с карточкой, `tipsOffer` — плашка над панелью).
struct OnboardingTipsLayer: View {
    let blocked: Bool
    let lift: CGFloat

    private var store: OnboardingStore { .shared }

    var body: some View {
        ZStack {
            if !blocked {
                switch store.step {
                case .some(.tips):
                    GeometryReader { proxy in
                        let screen = CGRect(origin: .zero, size: proxy.size)
                        let origin = proxy.frame(in: .global).origin
                        let rects = TipFrames.shared.frames.compactMapValues { global -> CGRect? in
                            let rect = global.offsetBy(dx: -origin.x, dy: -origin.y)
                            return TipLayout.isVisible(rect, in: screen) ? rect : nil
                        }
                        OnboardingTipSpotlight(rects: rects, screen: screen)
                    }
                    .ignoresSafeArea()
                case .some(.tipsOffer):
                    OnboardingTipOffer(lift: lift)
                default:
                    EmptyView()
                }
            }
        }
    }
}

/// Подсвеченный элемент и карточка рядом. Что показывать, решает ядро: первая не показанная подсказка с видимым элементом.
private struct OnboardingTipSpotlight: View {
    let rects: [String: CGRect]
    let screen: CGRect

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Подсказка на экране. Пока её элемент на месте, не прыгаем к другой, даже если раньше по порядку появился новый.
    @State private var current: String?

    private struct Signature: Equatable {
        var visible: [String]
        var seen: [String]
    }

    private var store: OnboardingStore { .shared }

    private var visibleIDs: [String] { OnboardingCore.tipIDs.filter { rects[$0] != nil } }

    private func choose() -> String? {
        if let current, !store.seenTips.contains(current), rects[current] != nil { return current }
        return store.pickTip { rects[$0] != nil }
    }

    /// То, что рисуем: выбранная подсказка, если она ещё валидна (между сменой данных и `onChange` кадр не врёт).
    private var shown: String? {
        guard let current, rects[current] != nil, !store.seenTips.contains(current) else { return nil }
        return current
    }

    var body: some View {
        ZStack {
            if let id = shown, let rect = rects[id] {
                content(id: id, rect: rect)
                    .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.22), value: shown)
        .onChange(of: Signature(visible: visibleIDs, seen: store.seenTips), initial: true) { _, _ in
            current = choose()
        }
        .task(id: shown == nil) {
            // Подсказывать нечего (элементов нет на экране): ждём, не вернётся ли элемент, и заканчиваем, а не висим молча
            guard shown == nil else { return }
            try? await Task.sleep(for: TipTiming.noAnchorGrace)
            guard !Task.isCancelled, shown == nil, store.tipsOn else { return }
            store.finish()
        }
    }

    @ViewBuilder
    private func content(id: String, rect: CGRect) -> some View {
        let hole = TipLayout.hole(for: rect, in: screen)
        let above = TipLayout.cardAbove(hole, in: screen)
        let seen = store.seenTips
        let rest = visibleIDs.filter { !seen.contains($0) }.count
        // «Меньше движения»: новый вид — другой id, значит прежний гаснет, а новый проявляется на месте
        let place = reduceMotion ? id : "spot"

        ZStack {
            TipDim(hole: hole)
                .fill(Color.black.opacity(0.62), style: FillStyle(eoFill: true))
                .contentShape(Rectangle())
                // клик по затемнению ничего не делает: подсказку закрывают кнопки карточки
                .onTapGesture {}
                .accessibilityHidden(true)
            RoundedRectangle(cornerRadius: TipLayout.radius(hole), style: .continuous)
                .strokeBorder(Theme.accent, lineWidth: 1.5)
                .frame(width: hole.width, height: hole.height)
                .position(x: hole.midX, y: hole.midY)
                .allowsHitTesting(false)
                .accessibilityHidden(true)
        }
        .id(place)
        .animation(reduceMotion ? nil : Motion.spring, value: hole)

        VStack(spacing: 0) {
            if above { Spacer(minLength: 0) }
            TipCard(id: id, n: seen.count + 1, total: seen.count + rest, last: rest <= 1,
                    onNext: { store.advanceTip(id) { rects[$0] != nil } },
                    onSkip: { store.finish(explicitSkip: true) })
                .id(id)
                .transition(.opacity)
            if !above { Spacer(minLength: 0) }
        }
        .padding(above ? .bottom : .top, above ? screen.height - hole.minY + TipLayout.cardGap : hole.maxY + TipLayout.cardGap)
        .padding(.horizontal, Sp.gutter)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// Карточка подсказки. Для VoiceOver — модальная, фокус на тексте подсказки.
private struct TipCard: View {
    let id: String
    let n: Int
    let total: Int
    let last: Bool
    let onNext: @MainActor () -> Void
    let onSkip: @MainActor () -> Void

    @AccessibilityFocusState private var textFocused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s3) {
            VStack(alignment: .leading, spacing: Sp.s1) {
                Text(t(OnboardingTipText.title(id)))
                    .sonarFont(.sub)
                    .foregroundStyle(Theme.text)
                Text(t(OnboardingTipText.text(id)))
                    .sonarFont(.body)
                    .foregroundStyle(Theme.textSecondary)
                    .lineSpacing(2)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .accessibilityElement(children: .combine)
            .accessibilityFocused($textFocused)

            HStack(spacing: Sp.s1) {
                Text(t("{n} из {total}", ["n": "\(n)", "total": "\(total)"]))
                    .sonarFont(.meta, mono: true)
                    .foregroundStyle(Theme.textTertiary)
                Spacer(minLength: Sp.s2)
                TipButton(title: t("Пропустить"), filled: false, action: onSkip)
                TipButton(title: last ? t("Готово") : t("Дальше"), filled: true, action: onNext)
            }
        }
        .padding(Sp.s4)
        .frame(maxWidth: TipLayout.maxCardWidth, alignment: .leading)
        .tipSurface()
        .accessibilityAddTraits(.isModal)
        .task(id: id) {
            // экран ещё перестраивается: даём VoiceOver дочитать прежнее и ставим фокус на новую подсказку
            try? await Task.sleep(for: TipTiming.focusDelay)
            textFocused = true
        }
    }
}

/// Плашка для старого аккаунта: «Показать, что где?» — «Не надо» (поток пройден) / «Показать». Появляется не сразу:
/// шаг 2 ещё закрывается.
private struct OnboardingTipOffer: View {
    let lift: CGFloat

    @Environment(ChromeState.self) private var chrome
    @Environment(Router.self) private var router
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var ready = false

    private var store: OnboardingStore { .shared }

    /// Подсказки стоят на настоящем интерфейсе: сначала Главная с развёрнутой панелью и корнем, прокрученным к началу.
    private func accept() {
        chrome.select(.home)
        router.goToTop(.home)
        store.acceptOffer()
    }

    var body: some View {
        VStack {
            Spacer(minLength: 0)
            if ready {
                VStack(alignment: .leading, spacing: Sp.s3) {
                    Text(t("Показать, что где?"))
                        .sonarFont(.sub)
                        .foregroundStyle(Theme.text)
                    HStack(spacing: Sp.s2) {
                        TipButton(title: t("Не надо"), filled: false, wide: true) { store.declineOffer() }
                        TipButton(title: t("Показать"), filled: true, wide: true) { accept() }
                    }
                }
                .padding(Sp.s4)
                .frame(maxWidth: TipLayout.maxCardWidth, alignment: .leading)
                .tipSurface()
                .accessibilityElement(children: .contain)
                .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
            }
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.bottom, lift + Sp.s2)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .animation(reduceMotion ? .easeInOut(duration: 0.2) : Motion.spring, value: ready)
        .task {
            try? await Task.sleep(for: TipTiming.offerDelay)
            ready = true
        }
    }
}

/// Кнопка карточки: 44 pt по высоте. `filled` — акцентная капсула, иначе текст.
private struct TipButton: View {
    let title: String
    let filled: Bool
    var wide = false
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .sonarFont(.small, weight: .semibold)
                .foregroundStyle(filled ? Theme.accentInk : Theme.textSecondary)
                .padding(.horizontal, filled || wide ? Sp.s4 : Sp.s3)
                .frame(maxWidth: wide ? .infinity : nil, minHeight: 44)
                .background(filled ? Theme.accent : (wide ? Theme.plate : .clear), in: Capsule())
                .contentShape(Capsule())
        }
        .buttonStyle(PressableStyle())
    }
}

private extension View {
    /// Непрозрачная поверхность карточки: под ней затемнённый интерфейс, стекло здесь стало бы серой кашей.
    func tipSurface() -> some View {
        let shape = RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous)
        return background(shape.fill(Theme.background).overlay(shape.fill(Theme.plate)))
            .overlay(shape.strokeBorder(Theme.line))
    }
}
