import SwiftUI
import UIKit

// Общие детали экранов Профиль → Плеер (Аудио, Вид плеера, Очередь, Жесты) — в том же виде, что
// «Мини-плеер» (`MiniPlayerSettingsView`): круглая «Назад» и название в капсуле, карточки поверхности 2,
// строки с подписью значения, выбор — нижним листом с галочкой цветом темы. Значки — MingCute.

/// Страница настроек: шапка остаётся сверху, прокручиваются только карточки.
struct PlayerSettingsPage<Content: View>: View {
    let title: String
    var centeredTitle = false
    @ViewBuilder var content: Content
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            if VisualBeta.enabled {
                VisualBackTitle(title: title)
            } else {
                ZStack {
                    HStack(spacing: 12) {
                        CircleButton(icon: .back, label: t("навигация::Назад"), chromeMaterial: true) { dismiss() }
                        if centeredTitle {
                            Capsule().fill(Color.clear)
                                .frame(maxWidth: .infinity)
                                .frame(height: 52)
                                .background { GlassFill(shape: Capsule()) }
                                .accessibilityHidden(true)
                        } else {
                            titleLabel
                                .frame(maxWidth: .infinity)
                                .frame(height: 52)
                                .background { GlassFill(shape: Capsule()) }
                        }
                    }
                    if centeredTitle {
                        titleLabel
                            .padding(.horizontal, ListenCapsuleMetrics.circleSide + 12)
                            .frame(maxWidth: .infinity)
                            .allowsHitTesting(false)
                    }
                }
                .padding(.horizontal, Theme.gutter)
                .padding(.top, 8)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    content
                }
                .padding(.horizontal, VisualBeta.enabled ? Sp.gutter : Theme.gutter)
                .padding(.top, VisualBeta.enabled ? Sp.s3 : 18)
                .padding(.bottom, BottomChrome.rootListInset)
            }
            .scrollIndicators(.hidden)
        }
        .background(Theme.background.ignoresSafeArea())
        .toolbar(.hidden, for: .navigationBar)
    }

    private var titleLabel: some View {
        Text(title)
            .sonarFont(.sub, weight: .semibold)
            .foregroundStyle(Theme.textSecondary)
            .lineLimit(1)
            .accessibilityAddTraits(.isHeader)
    }
}

/// Карточка с заголовком сверху и пояснением снизу.
struct PlayerCard<Content: View>: View {
    var title: String?
    var footer: String?
    @ViewBuilder var content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let title {
                Text(title)
                    .settingCaption()
            }
            VStack(spacing: 0) {
                content
            }
            .padding(.vertical, VisualBeta.enabled ? 0 : 6)
            .optionSurface()
            if let footer {
                Text(footer)
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textTertiary)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 6)
            }
        }
    }
}

/// Тумблер: значок, название, пояснение.
struct PlayerToggleRow: View {
    let icon: IconName
    let title: String
    var subtitle: String?
    @Binding var isOn: Bool

    var body: some View {
        Toggle(isOn: Binding(get: { isOn }, set: { value in
            withAnimation(Motion.spring) { isOn = value }
            Haptics.select()
        })) {
            HStack(spacing: VisualBeta.enabled ? Sp.s3 : 16) {
                SonarIcon(icon, filled: isOn, size: VisualBeta.enabled ? 21 : 24)
                    .foregroundStyle(isOn ? (VisualBeta.enabled ? VisualBeta.accent : Theme.accent) : Theme.textSecondary)
                    .frame(width: VisualBeta.enabled ? 24 : 30)
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                        .sonarFont(.body)
                        .foregroundStyle(Theme.text)
                    if let subtitle {
                        Text(subtitle)
                            .sonarFont(.meta)
                            .foregroundStyle(Theme.textSecondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        }
        .tint(VisualBeta.enabled ? VisualBeta.accent : Theme.accent)
        .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 20)
        .padding(.vertical, VisualBeta.enabled ? 10 : 12)
    }
}

/// Строка-выбор: название и текущее значение, справа значок значения; тап — лист выбора.
struct PlayerPickRow: View {
    let title: String
    let value: String
    let icon: IconName
    var enabled = true
    let action: @MainActor () -> Void

    var body: some View {
        Button(action: action) {
            LookRowLabel(title: title, value: value, icon: icon)
        }
        .buttonStyle(PressableStyle(scale: 0.99))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.45)
    }
}

/// Вариант для листа и плиток.
struct ChoiceItem: Identifiable, Equatable {
    let id: String
    let icon: IconName
    let title: String
    var subtitle: String?
    /// Недоступно (дистанционное отключение функции): не нажимается, бледнее; выбранное значение не меняется.
    var disabled = false
}

extension PlayerChoice {
    var item: ChoiceItem { ChoiceItem(id: rawValue, icon: icon, title: title) }
}

/// Нижний лист выбора одного значения (как `OptionSheet` мини-плеера): у выбранного — галочка.
struct ChoiceSheet: View {
    var title: String?
    let items: [ChoiceItem]
    let selected: String
    let pick: @MainActor (String) -> Void
    @Environment(\.dismiss) private var dismiss

