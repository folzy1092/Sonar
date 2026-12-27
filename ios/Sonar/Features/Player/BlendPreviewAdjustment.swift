import SwiftUI

struct PreviewAction: View {
    let title: String
    let selected, enabled: Bool
    let action: () -> Void

    init(_ title: String, selected: Bool = false, enabled: Bool = true, action: @escaping () -> Void) {
        self.title = title
        self.selected = selected
        self.enabled = enabled
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.subheadline.weight(.semibold))
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .foregroundStyle(selected ? Theme.background : Theme.text)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity, minHeight: 44)
                .background(selected ? Theme.text : Theme.card, in: RoundedRectangle(cornerRadius: 22))
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.52)
    }
}

struct PreviewButtons<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var type
    @ViewBuilder let content: () -> Content
    var body: some View {
        if type.isAccessibilitySize { VStack(spacing: 8, content: content) }
        else { HStack(spacing: 8, content: content) }
    }
}

struct BlendPreviewAdjustment: View {
    let tool: BlendPreview
    let draft: BlendPreview.Draft
    let typing: Bool
    let change: ((inout BlendPreview.Draft) -> Void) -> Void
    @State private var selection: BlendPreview.Marker?
    private var key: BlendPreview.Marker { selection ?? (tool.plan.kind == .bass ? .swap : .start) }
    @State private var dragging: Double?

    private var marks: BlendPreview.Marks { draft.state.marks ?? tool.original }
    private var snap: Bool { draft.state.snap }
    private var step: Double { snap ? 1 : 1 / 64 }
    private var bounds: ClosedRange<Double> { tool.bounds(key, marks) }
    private var source: String { t("Трек") + " 1" }

    private func name(_ key: BlendPreview.Marker) -> String {
        switch key {
        case .start: t("Начало перехода")
        case .end: t("Конец перехода")
        case .swap: t("Передача баса")
        }
    }

    private func tab(_ marker: BlendPreview.Marker) -> String {
        switch marker {
        case .start: t("Начало")
        case .end: t("Конец")
        case .swap: t("Бас")
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            PreviewButtons {
                ForEach(tool.markers, id: \.self) { marker in
                    PreviewAction(tab(marker), selected: marker == key) {
                        dragging = nil
                        selection = marker
                    }
                    .accessibilityLabel(name(marker))
                    .accessibilityAddTraits(marker == key ? .isSelected : [])
                }
            }
            let title = Text(name(key)).font(.footnote.weight(.semibold)).foregroundStyle(Theme.textSecondary)
            let value = Text(source + " · " + BlendPreviewTime.clock(tool.ms(dragging ?? marks[key])))
                .font(.subheadline.weight(.medium)).monospacedDigit()
            ViewThatFits(in: .horizontal) {
                HStack { title.fixedSize(); Spacer(minLength: 6); value.fixedSize() }
                VStack(alignment: .leading, spacing: 4) { title; value }
            }
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityElement(children: .combine)
            HStack(spacing: 0) {
                nudge(-1)
                let marker = key
                DrumRuler(value: marks[key], range: bounds, step: step, medium: 1, major: snap ? 4 : 16,
                          label: { String(format: "%g", $0) }, reset: tool.original[key],
                          spacing: snap ? 12 : 5, height: 48, onPreview: { dragging = $0 }) { value in
                    guard marker == key else { return }
                    set(value)
                }
                .id(snap)
                .id(key)
                .accessibilityLabel(name(key) + " · " + source)
                .accessibilityValue(BlendPreviewTime.seconds(tool.ms(marks[key]) / 1000))
                nudge(1)
            }
            Toggle(t("Привязка к долям"), isOn: Binding(get: { snap }, set: { value in
                change { $0.snap(value, in: tool) }
            }))
            .font(.subheadline.weight(.medium))
            .tint(Theme.accent)
            .frame(minHeight: 44)
        }
    }

    private func set(_ value: Double) {
        change { $0.set(key, to: value, in: tool) }
    }

    private func nudge(_ direction: Double) -> some View {
        let next = marks[key] + direction * step
        return Button { set(next) } label: {
            Text(direction < 0 ? "−" : "+")
                .font(.title2.weight(.semibold))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(PressableStyle())
        .keyboardShortcut(typing ? nil : KeyboardShortcut(direction < 0 ? .leftArrow : .rightArrow, modifiers: []))
        .disabled(!bounds.contains(next))
        .opacity(bounds.contains(next) ? 1 : 0.35)
        .accessibilityLabel((direction < 0 ? t("Меньше") : t("Больше")) + " · " + name(key))
        .accessibilityValue(BlendPreviewTime.seconds(tool.ms(marks[key]) / 1000))
    }
}
