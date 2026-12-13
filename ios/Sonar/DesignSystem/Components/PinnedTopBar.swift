import SwiftUI

// На Android «Назад» закреплён и так: общая шапка `NavHeader` в `android/.../app/nav/Nav.kt` лежит поверх любого вложенного экрана.
extension View {
    /// Закреплённая верхняя панель («‹» слева, «⋯» справа) поверх длинного списка (просьба владельца 2026-12-12: в
    /// плейлисте на 500 треков кнопка «Назад» уезжала вместе со списком).
    ///
    /// Вешать **прямо на `ScrollView`** (после остальных модификаторов прокрутки, до `pageBackground`): панель ловит
    /// его сдвиг. Панель всегда стоит на своём месте — под строкой состояния, с полями `Theme.gutter`, сверху 8 — то
    /// есть ровно там, где кнопки и были в начале страницы; в самой прокрутке на их месте лежит `PinnedBarSlot`
    /// (пустое место такого же размера), поэтому двойной кнопки нет ни в покое, ни при прокрутке. Когда страницу
    /// пролистали, под панелью плавно проявляется размытая подложка, чтобы кнопки читались поверх обложек и строк.
    /// `visible: false` — панель скрыта (режим выбора: вместо неё ✕ / ✓ в самой прокрутке).
    func pinnedTopBar<Bar: View>(visible: Bool = true, @ViewBuilder _ bar: () -> Bar) -> some View {
        modifier(PinnedTopBar(visible: visible, bar: bar()))
    }
}

/// Пустое место под закреплённую кнопку: держит раскладку шапки в прокрутке и не ловит касания.
struct PinnedBarSlot: View {
    var width: CGFloat? = ListenCapsuleMetrics.circleSide
    var height: CGFloat = ListenCapsuleMetrics.circleSide

    var body: some View {
        Color.clear
            .frame(width: width, height: height)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

private struct PinnedTopBar<Bar: View>: ViewModifier {
    let visible: Bool
    let bar: Bar
    /// Пролистали дальше шапки — показать подложку.
    @State private var scrolled = false

    /// Прокрутка (pt), после которой подложка проявляется: шапка с «‹» уже начала уезжать под панель.
    private static var threshold: CGFloat { 12 }
    /// Высота подложки: панель (до 52) + отступ сверху 8 + плавный спад.
    private static var scrimHeight: CGFloat { 88 }

    func body(content: Content) -> some View {
        content
            .onScrollGeometryChange(for: Bool.self) { $0.contentOffset.y + $0.contentInsets.top > Self.threshold } action: { _, now in
                if scrolled != now { withAnimation(Motion.quick) { scrolled = now } }
            }
            .overlay(alignment: .top) {
                if visible {
                    ZStack(alignment: .top) {
                        // подложка начинается от самого верха экрана, а не от границы безопасной зоны: иначе под часами
                        // она есть, а ниже — нет, и на цветном фоне виден шов по прямоугольнику
                        GeometryReader { proxy in
                            Rectangle()
                                .fill(.ultraThinMaterial)
                                .mask(
                                    LinearGradient(stops: [.init(color: .black, location: 0),
                                                           .init(color: .black, location: 0.6),
                                                           .init(color: .clear, location: 1)],
                                                   startPoint: .top, endPoint: .bottom)
                                )
                                .frame(height: Self.scrimHeight + proxy.safeAreaInsets.top)
                                .offset(y: -proxy.safeAreaInsets.top)
                        }
                        .frame(height: Self.scrimHeight)
                        .opacity(scrolled ? 1 : 0)
                        .allowsHitTesting(false)
                        bar
                            .padding(.horizontal, Theme.gutter)
                            .padding(.top, 8)
                    }
                    .transition(.opacity)
                }
            }
    }
}
