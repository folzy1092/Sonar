import SwiftUI

extension View {
    /// Полоса фона на высоту строки состояния. Нужна экранам со скрытой навигационной панелью, у которых прокрутка
    /// идёт во весь экран: без неё строки уезжают под часы и «остров» и просвечивают сквозь них. У экранов, где шапка
    /// стоит вне прокрутки (чаты, `SettingsScreen`), или со штатной панелью навигации полоса уже есть — не ставить.
    func statusBarBackdrop() -> some View {
        overlay(alignment: .top) {
            Theme.background
                .frame(height: 0)
                .ignoresSafeArea(edges: .top)
                .allowsHitTesting(false)
        }
    }
}
