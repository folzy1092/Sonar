import SwiftUI

/// Бегущая строка: не влезает — после паузы плавно едет влево и заходит по кругу (свёрнутый мини-плеер,
/// `IMG_6769`). Влезает — обычный текст. Края растворяются. «Уменьшение движения» — без прокрутки.
struct MarqueeText: View {
    let text: String
    var font: Font = .system(size: 16, weight: .semibold)
    var color: Color = .primary
    /// Скорость, pt/с.
    var speed: Double = 28
    var gap: CGFloat = 36
    var initialPause: Double = 1.6
    /// На время жеста текст остается в текущей позиции относительно обложки, без покадровой перерисовки.
    var pausedAt: Date? = nil
    /// Если лента под закрывающим её экраном, не обновляем кадры, сохраняя состояние и координаты.
    var suspended = false

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var textWidth: CGFloat = 0
    @State private var boxWidth: CGFloat = 0
    @State private var start = Date()

    private var overflows: Bool { textWidth > boxWidth + 1 && boxWidth > 0 }

    var body: some View {
        Text(text)
            .font(font)
            .lineLimit(1)
            .hidden()
            .frame(maxWidth: .infinity, alignment: .leading)
            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { boxWidth = $0 }
            .overlay(alignment: .leading) {
                if overflows, !reduceMotion {
                    TimelineView(.animation(paused: scenePhase != .active || pausedAt != nil || suspended)) { context in
                        let cycle = Double(textWidth + gap) / speed
                        let t = (pausedAt ?? context.date).timeIntervalSince(start)
                            .truncatingRemainder(dividingBy: cycle + initialPause)
                        let shift = t < initialPause ? 0 : CGFloat((t - initialPause) / cycle) * (textWidth + gap)
                        HStack(spacing: gap) {
                            label
                            label
                        }
                        .offset(x: -shift)
                        .frame(width: boxWidth, alignment: .leading)
                        .clipped()
                        // левый край растворяется, только когда текст поехал: на паузе первая буква целиком
                        .mask(EdgeFade(width: fadeWidth, leading: shift > 0))
                    }
                } else if overflows {
                    // «Меньше движения»: не едет, но и не режется жёстко
                    label.frame(width: max(boxWidth, 1), alignment: .leading).clipped().mask(EdgeFade(width: fadeWidth, leading: false))
                } else {
                    label.frame(width: max(boxWidth, 1), alignment: .leading).clipped()
                }
            }
            .background(alignment: .leading) {
                // ширина текста целиком, без обрезки
                Text(text)
                    .font(font)
                    .lineLimit(1)
                    .fixedSize()
                    .hidden()
                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { textWidth = $0 }
            }
            .onChange(of: text) { start = Date() }
    }

    /// Затухание краёв — 12 pt, как на ПК (FIXES Э5б §3.4).
    static let fade: CGFloat = 12
    /// У очень узкой строки края не шире трети её ширины — маска не вылезает за рамку.
    private var fadeWidth: CGFloat { min(Self.fade, boxWidth / 3) }

    private var label: some View {
        Text(text)
            .font(font)
            .foregroundStyle(color)
            .lineLimit(1)
            .fixedSize()
    }
}

/// Маска с мягкими краями фиксированной ширины (а не долей — у узкой строки доля давала 7 pt).
private struct EdgeFade: View {
    let width: CGFloat
    var leading = true

    var body: some View {
        HStack(spacing: 0) {
            if leading {
                LinearGradient(colors: [.clear, .black], startPoint: .leading, endPoint: .trailing).frame(width: width)
            }
            Color.black
            LinearGradient(colors: [.black, .clear], startPoint: .leading, endPoint: .trailing).frame(width: width)
        }
    }
}
