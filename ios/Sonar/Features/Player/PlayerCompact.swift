import Foundation

/// Значок чипа «откуда играет» в полном плеере (IOS_COMPACT Э5): Sonar Mix — волна, Любимые — сердце, остальное — очередь.
enum PlayerContextIcon {
    static func of(context: String, isWave: Bool) -> IconName {
        if isWave { return .wave }
        return context == "Любимые" ? .heart : .queue
    }
}

/// Свайп по обложке полного плеера (IOS_COMPACT Э5): обложка идёт за пальцем 1:1; отпустил дальше трети ширины или
/// быстро — следующий / предыдущий трек по настройкам жестов; не дотянул — обложка возвращается.
enum CoverSwipe {
    /// Доля ширины обложки, после которой свайп засчитан.
    static let share: Double = 1.0 / 3.0
    /// «Быстро»: куда палец долетел бы по инерции — дальше этой доли ширины.
    static let flingShare: Double = 0.8

    /// Куда засчитан свайп; nil — не дотянули.
    static func direction(dx: Double, predicted: Double, width: Double) -> SwipeDirection? {
        guard width > 0, dx != 0 else { return nil }
        let far = abs(dx) > width * share
        let fling = abs(predicted) > width * flingShare && (predicted < 0) == (dx < 0)
        guard far || fling else { return nil }
        return dx < 0 ? .left : .right
    }

    /// Действие из настроек жестов для засчитанного свайпа (выключено в эту сторону — nil).
    @MainActor
    static func action(dx: Double, predicted: Double, width: Double, settings: SettingsStore) -> GestureAction? {
        guard let direction = direction(dx: dx, predicted: predicted, width: width) else { return nil }
        let action = Gestures.action(settings, .player, direction)
        return action == .off ? nil : action
    }
}
