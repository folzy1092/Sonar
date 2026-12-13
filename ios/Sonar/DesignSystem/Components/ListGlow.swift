import SwiftUI

/// Плавный цвет сверху страницы системного списка (Любимые, Скачанные, Недавние): у каждого свой, чтобы страницы
/// не были одинаково чёрными. Рисуется поверх `AppBackdrop` и уходит в фон к 60 % высоты. Без линий и колец.
struct ListGlow: View {
    let color: Color

    var body: some View {
        LinearGradient(
            stops: [
                .init(color: color.opacity(Theme.isLight ? 0.40 : 0.62), location: 0),
                .init(color: color.opacity(Theme.isLight ? 0.16 : 0.26), location: 0.30),
                .init(color: color.opacity(0), location: 0.62),
            ],
            startPoint: .top, endPoint: .bottom)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }
}

/// Тот же цвет в полосе строки состояния: `statusBarBackdrop(page: true)` закрашивает её плоским фоном приложения,
/// поэтому цвет дорисовывается поверх с той же геометрией (кадр экрана вместе с безопасными зонами), без шва под часами.
struct ListGlowStrip: View {
    let color: Color

    var body: some View {
        GeometryReader { proxy in
            let insets = proxy.safeAreaInsets
            ListGlow(color: color)
                .frame(width: proxy.size.width, height: proxy.size.height + insets.top + insets.bottom)
                .frame(height: insets.top, alignment: .top)
                .clipped()
                .offset(y: -insets.top)
        }
        .allowsHitTesting(false)
    }
}
