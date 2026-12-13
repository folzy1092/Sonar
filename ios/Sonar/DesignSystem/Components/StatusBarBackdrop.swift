import SwiftUI

extension View {
    /// Полоса фона на высоту строки состояния. Нужна экранам со скрытой навигационной панелью, у которых прокрутка
    /// идёт во весь экран: без неё строки уезжают под часы и «остров» и просвечивают сквозь них. У экранов, где шапка
    /// стоит вне прокрутки (чаты, `SettingsScreen`), или со штатной панелью навигации полоса уже есть — не ставить.
    ///
    /// `page: true` — для экранов на фоне приложения (`.pageBackground()` или прозрачных поверх `AppBackdrop` в
    /// `RootView`): в полосе рисуется тот же `AppBackdrop` с той же геометрией, что и под экраном, — свечение или
    /// картинка идут под часами без шва. Плоский `Theme.background` (`page: false`) — для экранов с обычным фоном.
    /// `enabled: false` — полосу не закрашивать (страница с цветом сверху: под часами видно её же цвет, без шва).
    func statusBarBackdrop(page: Bool = false, enabled: Bool = true) -> some View {
        overlay(alignment: .top) {
            if !enabled {
                EmptyView()
            } else if page {
                PageStatusBarStrip()
            } else {
                Theme.background
                    .frame(height: 0)
                    .ignoresSafeArea(edges: .top)
                    .allowsHitTesting(false)
            }
        }
    }
}

/// Верхняя безопасная зона, закрашенная тем же `AppBackdrop`, что и страница: фон растянут на кадр экрана вместе с
/// безопасными зонами (как в `pageBackground`) и обрезан по высоте верхнего отступа.
private struct PageStatusBarStrip: View {
    var body: some View {
        GeometryReader { proxy in
            let insets = proxy.safeAreaInsets
            AppBackdrop()
                .frame(width: proxy.size.width, height: proxy.size.height + insets.top + insets.bottom)
                .frame(height: insets.top, alignment: .top)
                .clipped()
                .offset(y: -insets.top)
        }
        .allowsHitTesting(false)
    }
}
