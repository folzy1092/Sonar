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

/// Мини-плеер показывает не более одного соседа за жест, даже при длинном свайпе в компактной панели.
enum MiniPageMotion {
    /// Как у UIKit-свайпа строки: строго горизонтальное начало, направление потом не переопределяется.
    static func beginsHorizontally(dx: Double, dy: Double) -> Bool {
        abs(dx) > abs(dy) * 1.4
    }

    /// Прогноз нативного UIPan: около четверти секунды инерции; обратный бросок не засчитывается
    /// только по прогнозу, и вертикальный уход не превращается в выбор трека.
    static func release(dx: Double, dy: Double, velocity: Double, width: Double) -> SwipeDirection? {
        guard abs(dx) > abs(dy) else { return nil }
        return CoverSwipe.direction(dx: dx, predicted: dx + velocity * 0.25, width: width)
    }

    static func offset(dx: Double, width: Double, free: Bool) -> Double {
        guard width > 0 else { return 0 }
        let limit = CoverCarousel.step(width: width)
        return min(limit, max(-limit, CoverCarousel.offset(dx: dx, width: width, free: free)))
    }
}

/// Карусель обложек (COMMUNITY Э9 п.3, как в Spotify / Apple Music / Яндекс Музыке): текущая обложка едет за пальцем
/// 1:1, с края уже видна соседняя (куда уйдёт свайп в эту сторону по `Gestures`). Засчитанный свайп (`CoverSwipe`)
/// сразу переключает трек, а карусель доезжает до соседней обложки пружиной со скоростью пальца; не дотянул — пружиной
/// на место. Соседа нет или действие в эту сторону — не смена трека: тянется с сопротивлением и возвращается.
/// Здесь — только математика; вид — `MiniPlayer`. В «Большом» плеере (`FullPlayerView`) карусели нет с 2026-12-15: обложка за
/// пальцем не едет, соседа не видно, засчитанный свайп (`CoverSwipe`) меняет трек плавным затуханием.
enum CoverCarousel {
    /// Зазор между соседними страницами.
    static let gap: Double = 16
    /// Резинка: дальше этой доли ширины обложка не уходит, как ни тяни.
    static let resistShare: Double = 0.15
    /// Резинка: насколько охотно она поддаётся вначале (как у `UIScrollView`).
    static let resistFactor: Double = 0.55
    /// Пружина доезда: от быстрого броска (короче) до спокойного отпускания (длиннее), секунды.
    static let fastDuration: Double = 0.24
    static let slowDuration: Double = 0.42
    /// Скорость пальца (pt/с), на которой пружина становится самой короткой.
    static let fastVelocity: Double = 4000
    /// Начальная скорость пружины — не больше стольких «путей в секунду»: иначе пролёт мимо цели.
    static let maxRelativeVelocity: Double = 12

    /// Расстояние между соседними страницами карусели.
    static func step(width: Double) -> Double { max(0, width) + gap }

    /// Где страница: −1 — слева, 1 — справа. Свайп влево показывает правую страницу.
    static func slot(_ direction: SwipeDirection) -> Int { direction == .left ? 1 : -1 }

    /// Id страницы карусели: обычно ref — при смене трека вид соседа становится текущим и не грузит обложку заново;
    /// тот же трек уже на странице (дубль в очереди, повтор из двух) — ref + место, чтобы сосед всё равно рисовался.
    static func pageID(_ ref: String, slot: Int, taken: [String]) -> String {
        taken.contains(ref) ? "\(ref)#\(slot)" : ref
    }

    /// Сдвиг под пальцем: можно ехать — 1:1; нельзя (соседа нет, действие не смена трека) — резинка до `resistShare`.
    static func offset(dx: Double, width: Double, free: Bool) -> Double {
        if free { return dx }
        guard width > 0, dx != 0 else { return 0 }
        let limit = width * resistShare
        let pulled = limit * (1 - 1 / (abs(dx) * resistFactor / limit + 1))
        return dx < 0 ? -pulled : pulled
    }

    /// Свайп засчитан и в эту сторону есть сосед — сдвиг, на котором стоит соседняя страница; иначе nil (назад, к 0).
    static func target(direction: SwipeDirection?, free: Bool, width: Double) -> Double? {
        guard let direction, free, width > 0 else { return nil }
        return -Double(slot(direction)) * step(width: width)
    }

