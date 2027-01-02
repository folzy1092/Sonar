import SwiftUI
import UIKit

// Общие детали экранов Интерфейса (Вид, Вкладки, Профиль) — в стиле «Мини-плеера»
// (`MiniPlayerSettingsView`): шапка «‹ · Название», плитки, карточки со строками, нижние листы выбора.

/// Экран: закреплённые круглая «Назад» и капсула-заголовок, прокрутка (сворачивает нижнюю панель), прозрачный фон
/// поверх фона приложения.
struct LookScreen<Content: View>: View {
    let title: String
    @ViewBuilder var content: Content
    @Environment(ChromeState.self) private var chrome
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            if VisualBeta.enabled {
                VisualBackTitle(title: title)
            } else {
                HStack(spacing: 12) {
                    CircleButton(icon: .back, label: t("навигация::Назад"), chromeMaterial: true) { dismiss() }
                    Text(title)
                        .sonarFont(.sub, weight: .semibold)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                        .frame(maxWidth: .infinity)
                        .frame(height: 52)
                        .background { GlassFill(shape: Capsule()) }
                        .accessibilityAddTraits(.isHeader)
                }
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 8)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: VisualBeta.enabled ? Sp.s3 : 18) {
                    content
                }
                .padding(.horizontal, VisualBeta.enabled ? Sp.gutter : Theme.gutter)
                .padding(.top, VisualBeta.enabled ? Sp.s3 : 18)
                .padding(.bottom, BottomChrome.rootListInset)
            }
            .scrollIndicators(.hidden)
            .onScrollGeometryChange(for: CGFloat.self) { $0.contentOffset.y + $0.contentInsets.top } action: { _, offset in
                chrome.scrolled(to: offset)
            }
        }
        .pageBackground()
        .toolbar(.hidden, for: .navigationBar)
    }
}

/// Подпись над группой.
struct LookCaption: View {
    let text: String

    var body: some View {
        Text(text)
            .sonarFont(VisualBeta.enabled ? .sub : .small, weight: VisualBeta.enabled ? .bold : .semibold)
            .foregroundStyle(VisualBeta.enabled ? Theme.text : Theme.textSecondary)
            .padding(.leading, VisualBeta.enabled ? Sp.s1 : 6)
            .accessibilityAddTraits(.isHeader)
            .padding(.top, 4)
    }
}

/// Карточка со строками, как у мини-плеера.
struct LookCard<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        if VisualBeta.enabled {
            VisualSettingGroup { content }
        } else {
            VStack(spacing: 0) { content }
                .padding(.vertical, 6)
                .optionSurface()
        }
    }
}

/// Строка: название, текущее значение под ним, значок справа. Тап — лист выбора.
struct LookRow: View {
    let title: String
    let value: String
    let icon: IconName
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            LookRowLabel(title: title, value: value, icon: icon)
        }
        .buttonStyle(PressableStyle(scale: 0.99))
    }
}

struct LookRowLabel: View {
    let title: String
    let value: String
    let icon: IconName

    var body: some View {
        if VisualBeta.enabled {
            VisualSettingLabel(title: title, value: value, icon: icon)
        } else {
            HStack(spacing: 14) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .sonarFont(.body)
                        .foregroundStyle(Theme.text)
                    Text(value)
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                        .lineLimit(1)
                        .contentTransition(.opacity)
                }
                Spacer()
                SonarIcon(icon, size: 26).foregroundStyle(Theme.textSecondary)
            }
            .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 22)
            .frame(minHeight: VisualBeta.enabled ? 60 : 72)
            .contentShape(Rectangle())
        }
    }
}

/// Тумблер с подписью («Прозрачность — Включено (80%)»).
struct LookToggle: View {
    let title: String
    let value: String
    @Binding var isOn: Bool

    var body: some View {
        Toggle(isOn: $isOn.animation(Motion.spring)) {
            VStack(alignment: .leading, spacing: 3) {
                Text(title)
                    .sonarFont(.body)
                    .foregroundStyle(Theme.text)
                Text(value)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .contentTransition(.opacity)
            }
        }
        .tint(VisualBeta.enabled ? VisualBeta.accent : Theme.accent)
        .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 22)
        .frame(minHeight: VisualBeta.enabled ? 60 : 72)
    }
}

/// Ползунок с числом справа; значение пишется при отпускании и на ходу (вид меняется вживую).
struct LookSlider: View {
    let title: String
    let range: ClosedRange<Double>
    var step: Double = 1
    var unit = "%"
    @Binding var value: Double

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title)
                    .sonarFont(.body)
                    .foregroundStyle(Theme.text)
                Spacer()
                Text("\(Int(value.rounded()))\(unit)")
                    .sonarFont(.small, weight: .medium, mono: true)
                    .foregroundStyle(Theme.textSecondary)
                    .contentTransition(.numericText(value: value))
                    .animation(Motion.quick, value: value)
            }
            Slider(value: $value, in: range, step: step)
                .tint(VisualBeta.enabled ? VisualBeta.accent : Theme.accent)
        }
        .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 22)
        .padding(.vertical, VisualBeta.enabled ? 10 : 12)
    }
}

