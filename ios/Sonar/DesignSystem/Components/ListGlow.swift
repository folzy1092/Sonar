import Observation
import SwiftUI

/// Плавный цвет сверху страницы системного списка (Любимые, Скачанные, Недавние): у каждого свой, чтобы страницы
/// не были одинаково чёрными. Рисуется поверх `AppBackdrop`, уходит в фон у кнопки «Слушать» (`reach`) и едет вместе
/// с содержимым при прокрутке (`scroll`), а не стоит на экране. Без линий и колец.
/// Несколько цветов перетекают слева направо (у Любимых — обложки последних лайков), один цвет — ровный.
struct ListGlow: View {
    /// Высота от верха экрана до нижнего края кнопки «Слушать»: ниже цвета нет, строки лежат на тёмном фоне.
    static let reach: CGFloat = 440

    let colors: [Color]
    /// Обложки (у Любимых — трёх последних лайков): есть — вместо градиента они сами, размытые и перетекающие друг в друга.
    var covers: [String] = []
    /// Насколько прокручен список (≥ 0): свечение уезжает вверх на столько же.
    var scroll: CGFloat = 0

    var body: some View {
        Group {
            if covers.isEmpty { gradient } else { ListMelt(covers: covers) }
        }
        .offset(y: -max(0, scroll))
    }

    @ViewBuilder private var gradient: some View {
        let peak = Theme.isLight ? 0.40 : 0.62
        let row = colors.count > 1 ? colors : [colors.first ?? .clear, colors.first ?? .clear]
        LinearGradient(colors: row, startPoint: .leading, endPoint: .trailing)
            .mask(
                LinearGradient(
                    stops: [
                        .init(color: .black.opacity(peak), location: 0),
                        .init(color: .black.opacity(peak * 0.42), location: 0.35),
                        .init(color: .black.opacity(0), location: 1),
                    ],
                    startPoint: .top, endPoint: .bottom)
            )
            .frame(height: Self.reach)
            .frame(maxHeight: .infinity, alignment: .top)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

/// Тот же цвет в полосе строки состояния: `statusBarBackdrop(page: true)` закрашивает её плоским фоном приложения,
/// поэтому цвет дорисовывается поверх с той же геометрией (кадр экрана вместе с безопасными зонами), без шва под часами.
struct ListGlowStrip: View {
    let colors: [Color]
    var covers: [String] = []
    var scroll: CGFloat = 0

    var body: some View {
        GeometryReader { proxy in
            let insets = proxy.safeAreaInsets
            ListGlow(colors: colors, covers: covers, scroll: scroll)
                .frame(width: proxy.size.width, height: proxy.size.height + insets.top + insets.bottom)
                .frame(height: insets.top, alignment: .top)
                .clipped()
                .offset(y: -insets.top)
        }
        .allowsHitTesting(false)
    }
}

/// «Расплав» (макет владельца 2026-12-13): настоящие обложки, сильно размытые, перетекают друг в друга сверху страницы
/// и тают в фон у кнопки «Слушать». Только обложки пользователя, без пятен и свечений от себя.
struct ListMelt: View {
    let covers: [String]
    private static let height: CGFloat = ListGlow.reach

    var body: some View {
        GeometryReader { proxy in
            let w = proxy.size.width
            let side = w * 0.64
            let step = covers.count > 1 ? (w * 1.3 - side) / CGFloat(covers.count - 1) : 0
            ZStack(alignment: .topLeading) {
                ForEach(Array(covers.enumerated()), id: \.offset) { index, url in
                    CoverImage(url: url, cornerRadius: 0)
                        .frame(width: side, height: Self.height)
                        .blur(radius: 34)
                        .saturation(1.35)
                        .brightness(Theme.isLight ? 0.05 : -0.12)
                        .offset(x: -w * 0.18 + CGFloat(index) * step, y: -40)
                }
            }
            .frame(width: w, height: Self.height, alignment: .topLeading)
            .clipped()
            .opacity(Theme.isLight ? 0.7 : 1)
            .mask(LinearGradient(stops: [.init(color: .black, location: 0.4), .init(color: .clear, location: 1)],
                                 startPoint: .top, endPoint: .bottom))
            .frame(maxHeight: .infinity, alignment: .top)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

/// Смещение прокрутки списка для свечения. Отдельный объект, чтобы покадровое изменение перерисовывало только свечение,
/// а не весь экран с сотнями строк.
@MainActor @Observable final class GlowScroll {
    var y: CGFloat = 0

    /// Дальше `ListGlow.reach` свечения на экране уже нет — не перерисовываем зря.
    func update(_ offset: CGFloat) {
        let v = min(max(offset, 0), ListGlow.reach + 80)
        if v != y { y = v }
    }
}

/// Свечение, привязанное к прокрутке: читает `GlowScroll` в своём `body`, экран-владелец от него не зависит.
struct ScrollingGlow: View {
    let colors: [Color]
    var covers: [String] = []
    let scroll: GlowScroll
    var strip = false

    var body: some View {
        if strip {
            ListGlowStrip(colors: colors, covers: covers, scroll: scroll.y)
        } else {
            ListGlow(colors: colors, covers: covers, scroll: scroll.y).ignoresSafeArea()
        }
    }
}
