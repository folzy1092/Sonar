import SwiftUI

enum PlayerColumnWidth {
    static func queue(window: CGFloat, regular: Bool, largeText: Bool) -> CGFloat {
        let column: CGFloat = largeText ? 456 : 408
        guard regular, window >= column + (largeText ? 560 : 480) else { return 0 }
        return column
    }
}

/// Плеер всегда первый в одном HStack. Изменение ширины не пересоздаёт его состояние.
struct PlayerColumns<Primary: View, Side: View>: View {
    let queueWidth: CGFloat
    @ViewBuilder let primary: () -> Primary
    @ViewBuilder let queue: () -> Side

    var body: some View {
        HStack(spacing: 0) {
            primary().frame(maxWidth: .infinity)
            if queueWidth > 0 {
                queue()
                    .frame(width: queueWidth)
                    .clipped()
            }
        }
    }
}
