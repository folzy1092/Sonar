import SwiftUI

/// Свой «потянуть вниз — обновить» (COMMUNITY Э9 п.1) вместо системного `.refreshable`: круглая стрелка в маленьком
/// тёмном круге по центру сверху. Тянешь — дуга дорисовывается и поворачивается; на пороге головка стрелки
/// пружинкой крупнеет («отпускай»); отпустил — стрелка крутится, пока идёт загрузка, потом круг сжимается и
/// пропадает. Не дотянул — всё уходит обратно вместе с прокруткой. «Меньше движения» — без вращения.
/// Ставится на экран со `ScrollView` (первая прокрутка в иерархии). `enabled == false` (офлайн) — жест не срабатывает.
extension View {
    /// `topInset` — отступ кружка от верха (экран с заголовком над прокруткой — высота заголовка).
    func pullRefresh(enabled: Bool = true, topInset: CGFloat = Sp.s2, action: @escaping @MainActor () async -> Void) -> some View {
        modifier(PullRefreshModifier(enabled: enabled, topInset: topInset, action: action))
    }
}

private struct PullRefreshModifier: ViewModifier {
    let enabled: Bool
    let topInset: CGFloat
    let action: @MainActor () async -> Void
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    /// Насколько вытянули за верх, точки.
    @State private var pull: Double = 0
    @State private var loading = false
    /// Когда началась загрузка — от него крутится стрелка.
    @State private var loadingSince = Date()
    /// Угол стрелки в момент, когда отпустили, — крутилка продолжает с него, без рывка.
    @State private var releaseAngle: Double = 0

    private var shown: Bool { loading || (enabled && pull > PullRefreshMath.showFrom) }

    func body(content: Content) -> some View {
        content
            .onScrollGeometryChange(for: Double.self) { geometry in
                Double(max(0, -(geometry.contentOffset.y + geometry.contentInsets.top)))
            } action: { _, value in
                pull = value
            }
            .onScrollPhaseChange { old, new in
                guard old == .interacting, new != .interacting,
                      PullRefreshMath.shouldRefresh(pull: pull, enabled: enabled, loading: loading) else { return }
                start()
            }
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

    private func start() {
        Haptics.tap()
        releaseAngle = reduceMotion ? 0 : PullRefreshMath.angle(pull)
        loadingSince = Date()
        loading = true
        Task { @MainActor in
            await action()
            loading = false
        }
    }

    private var indicator: some View {
        TimelineView(.animation(paused: scenePhase != .active || !loading || reduceMotion)) { context in
            let elapsed = context.date.timeIntervalSince(loadingSince)
            let spinning = reduceMotion ? releaseAngle : PullRefreshMath.spinAngle(elapsed: elapsed, from: releaseAngle)
            let angle = loading ? spinning : (reduceMotion ? 0 : PullRefreshMath.angle(pull))
            RefreshArrow(arc: loading ? PullRefreshMath.fullArc : PullRefreshMath.arc(pull),
                         head: loading || reduceMotion ? 1 : PullRefreshMath.headScale(pull))
                .stroke(Theme.text, style: StrokeStyle(lineWidth: 2.2, lineCap: .round, lineJoin: .round))
                .frame(width: 18, height: 18)
                .rotationEffect(.degrees(angle))
                .frame(width: Ctl.m, height: Ctl.m)
                .background(Circle().fill(Color.black.opacity(0.72)))
                .overlay(Circle().stroke(Theme.text.opacity(0.08), lineWidth: 1))
                .shadow(color: .black.opacity(0.3), radius: 8, y: 3)
                .opacity(loading ? 1 : PullRefreshMath.opacity(pull))
                .animation(reduceMotion ? nil : .spring(response: 0.25, dampingFraction: 0.5), value: PullRefreshMath.isReady(pull))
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
        let radius = Double(min(rect.width, rect.height) / 2)
        let cx = Double(rect.midX), cy = Double(rect.midY)
        let start = -Double.pi / 2
        let end = start + arc * 2 * .pi
        path.addArc(center: CGPoint(x: cx, y: cy), radius: CGFloat(radius), startAngle: .radians(start), endAngle: .radians(end),
                    clockwise: false)
        // головка: две короткие линии от конца дуги назад, поперёк касательной
        let tipX = cx + radius * cos(end), tipY = cy + radius * sin(end)
        let tangentX = -sin(end), tangentY = cos(end)
        let normalX = cos(end), normalY = sin(end)
        let size = radius * 0.62 * head
        let tip = CGPoint(x: tipX, y: tipY)
        for side in [-1.0, 1.0] {
            let wingX = tipX - tangentX * size + normalX * size * 0.8 * side
            let wingY = tipY - tangentY * size + normalY * size * 0.8 * side
            path.move(to: tip)
            path.addLine(to: CGPoint(x: wingX, y: wingY))
        }
        return path
    }
}
