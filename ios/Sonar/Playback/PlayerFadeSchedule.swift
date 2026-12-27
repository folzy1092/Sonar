import Foundation

/// Ожидание между обновлениями громкости на iOS. Отдельный опрос не нужен
/// до начала затухания. На пороге конца записи нас будит штатный тик деки.
enum PlayerFadeSchedule {
    static let step = 0.05

    static func delay(changing: Bool, sleep: SleepTimer?, now: Date,
                      position: Double, duration: Double) -> TimeInterval? {
        if changing { return step }
        guard let sleep else { return nil }
        switch sleep.mode {
        case let .deadline(deadline):
            let untilFade = deadline.timeIntervalSince(now) - SleepTimer.fadeSeconds
            return untilFade.isFinite ? max(step, untilFade) : nil
        case .endOfTrack:
            guard duration.isFinite, position.isFinite, duration > 0 else { return nil }
            let span = min(SleepTimer.trackFadeSeconds, duration / 3)
            // Запас больше двух обычных тиков даже на двойной скорости.
            return duration - position <= span + 1 ? step : nil
        }
    }
}
