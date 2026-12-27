import Foundation

// Кривые → значения ручек деков во времени (docs/BLEND.md §6.3) — порт чистой части
// `windows/src/player/blend/automation.ts` (`deckValue`, `curvedParams`, `deckValues`, `spanBars`) и
// `startBar` / `expectedB` из `controller.svelte.ts`, менять — в обоих местах и в тестах.

/// Окно, на которое движок кладёт рампы.
struct BlendSpan: Hashable, Sendable {
    /// Такт сейчас.
    var bar: Double
    /// Время аудио-контекста сейчас, с.
    var t0: Double
    /// Секунд на такт при текущем темпе.
    var secPerBar: Double
    /// На сколько секунд вперёд класть рампы.
    var horizonSec: Double
}

enum BlendTimeline {
    /// Шаг выборки кривой между ключевыми тактами, с.
    static let sampleSec = 0.1
    /// У синка B стартует за столько тактов до входа.
    static let leadBars = 2.0

    /// Сколько мс на часах займут такты перехода `fromBar…toBar` (зеркало `plannedWallMs` в `controller.svelte.ts`,
    /// общие векторы — `windows/src/player/blend/wall-time.fixture.json`). `held` — темп A держится весь переход
    /// (так играет телефон, `BlendController.heldTempo`, и «Ровный темп»); иначе — плавный ход `BlendMix.tempoAt`,
    /// как на ПК: интеграл по 32 точкам на такт. Перемотки, остановки и поправка фазы сюда не входят.
    static func plannedWallMs(_ plan: TransitionPlan, fromBar: Double, toBar: Double, held: Bool) -> Double {
        let width = max(0, toBar - fromBar)
        guard width > 0, plan.tempoA > 0 else { return 0 }
        if held || !plan.sync { return 240_000 * width / plan.tempoA }
        let samples = Int((width * 32).rounded(.up))
        let step = width / Double(samples)
        var ms = 0.0
        for i in 0..<samples {
            ms += 240_000 * step / (BlendMix.tempoAt(plan, bar: fromBar + (Double(i) + 0.5) * step) ?? plan.tempoA)
        }
        return ms
    }

    /// Поправка громкости на такте (`gainMul` = громкость B под A), как `trimAt` на ПК. Только убавляем — тихий
    /// трек не раздуваем (иначе после перехода он «проседает» обратно): громкий B входит приглушённым, громкий A
    /// притихает к уровню B. К концу перехода поправка плавно (в дБ) уходит в 1 — B выходит на свою громкость.
    static func trim(_ c: BlendCurves, side: BlendSide, bar: Double, gainMul: Double) -> Double {
        let x = min(1, max(0, bar / max(1e-6, c.endBar)))
        if side == .b { return gainMul < 1 ? pow(gainMul, 1 - x) : 1 }
        return gainMul > 1 ? pow(gainMul, -x) : 1
    }

    /// Значение ручки дека на такте. A до начала перехода — в нейтрали; громкость — с поправкой `trim`.
    static func deckValue(_ c: BlendCurves, side: BlendSide, _ p: DeckParam, bar: Double, gainMul: Double = 1) -> Double {
        let rest = c.rest[p]
        if side == .a && bar < 0 { return rest }
        let v = BlendMix.valueAt(c[side][p], rest: rest, bar: bar)
        return p == .gain ? v * trim(c, side: side, bar: bar, gainMul: gainMul) : v
    }

    /// Ручки, у которых в этом переходе есть кривая.
    static func curvedParams(_ c: BlendCurves, side: BlendSide) -> [DeckParam] {
        DeckParam.allCases.filter { !(c[side][$0] ?? []).isEmpty }
    }

    /// Все значения дека на такте (для ручек без кривой — нейтраль).
    static func deckValues(_ c: BlendCurves, side: BlendSide, bar: Double, gainMul: Double = 1) -> DeckValues {
        DeckParam.allCases.reduce(c.rest) { out, p in
            out.with(p, deckValue(c, side: side, p, bar: bar, gainMul: gainMul))
        }
    }

    /// Такты точек рампы в окне: ключевые + равномерные выборки, по порядку, без повторов.
    static func spanBars(_ c: BlendCurves, _ s: BlendSpan) -> [Double] {
        let to = s.bar + s.horizonSec / s.secPerBar
        let stepBars = sampleSec / s.secPerBar
        var bars = Set(BlendMix.keyBars(c, from: s.bar, to: to))
        // накопление сложением, как на ПК, — те же такты до последнего бита
        var x = s.bar + stepBars
        while x < to {
            bars.insert(x)
            x += stepBars
        }
        bars.insert(to)
        return bars.sorted()
    }

    /// Сколько миллисекунд файла B занимает такт общей шкалы. Без синка скорость B остаётся
    /// собственной, а дискретный beatRatio плана только описывает близость сеток.
    static func fileBarB(_ plan: TransitionPlan, barMs: Double) -> Double {
        let ratio = plan.sync ? plan.beatRatio : plan.tempoB / plan.tempoA
        return ratio * barMs
    }

    /// Где должен быть B (мс файла) на такте перехода.
    static func expectedB(_ plan: TransitionPlan, _ anB: BlendAnalysis, bar: Double) -> Double {
        plan.inMs + (bar - Double(plan.inAtBar)) * fileBarB(plan, barMs: BlendPlanner.barMs(anB))
    }

    /// Такт, с которого играет B: у синка — за 2 такта до входа (но не раньше начала файла), у «Эха» — на входе.
    static func startBar(_ plan: TransitionPlan, _ anB: BlendAnalysis) -> Double {
        let inAt = Double(plan.inAtBar)
        if !plan.sync { return inAt }
        let fromFileStart = inAt - plan.inMs / fileBarB(plan, barMs: BlendPlanner.barMs(anB))
        return max(inAt - leadBars, fromFileStart)
    }
}
