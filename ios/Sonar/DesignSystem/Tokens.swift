import SwiftUI

// Сетка интерфейса iPhone (IOS_COMPACT Э3, макет `design/ios-compact/`) — та же шкала, что у ПК (`theme/tokens.css`):
// отступы `Sp` = `--sp-1…8`, кегли `TypeScale` = `--fs-*`, контролы `Ctl` = `--ctl-s/m/l`. Новые и переделанные экраны —
// только на них (тест `TokensTests` следит, чтобы в переведённых файлах не было системного шрифта с размером числом).
// Шкала общая — менять во всех местах: ПК `theme/tokens.css`, Android `android/app/src/main/java/com/folzy/sonar/ui/theme/Tokens.kt`.

/// Отступы: 4 · 8 · 12 · 16 · 24 · 32 · 48 · 64.
enum Sp {
    static let s1: CGFloat = 4
    static let s2: CGFloat = 8
    static let s3: CGFloat = 12
    static let s4: CGFloat = 16
    static let s5: CGFloat = 24
    static let s6: CGFloat = 32
    static let s7: CGFloat = 48
    static let s8: CGFloat = 64
    /// Поле экрана компактного вида.
    static let gutter: CGFloat = 20
}

/// Высота контролов: 32 · 40 · 48.
enum Ctl {
    static let s: CGFloat = 32
    static let m: CGFloat = 40
    static let l: CGFloat = 48
}

/// Кегли: у каждого — системный стиль, к которому он растёт при «Крупном тексте».
enum TypeScale: CaseIterable {
    case display, h2, sub, body, small, meta

    var size: CGFloat {
        switch self {
        case .display: 28
        case .h2: 24
        case .sub: 20
        case .body: 16
        case .small: 14
        case .meta: 12
        }
    }

    var weight: Font.Weight {
        switch self {
        case .display: .bold
        case .h2, .sub: .semibold
        case .body, .small, .meta: .regular
        }
    }

    var relative: Font.TextStyle {
        switch self {
        case .display: .largeTitle
        case .h2: .title
        case .sub: .title3
        case .body: .body
        case .small: .subheadline
        case .meta: .caption
        }
    }
}

/// Шрифт шкалы, который растёт вместе с системным «Крупным текстом» (`@ScaledMetric`).
private struct ScaledType: ViewModifier {
    @ScaledMetric private var size: CGFloat
    private let weight: Font.Weight
    private let mono: Bool

    init(_ scale: TypeScale, weight: Font.Weight?, mono: Bool) {
        _size = ScaledMetric(wrappedValue: scale.size, relativeTo: scale.relative)
        self.weight = weight ?? scale.weight
        self.mono = mono
    }

    func body(content: Content) -> some View {
        let font = Font.system(size: size, weight: weight)
        return content.font(mono ? font.monospacedDigit() : font)
    }
}

extension View {
    /// `.sonarFont(.body)`, `.sonarFont(.body, weight: .medium)`, `.sonarFont(.meta, mono: true)` — цифры одной ширины.
    func sonarFont(_ scale: TypeScale, weight: Font.Weight? = nil, mono: Bool = false) -> some View {
        modifier(ScaledType(scale, weight: weight, mono: mono))
    }
}

/// Заголовок раздела: `sub`, сверху 24, снизу 8.
struct SectionTitle: View {
    let text: String
    var trailing: (label: String, action: @MainActor () -> Void)?

    init(_ text: String, trailing: (label: String, action: @MainActor () -> Void)? = nil) {
        self.text = text
        self.trailing = trailing
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(text)
                .sonarFont(.sub)
                .foregroundStyle(Theme.text)
                .lineLimit(1)
            Spacer(minLength: Sp.s2)
            if let trailing {
                Button(action: trailing.action) {
                    Text(trailing.label)
                        .sonarFont(.small)
                        .foregroundStyle(Theme.textSecondary)
                }
                .buttonStyle(PressableStyle(scale: 0.96, haptic: false))
            }
        }
        .padding(.top, Sp.s5)
        .padding(.bottom, Sp.s2)
        .accessibilityAddTraits(.isHeader)
    }
}
