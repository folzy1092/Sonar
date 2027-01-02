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
    static let listArt: CGFloat = 112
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

struct VisualListHeading<Artwork: View, Tools: View>: View {
    let title: String
    let detail: String
    @ViewBuilder var artwork: Artwork
    @ViewBuilder var tools: Tools
    @Environment(\.dynamicTypeSize) private var textSize

    var body: some View {
        let layout = textSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: Sp.s3))
            : AnyLayout(HStackLayout(alignment: .center, spacing: Sp.s4))
        layout {
            artwork
                .frame(width: VisualBeta.listArt, height: VisualBeta.listArt)
                .background(Theme.raised.opacity(0.4), in: RoundedRectangle(cornerRadius: 14))
            VStack(alignment: .leading, spacing: Sp.s1) {
                Text(verbatim: title)
                    .textSelection(.enabled)
                    .sonarFont(.h2, weight: .bold)
                    .foregroundStyle(Theme.text)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                if !detail.isEmpty {
                    Text(verbatim: detail)
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                HStack(spacing: Sp.s1) { tools }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }.padding(.top, Sp.s3)
    }
}

struct VisualPlayActions: View {
    let pausedOnTap: Bool
    let listen: () -> Void
    let shuffle: () -> Void
    @Environment(\.dynamicTypeSize) private var textSize

    var body: some View {
        let layout = textSize > .xLarge ? AnyLayout(VStackLayout(spacing: Sp.s2)) : AnyLayout(HStackLayout(spacing: Sp.s2))
        layout {
            action(pausedOnTap ? .pause : .play, pausedOnTap ? "Пауза" : "Слушать", listen)
            action(.shuffle, "Перемешать", shuffle)
        }
        .padding(.top, Sp.s4)
    }

    private func action(_ icon: IconName, _ title: String, _ perform: @escaping () -> Void) -> some View {
        Button(action: perform) {
            HStack(spacing: Sp.s2) {
                SonarIcon(icon, filled: true, size: 17)
                Text(t(title)).sonarFont(.body, weight: .semibold).multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.horizontal, Sp.s2)
            .padding(.vertical, Sp.s2)
            .frame(maxWidth: .infinity, minHeight: 46)
            .foregroundStyle(VisualBeta.accent)
            .background(Theme.raised.opacity(0.92), in: RoundedRectangle(cornerRadius: 13, style: .continuous))
        }
        .buttonStyle(PressableStyle())
    }
}

struct VisualGenreLabel: View {
    let name: String
    let index: Int
    @Environment(\.dynamicTypeSize) private var size
    private static let colors: [Color] = [
        Color(red: 0.85, green: 0.15, blue: 0.4), Color(red: 0.77, green: 0.24, blue: 0.08),
        Color(red: 0.26, green: 0.29, blue: 0.85), Color(red: 0.49, green: 0.18, blue: 0.63),
        Color(red: 0.0, green: 0.46, blue: 0.42), Color(red: 0.43, green: 0.27, blue: 0.19)
    ]
    private static let symbols = ["mic.fill", "guitars.fill", "waveform", "headphones", "pianokeys", "music.quarternote.3"]

    var body: some View {
        let ink = Self.colors[index % Self.colors.count]
        Text(verbatim: name)
            .font(.headline.bold())
            .multilineTextAlignment(.leading)
            .foregroundStyle(.white)
            .fixedSize(horizontal: false, vertical: true)
            .padding(Sp.s3)
            .frame(maxWidth: .infinity, minHeight: size.isAccessibilitySize ? 104 : 114, alignment: .bottomLeading)
            .background {
                ZStack(alignment: .topTrailing) {
                    LinearGradient(colors: [ink, ink.opacity(0.68)], startPoint: .topTrailing, endPoint: .bottomLeading)
                    Image(systemName: Self.symbols[index % Self.symbols.count])
                        .font(.system(size: 57, weight: .semibold))
                        .foregroundStyle(.white.opacity(size.isAccessibilitySize ? 0.2 : 0.56))
                        .rotationEffect(.degrees(index.isMultiple(of: 2) ? -15 : 12))
                        .padding(.top, 10).padding(.trailing, 14)
                        .accessibilityHidden(true)
                    LinearGradient(colors: [.clear, .black.opacity(0.45)], startPoint: .center, endPoint: .bottom)
                }.background(Color.black)
            }
            .clipShape(RoundedRectangle(cornerRadius: 15, style: .continuous))
    }
}

struct ManualServiceOptions<Content: View>: View {
    var hint: String? = nil
    @ViewBuilder var content: Content
    @State private var expanded = false

    var body: some View {
        if VisualBeta.enabled {
            DisclosureGroup(isExpanded: $expanded) {
                VStack(spacing: 0) {
                    content
                    if let hint {
                        Text(t(hint)).sonarFont(.small).foregroundStyle(Theme.textSecondary)
                            .fixedSize(horizontal: false, vertical: true).padding(.bottom, Sp.s3)
                    }
                }
            } label: {
                Text(t("Вручную"))
                    .sonarFont(.body)
                    .foregroundStyle(Theme.textSecondary)
                    .frame(minHeight: 44)
            }
            .tint(VisualBeta.accent)
            .padding(.horizontal, Sp.s4)
        } else { content }
    }
}

struct VisualSongHeader: View {
    let track: Track
    @Environment(\.dynamicTypeSize) private var size
    var body: some View {
        HStack(spacing: Sp.s3) {
            CoverImage(url: track.coverURL, cornerRadius: 10)
                .frame(width: 60, height: 60)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Sp.s1) {
                Text(verbatim: track.title).font(.headline).foregroundStyle(Theme.text)
                    .textSelection(.enabled)
                Text(verbatim: track.artist).font(.subheadline).foregroundStyle(Theme.textSecondary)
                    .textSelection(.enabled)
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            if !size.isAccessibilitySize, let id = ServiceRegistry.service(of: track.ref), id != .local {
                SonarIcon(LibraryServices.icon(id), size: 21)
                    .foregroundStyle(Theme.textSecondary)
                    .accessibilityLabel(t(ServiceRegistry.info(id).name))
            }
        }
    }
}

/// Точка входа для пустых разделов аккаунта. Состояние гостя и офлайн независимы.
struct VisualAccountEntry: View {
    @State private var presented = false
    @State private var account = AccountStore.shared
    @Environment(OfflineMode.self) private var offline

    var body: some View {
        if VisualBeta.enabled && !account.signedIn && !offline.isOn {
            Button { presented = true } label: {
                Label(t("Войти или создать аккаунт"), systemImage: "person.crop.circle")
                    .font(.body.weight(.semibold)).foregroundStyle(VisualBeta.accent)
                    .multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .sheet(isPresented: $presented) { AuthGateView() }
            .onChange(of: account.signedIn) { _, signed in if signed { presented = false } }
        }
    }
}
