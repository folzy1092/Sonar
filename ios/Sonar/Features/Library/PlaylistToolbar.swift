import SwiftUI

extension View {
    /// ScrollView учитывает высоту кнопок и открытого поиска в начальном отступе.
    /// При прокрутке строки проходят под ними, а промежутки остаются доступны для жестов.
    func playlistToolbar<Bar: View>(@ViewBuilder _ bar: () -> Bar) -> some View {
        safeAreaInset(edge: .top, spacing: 0) {
            VStack(spacing: 0, content: bar)
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 8)
                .padding(.bottom, 4)
                .environment(\.isFloatingHeader, true)
        }
        // Оставляем под часами фон страницы, в том числе свечение системных списков.
        .clipped()
    }
}
