import Foundation

/// Оба времени резервируют одинаковое место: капсула остается в центре
/// даже при разной длине подписей. Если не влезает, кнопка идет ниже времени.
enum PlayerFooterGeometry {
    static let inlineWidth: CGFloat = 188
    static let maxInlineWidth: CGFloat = 280
    static let maxStackedWidth: CGFloat = 280
    static let columnGap: CGFloat = 8
    static let rowGap: CGFloat = 4
    /// Полоса высотой 4/6 pt имеет сенсорную область 24 pt. Отдельная кнопка
    /// очереди не должна заходить на выступающую часть этой области.
    static let nextRowTopGap: CGFloat = 11

    struct Arrangement: Equatable {
        let inline: Bool
        let queueWidth: CGFloat
    }

    static func idealWidth(leading: CGFloat, trailing: CGFloat) -> CGFloat {
        2 * max(leading, trailing) + 2 * columnGap + inlineWidth
    }

    static func arrange(width: CGFloat, leading: CGFloat, trailing: CGFloat) -> Arrangement {
        let available = width - 2 * max(leading, trailing) - 2 * columnGap
        if available >= inlineWidth {
            // Без счетчика используем свободное место между временами; не растягиваем капсулу на планшете.
            return Arrangement(inline: true, queueWidth: min(maxInlineWidth, available))
        }
        return Arrangement(inline: false, queueWidth: min(maxStackedWidth, max(0, width)))
    }

    static func bottomGrowth(height: CGFloat, baseHeight: CGFloat, baseGap: CGFloat, hasNext: Bool) -> CGFloat {
        max(0, height - baseHeight) + (hasNext ? max(0, nextRowTopGap - baseGap) : 0)
    }
}

/// Не предсказываем кандидата: берем следующий слот по правилам обычного
/// конца трека. Сон и повтор одного не обещают смену на другой трек.
enum PlayerNextFooterSelection {
    static func position(_ position: Int, length: Int, repeat mode: RepeatMode, sleepAtEnd: Bool) -> Int? {
        guard (0 ..< length).contains(position),
              QueueMath.naturalEnd(pos: position, length: length, repeat: mode, sleepAtEnd: sleepAtEnd) == .advance,
              let next = QueueMath.nextPos(position, length: length, repeat: mode, manual: false),
              next != position else { return nil }
        return next
    }
}
