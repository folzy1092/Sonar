import CoreGraphics
import Foundation

/// Кнопки полного плеера (PLAYER_D4 §2.1): транспорт без капсулы — `🔁 ⏮ ⏯ ⏭ ⤮` равными промежутками, под ним одна
/// капсула из пяти кнопок. Меню трека — «⋮» в шапке (там «Скачать» / «Удалить загрузку»), на нём метка скачивания.
/// Состав кнопок iPhone свой (PLAYER_D4 §8): ♥ ＋ Т эквалайзер «1×»; на ПК — прежние (`windows/src/player/controls-layout.ts`).
/// Размеры — только `PlayerMetrics.Bottom`; здесь состав, подпись скорости и ширины колонки.
enum PlayerControlsLayout {
    enum Button: String, CaseIterable {
        case repeatMode = "repeat", previous, play, next, shuffle
        case like, add, lyrics, equalizer, speed
    }

    static let transport: [Button] = [.repeatMode, .previous, .play, .next, .shuffle]
    /// Капсула значков под транспортом: ♥ ＋ Т эквалайзер «1×» (PLAYER_D4 §2.1). «⋯» нет: меню трека — «⋮» в шапке.
    static let capsule: [Button] = [.like, .add, .lyrics, .equalizer, .speed]

    /// Масштаб нажатия кнопок нижнего блока (как у прежних кнопок транспорта).
    static let pressedScale: CGFloat = 0.88
    /// «Играть» в стилях «Квадрат» и «Без фона» рисуется в размере 72 pt и масштабируется до круга 64.
    static let playDrawn: CGFloat = 72

    /// Подпись кнопки скорости: `engine.rate` без лишних нулей и «×» — `1×`, `0.75×`, `1.25×`, `2×`.
    static func speedLabel(rate: Float) -> String {
        String(format: "%g", rate) + "×"
    }

    /// «1×» в акценте: скорость не 1 или тон сдвинут (PLAYER_D4 §2.1).
    static func speedChanged(rate: Float, semitones: Double) -> Bool {
        rate != 1 || semitones != 0
    }

    /// Ширина кнопок транспорта без промежутков: две рамки повтора / перемешивания, две рамки ⏮ ⏭ и круг «играть».
    static var transportContentWidth: CGFloat {
        let t = PlayerMetrics.Bottom.Transport.self
        return t.toggleFrame * 2 + t.skipFrame * 2 + t.playCircle
    }

    /// Самая узкая капсула значков: пять кнопок по 44 и поля 10 с обеих сторон (PLAYER_D4 §2.1).
    static var capsuleMinimumWidth: CGFloat {
        CGFloat(PlayerMetrics.Bottom.IconCapsule.columns) * PlayerMetrics.Bottom.IconCapsule.button
            + PlayerMetrics.Bottom.IconCapsule.innerPadding * 2
    }

    /// Самая узкая колонка под обложкой: в неё влезают и транспорт (без промежутков), и капсула значков.
    static var columnMinimumWidth: CGFloat { max(transportContentWidth, capsuleMinimumWidth) }
}

/// Колонка под обложкой полного плеера (FIXES Э5б §1.3): название, полоса, время и капсулы — по краю картинки.
enum CoverColumn {
    static func verticalInset(height: CGFloat, style: PlayerStyle) -> CGFloat {
        switch style {
        case .large: 0
        case .standard: min(PlayerMetrics.coverVerticalMargin, max(0, (height - PlayerMetrics.minimumCoverSide) / 2))
        case .vinyl: PlayerMetrics.coverVerticalMargin
        }
    }

    static func coverSide(area: CGSize, style: PlayerStyle) -> CGFloat? {
        switch style {
        case .large: nil
        case .standard: max(0, min(area.width - 20, area.height - 2 * verticalInset(height: area.height, style: style)))
        case .vinyl: max(0, min(area.width - 12, area.height - 2 * verticalInset(height: area.height, style: style)))
        }
    }

    /// Поле колонки с каждой стороны: край обложки, но не меньше `minimum` и не уже `narrowest` (кнопки влезают).
    static func inset(area: CGSize, style: PlayerStyle, minimum: CGFloat, narrowest: CGFloat) -> CGFloat {
        guard area.width > 0, let side = coverSide(area: area, style: style) else { return minimum }
        let edge = (area.width - side) / 2
        let widest = max(minimum, (area.width - narrowest) / 2)
        return min(widest, max(minimum, edge))
    }
}
