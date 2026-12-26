import SwiftUI

/// Рисунок меняется сразу, порядок и время — один раз при отпускании ползунка.
struct SetEnergyEditor<Presets: View>: View {
    let curve: SetCurve
    let energy: SetEnergy?
    @Binding var dragging: Bool
    let select: (SetEnergy) -> Void
    @ViewBuilder var presets: () -> Presets
    @State private var editingEnergy = false
    @State private var pending: SetEnergy?

    var body: some View {
        let shape = energy
        let points = pending ?? shape ?? SetEnergy(curve)
        return VStack(alignment: .leading, spacing: Sp.s1) {
            HStack(spacing: Sp.s2) {
                Text(t("Кривая энергии"))
                    .sonarFont(.meta)
                    .foregroundStyle(Theme.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                Button {
                    editingEnergy.toggle()
                } label: {
                    Text(editingEnergy ? t("Пресеты") : t("Изменить"))
                        .sonarFont(.small, weight: .semibold)
                        .foregroundStyle(Theme.text)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(PressableStyle(scale: 0.96))
                .disabled(dragging)
            }
            if editingEnergy || shape != nil { energyGraph(points) }
            if editingEnergy {
                energyLevel(t("Разогрев"), points.warmup) { SetEnergy($0, points.peak, points.finish) }
                energyLevel(t("Пик"), points.peak) { SetEnergy(points.warmup, $0, points.finish) }
                energyLevel(t("Завершение"), points.finish) { SetEnergy(points.warmup, points.peak, $0) }
            } else {
                presets()
            }
        }
        .onChange(of: pending) { _, _ in
            // Аппаратная клавиатура может изменить значение без начала перетаскивания.
            if !dragging { commitPending() }
        }
    }

    private func commitPending() {
        guard let pending else { return }
        self.pending = nil
        if pending != (energy ?? SetEnergy(curve)) { select(pending) }
    }

    private func energyGraph(_ points: SetEnergy) -> some View {
        let guideColor = Theme.textSecondary.opacity(0.45), ink = Theme.text, accent = Theme.accent
        return Canvas { context, size in
            let left: CGFloat = 10, top: CGFloat = 9
            let width = size.width - 2 * left, height = size.height - 2 * top
            let nodes = [points.warmup, points.peak, points.finish].enumerated().map { index, value in
                CGPoint(x: left + CGFloat(index) * width / 2, y: top + height * (1 - CGFloat(value) / 100))
            }
            for node in nodes {
                var guide = Path()
                guide.move(to: CGPoint(x: node.x, y: top))
                guide.addLine(to: CGPoint(x: node.x, y: top + height))
                context.stroke(guide, with: .color(guideColor), style: StrokeStyle(lineWidth: 1, dash: [3, 4]))
            }
            var line = Path()
            line.addLines(nodes)
            context.stroke(line, with: .color(ink), style: StrokeStyle(lineWidth: 2, lineJoin: .round))
            for node in nodes {
                let dot = Path(ellipseIn: CGRect(x: node.x - 4, y: node.y - 4, width: 8, height: 8))
                context.fill(dot, with: .color(accent))
                context.stroke(dot, with: .color(ink), lineWidth: 1)
            }
        }
        .frame(height: 64)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(t("Кривая энергии"))
        .accessibilityValue([
            t("Разогрев") + " \(points.warmup)%",
            t("Пик") + " \(points.peak)%",
            t("Завершение") + " \(points.finish)%"
        ].joined(separator: ", "))
        .accessibilityHidden(editingEnergy)
    }

    private func energyLevel(_ title: String, _ value: Int, change: @escaping (Int) -> SetEnergy) -> some View {
        func adjust(_ delta: Int) {
            let next = min(100, max(0, value + delta))
            if next != value { select(change(next)) }
        }
        let slider = Slider(value: Binding(
            get: { Double(value) },
            set: { pending = change(Int($0.rounded())) }
        ), in: 0...100, step: 5) { active in
            dragging = active
            if !active { commitPending() }
        }
        .onKeyPress(keys: [.leftArrow, .rightArrow]) { key in
            adjust(key.key == .leftArrow ? -5 : 5)
            return .handled
        }
        .tint(Theme.accent)
        .frame(minHeight: 44)
        .accessibilityLabel(title)
        .accessibilityValue("\(value)%")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: adjust(5)
            case .decrement: adjust(-5)
            @unknown default: break
            }
        }
        let name = Text(title).sonarFont(.small).foregroundStyle(Theme.text).accessibilityHidden(true)
        let number = Text("\(value)%").sonarFont(.small, mono: true).foregroundStyle(Theme.textSecondary).accessibilityHidden(true)
        return ViewThatFits(in: .horizontal) {
            HStack(spacing: Sp.s2) {
                name.fixedSize().frame(minWidth: 94, alignment: .leading)
                slider.frame(minWidth: 100)
                number.fixedSize().frame(minWidth: 44, alignment: .trailing)
            }
            VStack(spacing: 0) {
                HStack(spacing: Sp.s2) {
                    name.fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    number.fixedSize()
                }
                slider
            }
        }
    }
}
