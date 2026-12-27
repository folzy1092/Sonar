import SwiftUI

/// Позиции в файле имеют вид 1:32,500. На общей шкале «+8,5 с» означает
/// расстояние от начала наложения, одинаковое на двух дорожках.
@MainActor
enum BlendPreviewTime {
    static func clock(_ ms: Double, precise: Bool = true) -> String {
        let value = Int(ms.rounded())
        let time = String(format: "%d:%02d", value / 60000, value / 1000 % 60)
        if !precise { return time }
        let separator = Locale(identifier: currentLang().rawValue).decimalSeparator ?? "."
        return time + separator + String(format: "%03d", value % 1000)
    }

    static func seconds(_ value: Double) -> String {
        let number = value.formatted(.number.locale(Locale(identifier: currentLang().rawValue))
            .precision(.fractionLength(0...3)))
        return t("{n} с", ["n": number])
    }
}

struct BlendPreviewGraph: View {
    let lanes: BlendPreviewLanes
    let titleA, titleB: String

    private func line(_ left: String, _ right: String) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack {
                Text(left).fixedSize()
                Spacer(minLength: 6)
                Text(right).fixedSize()
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(left)
                Text(right)
            }
        }
        .font(.footnote.weight(.medium))
        .foregroundStyle(Theme.textSecondary)
        .fixedSize(horizontal: false, vertical: true)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            let duration = t("Громкость") + " · " + BlendPreviewTime.seconds(lanes.seconds)
            if let swap = lanes.swap {
                line(duration, t("Передача баса") + " · +" + BlendPreviewTime.seconds(swap * lanes.seconds))
                    .accessibilityElement(children: .combine)
                    .accessibilityLabel(duration + ". " + t("Передача баса") + ". " + t("Начало перехода") +
                        " + " + BlendPreviewTime.seconds(swap * lanes.seconds))
            } else {
                Text(duration).font(.footnote.weight(.medium)).foregroundStyle(Theme.textSecondary)
            }
            row(lanes.a, number: 1, title: titleA, color: Theme.accent)
            row(lanes.b, number: 2, title: titleB, color: Theme.isLight ? Theme.text : Theme.success)
        }
        .padding(14)
        .background(Theme.card, in: RoundedRectangle(cornerRadius: Theme.cardRadius))
    }

    private func row(_ row: BlendPreviewLanes.Row, number: Int, title: String, color: Color) -> some View {
        let name = "\(number) · \(title)"
        let span = BlendPreviewTime.clock(row.offset, precise: false) + "–" + BlendPreviewTime.clock(row.end, precise: false)
        let vocal = row.timed ? t("Вокал") + " · \(row.voices.count)" : t("Без разметки вокала")
        return VStack(alignment: .leading, spacing: 4) {
            Text(name).font(.subheadline.weight(.semibold)).fixedSize(horizontal: false, vertical: true)
            line(span, vocal)
            Canvas { context, size in
                let floor = size.height - 10
                func vertical(_ x: Double, color: Color, width: CGFloat) {
                    var bar = Path()
                    bar.move(to: CGPoint(x: x * size.width, y: 0))
                    bar.addLine(to: CGPoint(x: x * size.width, y: size.height))
                    context.stroke(bar, with: .color(color), lineWidth: width)
                }
                for x in lanes.bars where x > 0 && x < 1 {
                    vertical(x, color: .primary.opacity(0.18), width: 1)
                }
                if let first = row.gain.first, let last = row.gain.last {
                    var path = Path()
                    for (i, sample) in row.gain.enumerated() {
                        let point = CGPoint(x: sample.x * size.width, y: floor - min(1, max(0, sample.gain)) * (floor - 2))
                        if i == 0 { path.move(to: point) } else { path.addLine(to: point) }
                    }
                    context.stroke(path, with: .color(color), lineWidth: 2)
                    path.addLine(to: CGPoint(x: last.x * size.width, y: floor))
                    path.addLine(to: CGPoint(x: first.x * size.width, y: floor))
                    path.closeSubpath()
                    context.fill(path, with: .color(color.opacity(0.2)))
                }
                for voice in row.voices {
                    let frame = CGRect(x: voice.left * size.width, y: floor + 4,
                                       width: (voice.right - voice.left) * size.width, height: voice.role == .main ? 5 : 3)
                    context.fill(Path(roundedRect: frame, cornerRadius: 2), with: .color(color))
                }
                if let swap = lanes.swap { vertical(swap, color: .primary, width: 2) }
            }
            .frame(height: 56)
            .accessibilityHidden(true)
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel([name, span, vocal, gainDescription(row)].joined(separator: ". "))
    }

    private func gainDescription(_ row: BlendPreviewLanes.Row) -> String {
        guard let a = row.gain.first, let b = row.gain.last else { return "" }
        let locale = Locale(identifier: currentLang().rawValue)
        let percent = FloatingPointFormatStyle<Double>.Percent(locale: locale).precision(.fractionLength(0))
        return t("Громкость") + " " + a.gain.formatted(percent) + " → " + b.gain.formatted(percent)
    }
}
