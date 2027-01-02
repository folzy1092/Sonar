import SwiftUI

/// Кривая эквалайзера над полосами (как на ПК — видно, как звучит вся кривая сразу): настоящая АЧХ
/// фильтров (`EqualizerCurve`), линия 0 дБ, точки полос; тянутая полоса подсвечена. Смена пресета —
/// кривая плавно перетекает.
struct EqualizerCurveView: View {
    let gains: [Double]
    var active: Int?
    var enabled = true
    var sampleRate: Double = EqualizerCurve.sampleRate
    var showSummary = false

    var body: some View {
        let plot = EqualizerCurve.plot(gains, rate: sampleRate, count: showSummary ? 256 : 96)
        VStack(alignment: .leading, spacing: Sp.s2) {
            graph(plot)
            if showSummary {
                if VisualBeta.enabled {
                    DisclosureGroup(t("Подробнее")) { summary(plot) }
                        .font(.subheadline)
                        .tint(VisualBeta.accent)
                } else { summary(plot) }
            }
        }
    }

    private func graph(_ plot: EqualizerCurve.Plot) -> some View {
        GeometryReader { proxy in
            let size = proxy.size
            let points = plot.points
            let left: CGFloat = showSummary ? 34 : 0
            let right: CGFloat = showSummary ? 12 : 0
            let width = max(1, size.width - left - right)
            let height = max(1, size.height - (showSummary ? 20 : 0))
            let x: (Double) -> CGFloat = { left + width * CGFloat($0) }
            let y: (Double) -> CGFloat = { db in height * CGFloat(0.5 - db / (2 * plot.scale)) * 0.86 + height * 0.07 }
            let ticks: [Double] = showSummary ? [-plot.scale, 0, plot.scale] : [-6, 0, 6]
            ZStack {
                ForEach(ticks, id: \.self) { db in
                    Path { path in
                        path.move(to: CGPoint(x: x(0), y: y(db)))
                        path.addLine(to: CGPoint(x: x(1), y: y(db)))
                    }
                    .stroke(Theme.line.opacity(db == 0 ? 1 : 0.5), style: StrokeStyle(lineWidth: 1, dash: db == 0 ? [] : [3, 5]))
                }
                // заливка под кривой до нуля
                Path { path in
                    path.move(to: CGPoint(x: x(0), y: y(0)))
                    for point in points {
                        path.addLine(to: CGPoint(x: x(point.x), y: y(point.db)))
                    }
                    path.addLine(to: CGPoint(x: x(1), y: y(0)))
                    path.closeSubpath()
                }
                .fill(LinearGradient(colors: [Theme.accent.opacity(0.32), Theme.accent.opacity(0.04)],
                                     startPoint: .top, endPoint: .bottom))
                Path { path in
                    for (i, point) in points.enumerated() {
                        let p = CGPoint(x: x(point.x), y: y(point.db))
                        if i == 0 { path.move(to: p) } else { path.addLine(to: p) }
                    }
                }
                .stroke(Theme.accent, style: StrokeStyle(lineWidth: 2.5, lineCap: .round, lineJoin: .round))
                // точки полос
                ForEach(Equalizer.frequencies.indices, id: \.self) { i in
                    if let combined = plot.bands[i] {
                        let on = active == i
                        let part = EqualizerCurve.position(of: Equalizer.frequencies[i], rate: plot.rate)
                        Circle()
                            .fill(on ? Theme.accent : Theme.text)
                            .frame(width: on ? 11 : 6, height: on ? 11 : 6)
                            .position(x: x(part), y: y(combined))
                    }
                }
                if showSummary {
                    ForEach(ticks, id: \.self) { db in
                        Text(db > 0 ? "+\(Int(db))" : db < 0 ? "−\(Int(abs(db)))" : "0")
                            .font(.system(size: 10).monospacedDigit())
                            .foregroundStyle(Theme.textSecondary)
                            .position(x: 13, y: y(db))
                    }
                    // A logarithmic graph remains a real response curve, not
                    // a linear arrangement of the 12 editable gain values.
                    ForEach(frequencyTicks(plot: plot, width: width), id: \.self) { frequency in
                        Text(Equalizer.label(frequency))
                            .font(.system(size: 10).monospacedDigit())
                            .foregroundStyle(Theme.textSecondary)
                            .position(x: x(EqualizerCurve.position(of: frequency, rate: plot.rate)), y: size.height - 7)
                    }
                }
            }
        }
        .frame(height: showSummary ? 106 : 120)
        .padding(.horizontal, 6)
        .opacity(enabled ? 1 : 0.4)
        .animation(Motion.spring, value: gains)
        .animation(Motion.quick, value: active)
        .accessibilityHidden(true)
    }

    private func frequencyTicks(plot: EqualizerCurve.Plot, width: CGFloat) -> [Double] {
        let frequencies: [Double] = width >= 225 ? [32, 125, 500, 2000, 8000, 20000] : [32, 500, 4000, 20000]
        return frequencies.filter { Equalizer.supports($0, sampleRate: plot.rate) }
    }

    private func summary(_ plot: EqualizerCurve.Plot) -> some View {
        let missing = plot.bands.indices.compactMap { i -> String? in
            guard plot.bands[i] == nil else { return nil }
            return t("{f} Гц", ["f": String(Int(Equalizer.frequencies[i]))])
        }
        return VStack(alignment: .leading, spacing: Sp.s1) {
            Text(t("Расчёт для {rate} Гц", ["rate": String(Int(plot.rate.rounded()))]))
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) {
                    Text(t("Максимальное усиление") + " " + decibels(plot.peak))
                    Text(t("Нужный запас") + " " + decibels(plot.headroom))
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(t("Максимальное усиление") + " " + decibels(plot.peak))
                    Text(t("Нужный запас") + " " + decibels(plot.headroom))
                }
            }
            if !missing.isEmpty { Text(t("Недоступные полосы") + " " + missing.joined(separator: ", ")) }
        }
        .sonarFont(.meta)
        .foregroundStyle(Theme.textSecondary)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
        .accessibilityHint(t("Суммарная кривая эквалайзера"))
    }

    private func decibels(_ value: Double) -> String {
        t("{gain} дБ", ["gain": value.formatted(.number.precision(.fractionLength(1)))])
    }
}
