import SwiftUI

/// Лист «Стиль» в Виде: готовые стили, свои сохранённые (применить / удалить) и «Сохранить как свой стиль» —
/// текущие оси становятся стилем под своим именем (ПК `pages/settings/Style.svelte`, формат —
/// `Core/Appearance/CustomStyles.swift`). Лист не закрывается сам — видно, как меняется вид.
struct StylePickerSheet: View {
    @Environment(SettingsStore.self) private var settings
    @State private var naming = false
    @State private var name = ""
    @State private var pendingDelete: CustomStyle?

    /// Какой стиль отмечен: готовый или свой, если его поверхность совпадает с текущей; иначе никакой («Свой»).
    @MainActor
    static func selectedID(_ settings: SettingsStore, customs: [CustomStyle]) -> String {
        let id = settings.string(LookKey.style)
        let surface = Surface(rawValue: settings.string(LookKey.surface)) ?? .classic
        if let preset = StylePreset.named(id), preset.surface == surface { return id }
        if let own = CustomStyles.named(id, in: customs), own.surface == surface { return id }
        return ""
    }

    var body: some View {
        let customs = CustomStyles.load(settings)
        let selected = Self.selectedID(settings, customs: customs)
        ScrollView {
            VStack(spacing: 0) {
                ForEach(StylePreset.all) { preset in
                    Button {
                        apply(preset)
                    } label: {
                        row(title: preset.title, subtitle: "Поверхность «\(preset.surface.title)»", on: selected == preset.id)
                    }
                    .buttonStyle(PressableStyle(scale: 0.98))
                    .accessibilityAddTraits(selected == preset.id ? .isSelected : [])
                }
                ForEach(customs) { own in
                    HStack(spacing: 0) {
                        Button {
                            CustomStyles.apply(own, settings)
                            Haptics.select()
                        } label: {
                            row(title: own.name, subtitle: "Поверхность «\(own.surface.title)»", on: selected == own.styleID)
                        }
                        .buttonStyle(PressableStyle(scale: 0.98))
                        .accessibilityAddTraits(selected == own.styleID ? .isSelected : [])
                        Button {
                            pendingDelete = own
                        } label: {
                            SonarIcon(.trash, size: 22)
                                .foregroundStyle(Theme.textSecondary)
                                .frame(width: 56, height: 84)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(PressableStyle(scale: 0.9))
                        .accessibilityLabel(t("Удалить"))
                    }
                    .transition(.opacity)
                }
                Button {
                    name = ""
                    naming = true
                } label: {
                    HStack(spacing: 22) {
                        SonarIcon(.plus, size: 26).foregroundStyle(Theme.text)
                            .frame(width: 34)
                        Text(t("Сохранить как свой стиль"))
                            .sonarFont(.body, weight: .medium)
                            .foregroundStyle(Theme.text)
                        Spacer()
                    }
                    .padding(.horizontal, 26)
                    .frame(height: 74)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.98))
            }
            .padding(.vertical, 8)
            .background(Theme.raised.opacity(0.6), in: RoundedRectangle(cornerRadius: 26, style: .continuous))
            .padding(.horizontal, Theme.gutter)
            .padding(.top, 34)
            .padding(.bottom, 24)
            .animation(Motion.spring, value: selected)
            .animation(Motion.spring, value: customs.count)
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .presentationCornerRadius(30)
        .presentationBackground(Theme.background)
        .alert(t("Сохранить как свой стиль"), isPresented: $naming) {
            TextField(t("Название стиля"), text: $name)
            Button(t("Сохранить")) {
                CustomStyles.save(name: name, fallbackName: t("Мой стиль {n}", ["n": String(customs.count + 1)]), settings)
                Haptics.select()
            }
            Button(t("Отмена"), role: .cancel) {}
        }
        .alert(pendingDelete?.name ?? "", isPresented: Binding(get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } })) {
            Button(t("Удалить"), role: .destructive) {
                if let own = pendingDelete { CustomStyles.delete(own.styleID, settings) }
                pendingDelete = nil
            }
            Button(t("Отмена"), role: .cancel) { pendingDelete = nil }
        }
    }

    /// Готовый стиль ставит все оси, как ПК `theme.applyStyle`.
    private func apply(_ preset: StylePreset) {
        for (key, value) in preset.axes { settings.set(key, value) }
        settings.set(LookKey.style, .string(preset.id))
        Haptics.select()
    }

    private func row(title: String, subtitle: String, on: Bool) -> some View {
        HStack(spacing: 22) {
            SonarIcon(.layers, size: 26).foregroundStyle(Theme.text)
                .frame(width: 34)
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .sonarFont(.body, weight: .medium)
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                Text(subtitle)
                    .sonarFont(.small)
                    .foregroundStyle(Theme.textSecondary)
                    .lineLimit(1)
            }
            Spacer()
            SonarIcon(.check, size: 26)
                .foregroundStyle(Theme.accent)
                .opacity(on ? 1 : 0)
                .scaleEffect(on ? 1 : 0.5)
        }
        .padding(.leading, 26)
        .padding(.trailing, 12)
        .frame(height: 84)
        .contentShape(Rectangle())
    }
}
