import SwiftUI

/// Общие приёмы анимации (PLATFORMS.md «Анимации»): 140–450 мс, пружина; появляется снизу и из 0.98 с
/// прозрачностью. «Уменьшение движения» или `appearance.animations = false` — только прозрачность.
enum Motion {
    static let spring = Animation.spring(response: 0.35, dampingFraction: 0.86)
    static let quick = Animation.easeOut(duration: 0.18)
    static let progress = Animation.easeInOut(duration: 0.35)

    // «Классика» (design/classic/HANDOFF.md): 140 / 220 / 320 / 450 мс; выход — ease-in и на ступень короче
    static let enter = Animation.timingCurve(0.16, 1, 0.3, 1, duration: 0.32)
    static let exit = Animation.timingCurve(0.4, 0, 1, 1, duration: 0.22)
    /// Смена темы под обложку и обложки трека — 450 мс.
    static let settle = Animation.timingCurve(0.4, 0, 0.2, 1, duration: 0.45)
}

/// Каскад: элементы проявляются по очереди с небольшим подъёмом. Только для коротких наборов, которые появляются разом
/// при открытии экрана (разделы настроек, карточки): не больше `limit`, весь каскад — не дольше 150 мс (FIXES Э5б §5.2).
/// Строкам длинных списков (треки, плейлисты, результаты поиска) каскад не ставить: они появляются при прокрутке.
struct Cascade: ViewModifier {
    nonisolated static let limit = 8
    /// Задержка между соседними элементами: `limit` шагов укладываются в 150 мс.
    nonisolated static let step = 0.018

    let index: Int
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var shown = false

    nonisolated static func animates(_ index: Int) -> Bool { index < limit }

    func body(content: Content) -> some View {
        let visible = shown || !Self.animates(index)
        content
            .opacity(visible ? 1 : 0)
            .offset(y: visible || reduceMotion ? 0 : 10)
            .scaleEffect(visible || reduceMotion ? 1 : 0.98, anchor: .top)
            .onAppear {
                guard Self.animates(index), !shown else { return }
                withAnimation(Motion.spring.delay(Double(index) * Self.step)) { shown = true }
            }
    }
}

extension View {
    func cascade(_ index: Int) -> some View {
        modifier(Cascade(index: index))
    }
}

/// Нажатие — лёгкое сжатие и подсветка.
/// Нажатие + лёгкий тактильный отклик (`Haptics`, выключается в Общем). Строки треков — без отклика
/// (`haptic: false`): их много, тык на каждую прокрутку раздражает.
struct PressableStyle: ButtonStyle {
    var scale: CGFloat = 0.97
    var haptic = true

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1)
            .opacity(configuration.isPressed ? 0.85 : 1)
            .animation(Motion.quick, value: configuration.isPressed)
            .onChange(of: configuration.isPressed) { _, pressed in
                if pressed, haptic { Haptics.tapThenStep() }
            }
    }
}