    /// Трек сменился в момент засчитывания: сосед стал текущим — сдвиг так, чтобы картинка не прыгнула
    /// (новая текущая — там, где только что была соседней), дальше пружина везёт его к 0.
    static func rebased(shift: Double, direction: SwipeDirection, width: Double) -> Double {
        shift + Double(slot(direction)) * step(width: width)
    }

    /// Начальная скорость пружины в долях оставшегося пути в секунду (`interpolatingSpring(initialVelocity:)`):
    /// палец летел к цели — пружина подхватывает его скорость; от цели или стоял — с нуля.
    static func relativeVelocity(_ velocity: Double, from: Double, to: Double) -> Double {
        let distance = to - from
        guard abs(distance) > 0.5 else { return 0 }
        return min(maxRelativeVelocity, max(0, velocity / distance))
    }

    /// Длительность пружины: чем быстрее бросок, тем короче.
    static func duration(velocity: Double) -> Double {
        let share = min(1, abs(velocity) / fastVelocity)
        return slowDuration - (slowDuration - fastDuration) * share
    }

    /// Куда уйдёт свайп с этим действием — позиция соседа в порядке очереди; nil — соседа нет (начало очереди,
    /// конец без повтора, единственный трек) или действие не смена трека. «Назад» свайпом — всегда предыдущий
    /// трек (не перемотка в начало, как у кнопки после 3 с): карусель показала его обложку.
    static func neighborPos(_ action: GestureAction, pos: Int, length: Int, repeat mode: RepeatMode) -> Int? {
        guard length > 0, pos >= 0, pos < length else { return nil }
        switch action {
        case .next:
            guard let next = QueueMath.nextPos(pos, length: length, repeat: mode, manual: true), next != pos else { return nil }
            return next
        case .previous:
            return pos > 0 ? pos - 1 : nil
        default:
            return nil
        }
    }
}

/// Тап по обложке полного плеера — пауза / играть (COMMUNITY Э9 п.2): обложка чуть сжимается и возвращается.
enum CoverTapFeedback {
    static let scale: Double = 0.96
    /// Сжатие и возврат — вместе ≈150 мс.
    static let pressDuration: Double = 0.06
    static let releaseDuration: Double = 0.09
}


/// Все тапы в одной последовательности; более длинный распознаватель не добавляет второго окна ожидания.
struct CoverTapSequence {
    enum Result: Equatable { case toggle, double, triple }
    enum Update: Equatable { case none, wait(ContinuousClock.Instant), perform(Result) }
    static let window: Duration = .milliseconds(420)

    private(set) var deadline: ContinuousClock.Instant?
    private var down = false
    private var count = 0

    mutating func begin(at now: ContinuousClock.Instant) {
        // В очереди UI мог накопиться старый таймер; новое касание не должно присоединиться к нему.
        if let deadline, now >= deadline { cancel() }
        down = true
    }

    mutating func release(at now: ContinuousClock.Instant, double: Bool, triple: Bool) -> Update {
        guard down else { return .none }
        down = false
        if !double && !triple { return finish(.toggle) }
        let until = deadline ?? now.advanced(by: Self.window)
        deadline = until
        count += 1
        let expired = now >= until
        let result = Self.result(count: count, double: double, triple: triple, expired: expired)
        if expired || result != nil { return finish(result) }
        return .wait(until)
    }

    mutating func expire(at expected: ContinuousClock.Instant, double: Bool, triple: Bool) -> Update {
        // Пока палец не отпущен, это может быть свайп или удержание; не вмешиваемся в звук.
        guard deadline == expected, !down else { return .none }
        return finish(Self.result(count: count, double: double, triple: triple, expired: true))
    }

    mutating func cancel() { self = Self() }

    private mutating func finish(_ result: Result?) -> Update {
        cancel()
        return result.map { .perform($0) } ?? .none
    }

    static func result(count: Int, double: Bool, triple: Bool, expired: Bool) -> Result? {
        switch count {
        case 1 where expired || (!double && !triple): .toggle
        case 2 where double && (expired || !triple): .double
        case 3 where triple: .triple
        default: nil
        }
    }
}
