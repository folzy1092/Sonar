import UIKit

/// Раскладка и применение выбора в шторке настроений Sonar Mix (`WaveModeSheet`) — чистые функции без UI,
/// чтобы их можно было проверить тестами.
enum WaveModeLayout {
    static let spacing: CGFloat = 12
    static let tilePadding: CGFloat = 12
    static let iconSize: CGFloat = 20
    static let iconGap: CGFloat = 8
    /// Запас на округление шрифта и перевод строки: название не должно упираться в край плитки.
    static let slack: CGFloat = 6

    /// Ширина названия одной строкой при кегле `size` (шрифт плитки — `.sonarFont(.body, weight: .medium)`).
    static func titleWidth(_ title: String, size: CGFloat) -> CGFloat {
        let font = UIFont.systemFont(ofSize: size, weight: .medium)
        return ceil((title as NSString).size(withAttributes: [.font: font]).width)
    }

    /// Минимальная ширина плитки, чтобы самое длинное название влезло в одну строку.
    static func tileWidthNeeded(widestTitle: CGFloat) -> CGFloat {
        tilePadding * 2 + iconSize + iconGap + widestTitle + slack
    }

    /// Две колонки, пока самое длинное название влезает в плитку одной строкой; иначе одна — там название при
    /// нужде переносится по словам (крупный шрифт, длинные переводы на de / pl / uk, маленький экран).
    /// До измерения ширины не режем название в первой отрисовке: безопасная раскладка в одну колонку.
    static func columns(available: CGFloat, widestTitle: CGFloat) -> Int {
        guard available > 0 else { return 1 }
        let cell = (available - spacing) / 2
        return cell >= tileWidthNeeded(widestTitle: widestTitle) ? 2 : 1
    }

    /// Ряды плиток: по `columns` в ряду, последний может быть короче.
    static func rows(_ modes: [WaveMode], columns: Int) -> [[WaveMode]] {
        let n = max(1, columns)
        return stride(from: 0, to: modes.count, by: n).map { Array(modes[$0 ..< min($0 + n, modes.count)]) }
    }

    /// Настроение, которое надо применить при закрытии шторки (и по «Готово», и смахиванием вниз): то, что выбрал
    /// пользователь, если оно отличается от текущего; иначе nil — ничего не менять, волну не перезапускать.
    static func modeToApply(picked: WaveMode?, current: WaveMode) -> WaveMode? {
        guard let picked, picked != current else { return nil }
        return picked
    }
}
