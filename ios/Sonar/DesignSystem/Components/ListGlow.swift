import SwiftUI

/// Плавный цвет сверху страницы системного списка (Любимые, Скачанные, Недавние): у каждого свой, чтобы страницы
/// не были одинаково чёрными. Рисуется поверх `AppBackdrop` и уходит в фон к 60 % высоты. Без линий и колец.
/// Несколько цветов перетекают слева направо (у Любимых — обложки последних лайков), один цвет — ровный.
struct ListGlow: View {
    let colors: [Color]

    var body: some View {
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

    var body: some View {
        GeometryReader { proxy in
            let insets = proxy.safeAreaInsets
            ListGlow(colors: colors)
                .frame(width: proxy.size.width, height: proxy.size.height + insets.top + insets.bottom)
                .frame(height: insets.top, alignment: .top)
                .clipped()
                .offset(y: -insets.top)
        }
        .allowsHitTesting(false)
    }
}
