import SwiftUI
import AVKit

/// Применяется только в отдельной сборке интерфейса. Профиль и настройки
/// основного приложения не меняются даже при параллельной установке.
enum VisualBeta {
    #if SONAR_VISUAL_BETA
    static let enabled = true
    #else
    static let enabled = false
    #endif

    @MainActor static var accent: Color {
        guard SettingsStore.shared.bool(LookKey.coverTheme), ThemeStore.shared.coverAccent == nil else { return Theme.accent }
        return Theme.isLight ? Color(red: 0.73, green: 0.22, blue: 0.08) :
            Color(red: 1, green: 0.52, blue: 0.37)
    }
}

struct VisualPageTitle: View {
    let key: String
    init(_ key: String) { self.key = key }

    var body: some View {
        Text(t(key))
            .font(.largeTitle.bold())
            .foregroundStyle(Theme.text)
            .multilineTextAlignment(.leading)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, minHeight: 52, alignment: .leading)
            .accessibilityAddTraits(.isHeader)
    }
}

extension View {
    @ViewBuilder func visualTool() -> some View {
        if VisualBeta.enabled {
            self.frame(width: 44, height: 44)
                .background(Theme.raised, in: Circle())
                .contentShape(Circle())
        } else { self }
    }
}

/// Системный выбор наушников и AirPlay, доступный и без разрешения на поиск по сети.
struct AudioRouteButton: UIViewRepresentable {
    let tint: UIColor

    func makeUIView(context: Context) -> AVRoutePickerView {
        AVRoutePickerView()
    }

    func updateUIView(_ view: AVRoutePickerView, context: Context) {
        view.tintColor = tint
        view.activeTintColor = UIColor(VisualBeta.accent)
    }
}
