import Foundation

/// Свой «потянуть вниз — обновить» (COMMUNITY Э9 п.1): математика индикатора без SwiftUI — тесты на Linux.
/// Пока тянешь — дуга круглой стрелки дорисовывается до ~300° и поворачивается пропорционально расстоянию;
/// на пороге — «готово, отпускай» (головка стрелки крупнее); отпустил после порога — обновление.
enum PullRefreshMath {
    /// Сколько точек протянуть, чтобы обновилось.
    static let threshold: Double = 84
    /// Полная дуга стрелки — доля круга (≈300°).
    static let fullArc: Double = 300.0 / 360.0
    /// Насколько стрелка повернётся к порогу, градусы.
    static let turn: Double = 220
    /// Головка стрелки на пороге.
    static let readyHeadScale: Double = 1.3
    /// Оборот крутилки во время загрузки, секунды.
    static let spinPeriod: Double = 0.85
    /// С какого вытягивания индикатор вообще виден (меньше — дрожь прокрутки, а не жест).
    static let showFrom: Double = 4

    /// Доля пути к порогу, 0…1.
    static func progress(_ pull: Double) -> Double {
        guard pull > 0 else { return 0 }
        return min(1, pull / threshold)
    }

    /// Сколько дуги нарисовано — доля круга.
    static func arc(_ pull: Double) -> Double { fullArc * progress(pull) }

    /// Поворот стрелки при вытягивании, градусы.
    static func angle(_ pull: Double) -> Double { turn * progress(pull) }

    /// Дотянули — отпустишь, и обновится.
    static func isReady(_ pull: Double) -> Bool { pull >= threshold }

    /// Размер головки: на пороге — крупнее.
    static func headScale(_ pull: Double) -> Double { isReady(pull) ? readyHeadScale : 1 }

    /// Прозрачность индикатора: проявляется за первую половину пути.
    static func opacity(_ pull: Double) -> Double { min(1, progress(pull) * 2) }

    /// Угол крутилки во время загрузки: через `elapsed` секунд, продолжая с угла, где отпустили.
    static func spinAngle(elapsed: Double, from start: Double = turn) -> Double {
        let turns = max(0, elapsed) / spinPeriod
        return (start + turns * 360).truncatingRemainder(dividingBy: 360)
    }

    /// Отпустили палец: обновлять ли (дотянули, жест включён и обновление ещё не идёт).
    static func shouldRefresh(pull: Double, enabled: Bool, loading: Bool) -> Bool {
        enabled && !loading && isReady(pull)
    }
}
