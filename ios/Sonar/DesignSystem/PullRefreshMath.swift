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

    /// Не держать кружок на экране при возврате прокрутки после жеста.
    static func isVisible(pull: Double, enabled: Bool, interacting: Bool, loading: Bool) -> Bool {
        enabled && (loading || (interacting && pull > showFrom))
    }

    /// Геометрия внутри квадратной рамки с запасом под обводку и увеличение головки.
    /// Стрелка соединяет дугу с наконечником по касательной; симметричные крылья
    /// не совпадают с дугой и не выходят из рамки даже на пороге.
    struct ArrowGeometry {
        let radius: Double
        let arcEnd: CGPoint
        let tip: CGPoint
        let innerWing: CGPoint
        let outerWing: CGPoint
    }

    static func arrowGeometry(diameter: Double, arc: Double, head: Double) -> ArrowGeometry {
        let radius = max(0, diameter) * 0.285
        let angle = -Double.pi / 2 + min(fullArc, max(0, arc)) * 2 * .pi
        let scale = min(readyHeadScale, max(1, head))
        let nx = cos(angle), ny = sin(angle)
        let tx = -ny, ty = nx
        let advance = radius * 0.18 * scale
        let length = radius * 0.52 * scale
        let halfWidth = radius * 0.34 * scale
        let end = CGPoint(x: radius * nx, y: radius * ny)
        let tip = CGPoint(x: radius * nx + advance * tx, y: radius * ny + advance * ty)
        func wing(_ side: Double) -> CGPoint {
            CGPoint(x: Double(tip.x) - length * tx + halfWidth * nx * side,
                    y: Double(tip.y) - length * ty + halfWidth * ny * side)
        }
        return ArrowGeometry(radius: radius, arcEnd: end, tip: tip,
                             innerWing: wing(-1), outerWing: wing(1))
    }

    /// Отпустили палец: обновлять ли (дотянули, жест включён и обновление ещё не идёт).
    static func shouldRefresh(pull: Double, enabled: Bool, loading: Bool) -> Bool {
        enabled && !loading && isReady(pull)
    }
}
