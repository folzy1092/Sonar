import SwiftUI

/// Свой «потянуть вниз — обновить» (COMMUNITY Э9 п.1) вместо системного `.refreshable`: круглая стрелка в маленьком
/// тёмном круге по центру сверху. Тянешь — дуга дорисовывается и поворачивается; на пороге головка стрелки
/// пружинкой крупнеет («отпускай»); отпустил — стрелка крутится, пока идёт загрузка, потом круг сжимается и
/// пропадает. Не дотянул — всё уходит обратно вместе с прокруткой. «Меньше движения» — без вращения.
/// Ставится на экран со `ScrollView` (первая прокрутка в иерархии). `enabled == false` (офлайн) — жест не срабатывает.
extension View {
    /// `topInset` — отступ кружка от верха (экран с заголовком над прокруткой — высота заголовка).
    /// Отмену работы при уходе разрешает только экран с безопасной обработкой CancellationError.
    /// Остальные сохраняют прежний жизненный цикл запроса (например, обновление альбома с сообщением об ошибке).
    func pullRefresh(enabled: Bool = true, topInset: CGFloat = Sp.s2, cancelOnExit: Bool = false,
                     action: @escaping @MainActor () async -> Void) -> some View {
        modifier(PullRefreshModifier(enabled: enabled, topInset: topInset, cancelOnExit: cancelOnExit, action: action))
    }
}

private struct PullRefreshModifier: ViewModifier {
    let enabled: Bool
    let topInset: CGFloat
    let cancelOnExit: Bool
    let action: @MainActor () async -> Void
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Насколько вытянули за верх, точки.
    @State private var pull: Double = 0
    @State private var interacting = false
    @State private var loading = false
    @State private var refreshTask: Task<Void, Never>?
    @State private var refreshToken: UUID?
    /// Когда началась загрузка — от него крутится стрелка.
    @State private var loadingSince = Date()
    /// Угол стрелки в момент, когда отпустили, — крутилка продолжает с него, без рывка.
    @State private var releaseAngle: Double = 0

    private var shown: Bool {
        PullRefreshMath.isVisible(pull: pull, enabled: enabled, interacting: interacting, loading: loading)
    }

    func body(content: Content) -> some View {
        content
            .onScrollGeometryChange(for: Double.self) { geometry in
                Double(max(0, -(geometry.contentOffset.y + geometry.contentInsets.top)))
            } action: { _, value in
                if interacting && !loading { pull = value }
            }
            .onScrollPhaseChange { old, new, context in
                let geometry = context.geometry
                let distance = Double(max(0, -(geometry.contentOffset.y + geometry.contentInsets.top)))
                if new == .interacting {
                    interacting = enabled && !loading
                    pull = interacting ? distance : 0
                    return
                }
                guard old == .interacting else { return }
                if interacting && PullRefreshMath.shouldRefresh(pull: distance, enabled: enabled, loading: loading) {
                    start(pull: distance)
                }
                // Нативный ScrollView сам возвращает контент; отскок не является новым жестом.
                interacting = false
                pull = 0
            }
            .onChange(of: enabled) { _, enabled in
                if !enabled { reset() }
            }
            .onDisappear { reset() }
            .overlay(alignment: .top) {
                ZStack {
                    if shown {
                        indicator
                            .transition(reduceMotion ? .opacity : .scale(scale: 0.2).combined(with: .opacity))
                    }
                }
                .animation(.easeOut(duration: 0.22), value: shown)
                .padding(.top, topInset)
                .allowsHitTesting(false)
            }
    }

    private func start(pull: Double) {
        Haptics.tap()
        releaseAngle = reduceMotion ? 0 : PullRefreshMath.angle(pull)
        loadingSince = Date()
        loading = true
        let token = UUID()
        refreshToken = token
        refreshTask = Task { @MainActor in
            await action()
            guard refreshToken == token else { return }
            refreshToken = nil
            refreshTask = nil
            loading = false
            pullReset()
        }
    }

    private func pullReset() {
        interacting = false
        pull = 0
    }

    private func reset() {
        pullReset()
        // Не превращаем уход с общего экрана в ошибку его существующей загрузки.
        guard cancelOnExit else { return }
        // Отменённая загрузка не может поздним завершением скрыть новый индикатор.
        refreshToken = nil
        refreshTask?.cancel()
        refreshTask = nil
        loading = false
    }

    private var indicator: some View {
        TimelineView(.animation(paused: scenePhase != .active || !loading || reduceMotion)) { context in
            let elapsed = context.date.timeIntervalSince(loadingSince)
            let spinning = reduceMotion ? 0 : PullRefreshMath.spinAngle(elapsed: elapsed, from: releaseAngle)
            let angle = loading ? spinning : (reduceMotion ? 0 : PullRefreshMath.angle(pull))
            let head = loading || reduceMotion ? 1 : PullRefreshMath.headScale(pull)
            RefreshArrow(arc: loading ? PullRefreshMath.fullArc : PullRefreshMath.arc(pull), head: head)
                .stroke(Theme.text, style: StrokeStyle(lineWidth: 2.2, lineCap: .round, lineJoin: .round))
                .frame(width: 22, height: 22)
                .animation(reduceMotion || loading ? nil : .spring(response: 0.25, dampingFraction: 0.7), value: head)
                .rotationEffect(.degrees(angle))
                // Никакой пружины на угол TimelineView (его значение проходит через 360°).
                .transaction { if loading || reduceMotion { $0.animation = nil } }
                .frame(width: Ctl.m, height: Ctl.m)
                .background(Circle().fill(Color.black.opacity(0.72)))
                .overlay(Circle().stroke(Theme.text.opacity(0.08), lineWidth: 1))
                .shadow(color: .black.opacity(0.3), radius: 8, y: 3)
                .opacity(loading ? 1 : PullRefreshMath.opacity(pull))
        }
        .accessibilityLabel(t("Обновляю"))
    }
}

/// Круглая стрелка обновления: дуга `arc` (доля круга) от верха по часовой, на конце — головка-галочка
/// размером `head`. Свои пути, без SF Symbols.
struct RefreshArrow: Shape {
    var arc: Double
    var head: Double

    var animatableData: AnimatablePair<Double, Double> {
        get { AnimatablePair(arc, head) }
        set {
            arc = newValue.first
            head = newValue.second
        }
    }

    func path(in rect: CGRect) -> Path {
        var path = Path()
        guard arc > 0.01 else { return path }
        let geometry = PullRefreshMath.arrowGeometry(diameter: Double(min(rect.width, rect.height)), arc: arc, head: head)
        let end = -Double.pi / 2 + min(PullRefreshMath.fullArc, max(0, arc)) * 2 * .pi
        let center = CGPoint(x: rect.midX, y: rect.midY)
        func point(_ point: CGPoint) -> CGPoint {
            CGPoint(x: center.x + point.x, y: center.y + point.y)
        }
        path.addArc(center: center, radius: CGFloat(geometry.radius), startAngle: .degrees(-90), endAngle: .radians(end),
                    clockwise: false)
        path.addLine(to: point(geometry.tip))
        path.move(to: point(geometry.innerWing))
        path.addLine(to: point(geometry.tip))
        path.addLine(to: point(geometry.outerWing))
        return path
    }
}
