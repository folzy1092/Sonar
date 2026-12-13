import SwiftUI

/// Плавный цвет сверху страницы системного списка (Любимые, Скачанные, Недавние): у каждого свой, чтобы страницы
/// не были одинаково чёрными. Рисуется поверх `AppBackdrop` и уходит в фон к 60 % высоты. Без линий и колец.
/// Несколько цветов перетекают слева направо (у Любимых — обложки последних лайков), один цвет — ровный.
struct ListGlow: View {
    let colors: [Color]
    /// Обложки (у Любимых — трёх последних лайков): есть — вместо градиента они сами, размытые и перетекающие друг в друга.
    var covers: [String] = []

    var body: some View {
        if covers.isEmpty { gradient } else { ListMelt(covers: covers) }
    }

    @ViewBuilder private var gradient: some View {
        let peak = Theme.isLight ? 0.40 : 0.62
        let row = colors.count > 1 ? colors : [colors.first ?? .clear, colors.first ?? .clear]
        LinearGradient(colors: row, startPoint: .leading, endPoint: .trailing)
            .mask(
                LinearGradient(
                    stops: [
                        .init(color: .black.opacity(peak), location: 0),
                        .init(color: .black.opacity(peak * 0.42), location: 0.30),
                        .init(color: .black.opacity(0), location: 0.62),
                    ],
                    startPoint: .top, endPoint: .bottom)
            )
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

/// Тот же цвет в полосе строки состояния: `statusBarBackdrop(page: true)` закрашивает её плоским фоном приложения,
/// поэтому цвет дорисовывается поверх с той же геометрией (кадр экрана вместе с безопасными зонами), без шва под часами.
struct ListGlowStrip: View {
    let colors: [Color]
    var covers: [String] = []

    var body: some View {
        GeometryReader { proxy in
            let insets = proxy.safeAreaInsets
            ListGlow(colors: colors, covers: covers)
                .frame(width: proxy.size.width, height: proxy.size.height + insets.top + insets.bottom)
                .frame(height: insets.top, alignment: .top)
                .clipped()
                .offset(y: -insets.top)
        }
        .allowsHitTesting(false)
    }
}

/// «Расплав» (макет владельца 2026-12-13): настоящие обложки, сильно размытые, перетекают друг в друга сверху страницы
/// и тают в фон к половине высоты. Только обложки пользователя, без пятен и свечений от себя.
struct ListMelt: View {
    let covers: [String]
    private static let height: CGFloat = 460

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
            .mask(LinearGradient(stops: [.init(color: .black, location: 0.5), .init(color: .clear, location: 1)],
                                 startPoint: .top, endPoint: .bottom))
            .frame(maxHeight: .infinity, alignment: .top)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}
