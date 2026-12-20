import SwiftUI

extension View {
    /// Шапка занимает свое место в безопасной зоне окна. В ScrollView попадают только
    /// обложка и треки: даже открытое поле поиска не уезжает под часы при прокрутке.
    func playlistToolbar<Bar: View>(@ViewBuilder _ bar: () -> Bar) -> some View {
        VStack(spacing: 0) {
            VStack(spacing: 0, content: bar)
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 8)
                .padding(.bottom, 4)
            self
        }
    }
}