    /// Высота листа под число пунктов.
    static func height(_ count: Int, title: Bool = true, subtitles: Bool = false) -> CGFloat {
        CGFloat(count) * VisualBeta.choiceHeight(subtitles) + (title ? 110 : 70)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if let title {
                Text(title)
                    .sonarFont(.sub, weight: .semibold)
                    .foregroundStyle(Theme.text)
                    .padding(.horizontal, 8)
            }
            VStack(spacing: 0) {
                ForEach(items) { item in
                    row(item)
                }
            }
            .padding(.vertical, 8)
            .optionSurface()
        }
        .padding(.horizontal, Theme.gutter)
        .padding(.top, 30)
        .frame(maxHeight: .infinity, alignment: .top)
        .scrollableChoices()
        .animation(Motion.spring, value: selected)
    }

    private func row(_ item: ChoiceItem) -> some View {
        let on = item.id == selected
        return Button {
            pick(item.id)
            Haptics.select()
            // выбор видно (галочка) — и лист уходит сам
            Task {
                try? await Task.sleep(for: .milliseconds(220))
                dismiss()
            }
        } label: {
            HStack(spacing: VisualBeta.enabled ? Sp.s3 : 22) {
                SonarIcon(item.icon, filled: on, size: VisualBeta.enabled ? 21 : 26)
                    .foregroundStyle(on ? Theme.accent : Theme.text)
                    .frame(width: 34)
                VStack(alignment: .leading, spacing: 3) {
                    Text(item.title)
                        .sonarFont(.body, weight: .medium)
                        .foregroundStyle(Theme.text)
                    if let subtitle = item.subtitle {
                        Text(subtitle)
                            .sonarFont(.small)
                            .foregroundStyle(Theme.textSecondary)
                            .lineLimit(VisualBeta.enabled ? nil : 2)
                    }
                }
                Spacer()
                SonarIcon(.check, size: VisualBeta.enabled ? 21 : 26)
                    .foregroundStyle(Theme.accent)
                    .opacity(on ? 1 : 0)
                    .scaleEffect(on ? 1 : 0.5)
            }
            .padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 24)
            .frame(minHeight: VisualBeta.choiceHeight(item.subtitle != nil))
            .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle(scale: 0.98))
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

extension View {
    /// Лист выбора в общем виде.
    func choiceSheet<Item: Identifiable, Sheet: View>(item: Binding<Item?>, height: @escaping (Item) -> CGFloat,
                                                      @ViewBuilder content: @escaping (Item) -> Sheet) -> some View {
        sheet(item: item) { value in
            content(value)
                .presentationDetents([.height(height(value))])
                .presentationDragIndicator(.visible)
                .presentationCornerRadius(30)
                .presentationBackground(Theme.background)
        }
    }
}

/// Плитки вариантов в ряд (стиль плеера, качество): выбранная — светлее, значок заполнен.
struct ChoiceTiles: View {
    let items: [ChoiceItem]
    let selected: String
    @Environment(\.dynamicTypeSize) private var tileType
    var height: CGFloat = 100
    let pick: @MainActor (String) -> Void

    var body: some View {
        let layout = VisualBeta.enabled && tileType.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: Sp.s2)) : AnyLayout(HStackLayout(spacing: 10))
        layout {
            ForEach(items) { item in
                let on = item.id == selected
                Button {
                    pick(item.id)
                    Haptics.select()
                } label: {
                    VStack(spacing: 8) {
                        SonarIcon(item.icon, filled: on, size: 28)
                        Text(item.title)
                            .sonarFont(.small, weight: .semibold)
                            .lineLimit(VisualBeta.enabled ? 2 : 1)
                            .minimumScaleFactor(0.75)
                        if let subtitle = item.subtitle {
                            Text(subtitle)
                                .sonarFont(.meta)
                                .foregroundStyle(Theme.textSecondary)
                                .lineLimit(VisualBeta.enabled ? 2 : 1)
                                .minimumScaleFactor(0.7)
                        }
                    }
                    .foregroundStyle(on ? Theme.text : Theme.textSecondary)
                    .padding(.horizontal, 6)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: VisualBeta.enabled ? min(height, 84) : height)
                    .background(VisualBeta.enabled ? (on ? VisualBeta.accent.opacity(0.12) : Color.clear) : (on ? Theme.raisedHigh : Theme.raised.opacity(0.6)),
                                in: RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 22, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: VisualBeta.enabled ? 16 : 22, style: .continuous)
                        .strokeBorder(on ? (VisualBeta.enabled ? VisualBeta.accent : Theme.accent.opacity(0.7)) : .clear, lineWidth: 1.5))
                }
                .buttonStyle(PressableStyle(scale: 0.95))
                .disabled(item.disabled)
                .opacity(item.disabled ? 0.4 : 1)
                .accessibilityAddTraits(on ? .isSelected : [])
            }
        }
        .animation(Motion.spring, value: selected)
    }
}

/// Тонкий разделитель внутри карточки.
struct PlayerRowDivider: View {
    var body: some View {
        Rectangle().fill(Theme.line).frame(height: 1).padding(.horizontal, VisualBeta.enabled ? Sp.s4 : 22)
    }
}
