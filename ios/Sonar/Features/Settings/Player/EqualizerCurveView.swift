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
            if showSummary { summary(plot) }
        }
    }

    private func graph(_ plot: EqualizerCurve.Plot) -> some View {
        GeometryReader { proxy in
            let size = proxy.size
            let points = plot.points
            let y: (Double) -> CGFloat = { db in size.height * CGFloat(0.5 - db / (2 * plot.scale)) * 0.86 + size.height * 0.07 }
            ZStack {
                // сетка: 0 дБ и ±6
                ForEach([-6.0, 0, 6], id: \.self) { db in
                    Path { path in
                        path.move(to: CGPoint(x: 0, y: y(db)))
                        path.addLine(to: CGPoint(x: size.width, y: y(db)))
                    }
                    .stroke(Theme.line.opacity(db == 0 ? 1 : 0.5), style: StrokeStyle(lineWidth: 1, dash: db == 0 ? [] : [3, 5]))
                }
                // заливка под кривой до нуля
                Path { path in
                    path.move(to: CGPoint(x: 0, y: y(0)))
                    for point in points {
                        path.addLine(to: CGPoint(x: size.width * CGFloat(point.x), y: y(point.db)))
                    }
                    path.addLine(to: CGPoint(x: size.width, y: y(0)))
                    path.closeSubpath()
                }
                .fill(LinearGradient(colors: [Theme.accent.opacity(0.32), Theme.accent.opacity(0.04)],
                                     startPoint: .top, endPoint: .bottom))
                Path { path in
                    for (i, point) in points.enumerated() {
                        let p = CGPoint(x: size.width * CGFloat(point.x), y: y(point.db))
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
                            .position(x: size.width * CGFloat(part), y: y(combined))
                    }
                }
            }
        }
        .frame(height: 120)
        .padding(.horizontal, 6)
        .opacity(enabled ? 1 : 0.4)
        .animation(Motion.spring, value: gains)
        .animation(Motion.quick, value: active)
        .accessibilityHidden(true)
    }

    private func summary(_ plot: EqualizerCurve.Plot) -> some View {
        let missing = plot.bands.indices.compactMap { i -> String? in
            guard plot.bands[i] == nil else { return nil }
            return t("{f} Гц", ["f": String(Int(Equalizer.frequencies[i]))])
        }
        return VStack(alignment: .leading, spacing: Sp.s1) {
            Text(t("Расчёт для {rate} Гц", ["rate": String(Int(plot.rate.rounded()))]))
            Text(t("Максимальное усиление") + " " + decibels(plot.peak))
            Text(t("Нужный запас") + " " + decibels(plot.headroom))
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
