import SwiftUI

/// Капсула «Тест Free ×» сверху приложения, пока Dev тестирует как бесплатный пользователь (`DeepAccess`).
/// Нажатие — выход из режима (как ПК `app/FreeTestChip.svelte`). В полном плеере не видна: он поверх.
struct FreeTestChip: View {
    var body: some View {
        Button {
            SonarDeep.setTestFree(false)
            Haptics.tap()
        } label: {
            HStack(spacing: 6) {
                Text(t("Тест Free"))
                    .sonarFont(.meta, weight: .semibold)
                SonarIcon(.close, size: 12)
            }
            .foregroundStyle(Theme.accentInk)
            .padding(.horizontal, 12)
            .frame(minHeight: 28)
            .background(Theme.accent, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(PressableStyle())
        .accessibilityLabel(t("Выйти из режима тестирования Free"))
        .accessibilityHint(t("Режим тестирования Free. Нажми, чтобы выйти"))
    }
}
