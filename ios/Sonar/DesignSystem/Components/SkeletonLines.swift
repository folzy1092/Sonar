import SwiftUI

/// Заглушка вместо «Загружаю…»: пара серых полос на месте текста. Без мерцания и бегущего блика,
/// поэтому «Уменьшение движения» ничего не меняет; VoiceOver по-прежнему говорит «Загружаю…».
struct SkeletonLines: View {
    var lines: Int = 2

    var body: some View {
        VStack(alignment: .leading, spacing: Sp.s2) {
            ForEach(0 ..< lines, id: \.self) { index in
                Capsule()
                    .fill(Theme.raised.opacity(0.6))
                    .frame(height: 12)
                    .padding(.trailing, index == lines - 1 && lines > 1 ? 72 : 0)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(t("Загружаю…"))
    }
}