/// Плитка выбора со значком (Тема, Стиль вкладок): выбранная — светлее, значок залит.
struct LookTile: View {
    let icon: IconName
    let title: String
    var subtitle: String?
    let selected: Bool
    var width: CGFloat?
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: 8) {
                SonarIcon(icon, filled: selected, size: VisualBeta.enabled ? 23 : 28)
                Text(title)
                    .sonarFont(.small, weight: .semibold)
                    .lineLimit(VisualBeta.enabled ? 2 : 1)
                    .minimumScaleFactor(0.75)
                if let subtitle {
                    Text(subtitle)
                        .sonarFont(.meta)
                        .foregroundStyle(Theme.textSecondary)
                        .multilineTextAlignment(.center)
                        .lineLimit(2)
                }
            }
            .foregroundStyle(selected ? Theme.text : Theme.textSecondary)
            .padding(.horizontal, 8)
            .frame(width: width)
            .frame(maxWidth: width == nil ? .infinity : nil, minHeight: VisualBeta.enabled ? (subtitle == nil ? 70 : 94) : (subtitle == nil ? 96 : 118))
            .background(selected ? Theme.raisedHigh : Theme.raised.opacity(0.6),
                        in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 22, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 22, style: .continuous)
                .strokeBorder(selected ? (VisualBeta.enabled ? VisualBeta.accent : Theme.accent.opacity(0.7)) : .clear, lineWidth: 1.5))
        }
        .buttonStyle(PressableStyle(scale: 0.95))
        .accessibilityAddTraits(selected ? .isSelected : [])
        .animation(Motion.spring, value: selected)
    }
}

/// Вариант в листе выбора.
struct LookChoice: Identifiable {
    let id: String
    let title: String
    var subtitle: String?
    let icon: IconName
}

/// Нижний лист выбора (как `OptionSheet` мини-плеера): галочка цветом темы у выбранного. Лист не
/// закрывается сам — видно, как меняется вид; закрывается смахиванием.
struct LookChoiceSheet: View {
    let options: [LookChoice]
    let selected: String
    let pick: @MainActor (String) -> Void

    /// Высота листа под число вариантов.
    static func height(_ count: Int, subtitles: Bool = false) -> CGFloat {
        CGFloat(count) * VisualBeta.choiceHeight(subtitles) + 70
    }

    var body: some View {
        VStack(spacing: 0) {
            ForEach(options) { item in
                let on = item.id == selected
                Button {
                    pick(item.id)
                    Haptics.select()
                } label: {
                    HStack(spacing: VisualBeta.enabled ? Sp.s3 : 22) {
                        SonarIcon(item.icon, size: VisualBeta.enabled ? 21 : 26).foregroundStyle(Theme.text)
                            .frame(width: 34)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(item.title)
                                .sonarFont(.body, weight: .medium)
                                .foregroundStyle(Theme.text)
                            if let subtitle = item.subtitle {
                                Text(subtitle)
                                    .sonarFont(.small)
                                    .foregroundStyle(Theme.textSecondary)
                                    .lineLimit(VisualBeta.enabled ? nil : 1)
                            }
                        }
                        Spacer()
                        SonarIcon(.check, size: VisualBeta.enabled ? 21 : 26)
                            .foregroundStyle(Theme.accent)
                            .opacity(on ? 1 : 0)
                            .scaleEffect(on ? 1 : 0.5)
                    }
                    .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 26)
                    .frame(minHeight: VisualBeta.choiceHeight(item.subtitle != nil))
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.98))
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .padding(.vertical, 8)
        .optionSurface()
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 34)
        .frame(maxHeight: .infinity, alignment: .top)
        .scrollableChoices()
        .animation(Motion.spring, value: selected)
    }
}

extension View {
    /// Оформление нижнего листа, как у остальных листов Sonar.
    func lookSheet(height: CGFloat) -> some View {
        presentationDetents([.height(height)])
            .presentationDragIndicator(.visible)
            .presentationCornerRadius(30)
            .presentationBackground(Theme.background)
    }
}

// MARK: - Стекло

/// Та же поверхность, что у плеера: выбор материала/непрозрачности общий, роль сохраняет оттенок вкладок.
struct GlassFill<S: Shape>: View {
    let shape: S
    var adapted = false
    var overScrollingContent = false

    var body: some View {
        PlayerSurfaceFill(shape: shape, role: adapted ? .chromePalette : .chrome,
                          overScrollingContent: overScrollingContent)
    }
}

