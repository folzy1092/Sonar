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

extension VisualBeta {
    static var artworkSide: CGFloat { enabled ? 166 : 220 }

    static func libraryColumns(_ size: DynamicTypeSize, enlarged: Bool) -> [GridItem] {
        guard enabled else { return Array(repeating: GridItem(.flexible(), spacing: 14), count: 2) }
        let minimum: CGFloat = size.isAccessibilitySize ? 240 : (enlarged || size > .xLarge ? 150 : 100)
        return [GridItem(.adaptive(minimum: minimum), spacing: Sp.s3)]
    }

    static func choiceHeight(_ subtitle: Bool) -> CGFloat {
        if enabled { return subtitle ? 68 : 52 }
        return subtitle ? 84 : 74
    }
}

/// Заголовок остаётся доступен при прокрутке. Длинное название может занять несколько строк.
struct VisualBackTitle: View {
    let title: String
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        HStack(spacing: Sp.s3) {
            Button { dismiss() } label: {
                SonarIcon(.back, size: 22).foregroundStyle(Theme.text).visualTool()
            }
            .accessibilityLabel(t("навигация::Назад"))
            .buttonStyle(PressableStyle(scale: 0.94))
            Text(title)
                .sonarFont(.h2, weight: .bold)
                .foregroundStyle(Theme.text)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityAddTraits(.isHeader)
        }
        .padding(.horizontal, Sp.gutter)
        .padding(.vertical, Sp.s1)
    }
}

struct VisualSettingLabel: View {
    let title: String
    let value: String
    let icon: IconName

    var body: some View {
        HStack(spacing: Sp.s3) {
            SonarIcon(icon, size: 21).foregroundStyle(VisualBeta.accent).frame(width: 24)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: Sp.s2) {
                    name.fixedSize()
                    Spacer(minLength: Sp.s1)
                    detail.fixedSize()
                }
                VStack(alignment: .leading, spacing: Sp.s1) {
                    name
                    detail
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
            }
            SonarIcon(.chevronRight, size: 14).foregroundStyle(Theme.textSecondary)
        }
        .padding(.horizontal, Sp.s4)
        .padding(.vertical, Sp.s2)
        .frame(minHeight: Ctl.l + Sp.s1)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private var name: some View {
        Text(title).sonarFont(.body).foregroundStyle(Theme.text)
    }

    private var detail: some View {
        Text(value).sonarFont(.small).foregroundStyle(Theme.textSecondary).contentTransition(.opacity)
    }
}

extension View {
    @ViewBuilder func settingsSurface() -> some View {
        if VisualBeta.enabled {
            self.background(Theme.raised.opacity(0.82), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        } else {
            self.background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: Theme.cardRadius, style: .continuous).strokeBorder(Theme.line))
        }
    }

    @ViewBuilder func optionSurface() -> some View {
        if VisualBeta.enabled {
            self.settingsSurface()
        } else {
            self.background(Theme.raised.opacity(0.6), in: RoundedRectangle(cornerRadius: 26, style: .continuous))
        }
    }

    @ViewBuilder func settingCaption() -> some View {
        if VisualBeta.enabled {
            self.sonarFont(.sub, weight: .bold).foregroundStyle(Theme.text)
                .padding(.leading, Sp.s1).accessibilityAddTraits(.isHeader)
        } else {
            self.sonarFont(.small, weight: .medium).foregroundStyle(Theme.textSecondary)
                .padding(.leading, Sp.s1)
        }
    }
}


extension View {
    @ViewBuilder func scrollableChoices() -> some View {
        if VisualBeta.enabled {
            ScrollView { self }.scrollBounceBehavior(.basedOnSize)
        } else { self }
    }
}

struct VisualSettingGroup<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        VStack(spacing: 0) {
            Group(subviews: content) { rows in
                ForEach(rows) { row in
                    if row.id != rows.first?.id { Divider().padding(.leading, Sp.s4) }
                    row
                }
            }
        }
        .settingsSurface()
    }
}
