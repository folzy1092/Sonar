import CoreGraphics

/// Размеры капсулы «Слушать» / «Пауза» (`ListenCapsuleButton`) и выбор раскладки ряда действий подборки.
/// Подпись — 18 pt semibold, значок 24, зазор 10; капсула не уже, чем нужно самому длинному переводу.
enum ListenCapsuleMetrics {
    static let fontSize: CGFloat = 18
    static let iconSide: CGFloat = 24
    static let iconSpacing: CGFloat = 10
    /// Воздух между краем капсулы и содержимым с каждой стороны.
    static let sidePadding: CGFloat = 14
    /// Средняя ширина буквы 18 pt semibold (кириллица шире латиницы) — оценка с запасом, без замера шрифта.
    static let glyphWidth: CGFloat = fontSize * 0.6

    /// Длина самой длинной подписи «Слушать» / «Пауза» среди языков iOS («Abspielen» — 9 знаков). Тест сверяет
    /// это число со словарями `I18n`: появится перевод длиннее — тест упадёт.
    static let longestLabelLength = 9

    /// Сторона круглой кнопки (`CircleButton`, `ListShareButton`) и зазор между кнопками ряда действий.
    static let circleSide: CGFloat = 52
    static let rowSpacing: CGFloat = 12

    static func estimatedTextWidth(_ text: String) -> CGFloat {
        CGFloat(text.count) * glyphWidth
    }

    static var longestTextWidth: CGFloat {
        CGFloat(longestLabelLength) * glyphWidth
    }

    /// Минимальная ширина капсулы, при которой подпись самого длинного перевода влезает в одну строку.
    static var minimumWidth: CGFloat {
        (iconSide + iconSpacing + longestTextWidth + sidePadding * 2).rounded(.up)
    }

    /// Хватит ли ширины на один ряд: капсула + `circleCount` круглых кнопок (сторона `circleSide`, зазор `rowSpacing`).
    /// Иначе капсула идёт отдельным рядом, а круглые — вторым.
    static func fitsInOneRow(available: CGFloat, circleCount: Int) -> Bool {
        let circles = CGFloat(circleCount) * (circleSide + rowSpacing)
        return available - circles >= minimumWidth
    }
}