// MARK: - Фон приложения

/// Свой фон (`appearance.background = custom`): картинка из галереи, хранится на телефоне
/// (Application Support/Look/backdrop.jpg, сторона до 1600 px). В синк не уходит.
@MainActor
@Observable
final class BackdropStore {
    static let shared = BackdropStore()

    private(set) var image: UIImage?

    private static var fileURL: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appending(path: "Look", directoryHint: .isDirectory).appending(path: "backdrop.jpg")
    }

    init() {
        image = UIImage(contentsOfFile: Self.fileURL.path(percentEncoded: false))
    }

    /// Сохранить картинку (данные из PhotosPicker). false — не картинка или не записалось.
    @discardableResult
    func save(_ data: Data) -> Bool {
        guard let source = UIImage(data: data),
              let jpeg = Self.downscaled(source, maxSide: 1600).jpegData(compressionQuality: 0.82) else { return false }
        do {
            try FileManager.default.createDirectory(at: Self.fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            try jpeg.write(to: Self.fileURL, options: .atomic)
        } catch {
            return false
        }
        withAnimation(.easeInOut(duration: 0.45)) { image = UIImage(data: jpeg) }
        return true
    }

    func remove() {
        try? FileManager.default.removeItem(at: Self.fileURL)
        withAnimation(.easeInOut(duration: 0.45)) { image = nil }
    }

    static func downscaled(_ image: UIImage, maxSide: CGFloat) -> UIImage {
        let size = image.size
        let k = min(1, maxSide / max(size.width, size.height, 1))
        let target = CGSize(width: (size.width * k).rounded(), height: (size.height * k).rounded())
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        return UIGraphicsImageRenderer(size: target, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
    }
}

extension View {
    /// Фон экрана — фон приложения по Виду (`AppBackdrop`), непрозрачный: у каждой страницы стека свой,
    /// поэтому переходы «вперёд / назад» чистые, без просвечивания соседней страницы.
    func pageBackground() -> some View {
        background { AppBackdrop().ignoresSafeArea() }
    }
}

/// Фон под экранами (`appearance.background`): цвет темы; мягкое свечение цвета обложки сверху;
/// сама обложка, размытая и затемнённая; или своя картинка с затемнением. Затемнение и размытие —
/// `appearance.bg_dim` / `appearance.bg_blur`. Смена — плавно.
struct AppBackdrop: View {
    @Environment(SettingsStore.self) private var settings
    @Environment(PlaybackEngine.self) private var engine

    var body: some View {
        let mode = BackdropMode(rawValue: settings.string(LookKey.background)) ?? .coverColor
        let dim = min(0.9, max(0, settings.number(LookKey.bgDim, fallback: 0) / 100))
        let blur = min(40, max(0, settings.number(LookKey.bgBlur, fallback: 0)))
        let cover = mode.coverSource(engine.current?.coverURL)
        ZStack {
            Theme.background
            switch mode {
            case .standard:
                EmptyView()
            case .coverColor:
                LinearGradient(colors: [Theme.glow.opacity(ThemeStore.shared.isMono ? 0.1 : 0.24),
                                        Theme.glow.opacity(0.05), .clear],
                               startPoint: .top, endPoint: UnitPoint(x: 0.5, y: 0.6))
                    .transition(.opacity)
            case .cover:
                Group {
                    if let cover {
                        picture(CoverImage(url: cover, cornerRadius: 0), blur: 34 + blur, scrim: 0.5, dim: dim)
                            .id(cover)
                            .transition(.opacity)
                    }
                }
                .animation(.easeInOut(duration: 0.6), value: cover)
            case .custom:
                if let image = BackdropStore.shared.image {
                    picture(Image(uiImage: image).resizable().scaledToFill(), blur: blur, scrim: 0.32, dim: dim)
                        .transition(.opacity)
                }
            }
        }
        .animation(.easeInOut(duration: 0.45), value: mode)
        .accessibilityHidden(true)
    }

    /// Картинка во весь экран: размытие без прозрачных краёв, затемнение (в светлой теме — осветление)
    /// базовое + своё, снизу гуще — под мини-плеер и панель.
    private func picture(_ content: some View, blur: Double, scrim: Double, dim: Double) -> some View {
        GeometryReader { proxy in
            content
                .frame(width: proxy.size.width, height: proxy.size.height)
                .clipped()
                .blur(radius: blur, opaque: true)
                .overlay(Theme.scrim.opacity(scrim + (1 - scrim) * dim))
                .overlay(LinearGradient(colors: [.clear, Theme.background.opacity(0.55)],
                                        startPoint: UnitPoint(x: 0.5, y: 0.55), endPoint: .bottom))
        }
    }
}
