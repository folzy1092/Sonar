import Foundation

/// Что делать со стартом Sonar Mix / «Волны по треку», оборванным `CancellationError`. Зеркало `cancelOutcome` в Android
/// `WaveDriver.kt`: менять в обоих местах.
enum WaveStartCancel: Equatable, Sendable {
    /// Задача жива, значит `MyWave` отбраковал порцию из-за смены настроек: стартовать заново с новыми.
    case restart
    /// Настройки меняются снова и снова, лимит перезапусков вышел: сказать, что режим не включился.
    case failed
    /// Задачу отменили (пользователь или новый старт) или сменился аккаунт: молча.
    case silent
}

enum WaveStartPolicy {
    /// Перезапусков подряд, не считая первого запуска: без вечного цикла, если настройки крутят без конца.
    static let maxRestarts = 3

    /// Чистая: без доступа к движку. `taskCancelled` — `Task.isCancelled` задачи старта; `accountChanged` — аккаунт
    /// сменился с начала старта (`MyWave` бросил порцию по `accountID`): заново не стартуем, молча.
    nonisolated static func cancelOutcome(taskCancelled: Bool, restartsLeft: Int, accountChanged: Bool = false) -> WaveStartCancel {
        if taskCancelled || accountChanged { return .silent }
        return restartsLeft > 0 ? .restart : .failed
    }
}
