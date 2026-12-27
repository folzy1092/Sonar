import Foundation

/// Что должно остаться неизменным, пока идёт подбор «В темпе трека» (`PlaybackEngine.prepareFixedTempo`).
/// Трек, контекст, аккаунт, режимы и поколение ручной правки очереди. Автодогрузка, пауза, seek и shuffle / repeat
/// не забирают запуск. Но более поздний явный выбор списка или добавление, удаление и перемещение трека нельзя затереть.
struct FixedTempoSnapshot: Equatable, Sendable {
    let account: String
    let ref: String?
    /// `contextTitle` движка: «Слушать» на другом плейлисте с тем же треком — это уже другая очередь.
    let context: String
    let inRoom: Bool
    let isRecap: Bool
    let remote: Bool
    let rate: Double
    let queueRevision: UInt64
    /// Пауза отменяет запуск новой записи. Для текущей (без перезапуска) оба значения nil.
    var pauseSequence: Int? = nil
}

enum FixedTempoVerdict: Equatable, Sendable {
    /// Можно продолжать.
    case ok
    /// Задачу отменили («Отменить подбор по темпу» или новый запуск): итог не нужен.
    case cancelled
    /// Пропала сеть.
    case offline
    /// Сменился трек, аккаунт или режим (комната, итоги, пульт).
    case changed
    /// Человек явно изменил состав или порядок очереди.
    case queueEdited
    /// Скорость исходного трека поменяли руками.
    case unsafe
}

enum FixedTempoGuard {
    static let rateEpsilon = 0.0001

    static func check(start: FixedTempoSnapshot, now: FixedTempoSnapshot, cancelled: Bool, offline: Bool) -> FixedTempoVerdict {
        if cancelled || start.pauseSequence != now.pauseSequence { return .cancelled }
        if offline { return .offline }
        if start.account != now.account || start.ref != now.ref || start.context != now.context
            || now.inRoom || now.isRecap || now.remote { return .changed }
        if start.queueRevision != now.queueRevision { return .queueEdited }
        if abs(start.rate - now.rate) >= rateEpsilon { return .unsafe }
        return .ok
    }

    /// Русский ключ строки для `t()`; `nil` — говорить нечего (можно продолжать или человек сам отменил).
    static func message(for verdict: FixedTempoVerdict) -> String? {
        switch verdict {
        case .ok, .cancelled: nil
        case .offline: "Нет сети для подбора по темпу"
        case .changed: "Подбор по темпу отменён: сменился трек"
        case .queueEdited, .unsafe: "Сейчас режим не включился. Попробуй ещё раз."
        }
    }
}

/// Итог подбора: `text` уже на языке интерфейса (`nil` — отмена человеком, молча); `started` — режим включён.
struct FixedTempoResult: Equatable, Sendable {
    let text: String?
    var started = false
}
