package com.folzy.sonar.core.blend

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// Кривые → значения ручек деков во времени (docs/BLEND.md §6.3) — порт чистой части
// `ios/Sonar/Core/Blend/BlendTimeline.swift` ↔ `windows/src/player/blend/automation.ts` (`deckValue`,
// `curvedParams`, `deckValues`, `spanBars`) и `startBar` / `expectedB` из `controller.svelte.ts`; менять во всех
// местах и в тестах.

/** Окно, на которое движок кладёт рампы. */
data class BlendSpan(
    /** Такт сейчас. */
    val bar: Double,
    /** Время аудио-контекста сейчас, с. */
    val t0: Double,
    /** Секунд на такт при текущем темпе. */
    val secPerBar: Double,
    /** На сколько секунд вперёд класть рампы. */
    val horizonSec: Double,
)

object BlendTimeline {
    /** Шаг выборки кривой между ключевыми тактами, с. */
    const val SAMPLE_SEC = 0.1

    /** У синка B стартует за столько тактов до входа. */
    const val LEAD_BARS = 2.0

    /**
     * Сколько мс на часах займут такты перехода `fromBar…toBar` (зеркало `plannedWallMs` в `controller.svelte.ts`,
     * общие векторы — `windows/src/player/blend/wall-time.fixture.json`). [held] — темп A держится весь переход
     * (так играет телефон, `BlendController.heldTempo`, и «Ровный темп»); иначе — плавный ход `BlendMix.tempoAt`,
     * как на ПК: интеграл по 32 точкам на такт. Перемотки, остановки и поправка фазы сюда не входят.
     */
    fun plannedWallMs(plan: TransitionPlan, fromBar: Double, toBar: Double, held: Boolean): Double {
        val width = max(0.0, toBar - fromBar)
        if (width <= 0 || plan.tempoA <= 0) return 0.0
        if (held || !plan.sync) return 240_000 * width / plan.tempoA
        val samples = ceil(width * 32).toInt()
        val step = width / samples
        var ms = 0.0
        for (i in 0 until samples) {
            ms += 240_000 * step / (BlendMix.tempoAt(plan, fromBar + (i + 0.5) * step) ?: plan.tempoA)
        }
        return ms
    }

    /**
     * Поправка громкости на такте (`gainMul` = громкость B под A), как `trimAt` на ПК. Только убавляем — тихий
     * трек не раздуваем (иначе после перехода он «проседает» обратно): громкий B входит приглушённым, громкий A
     * притихает к уровню B. К концу перехода поправка плавно (в дБ) уходит в 1 — B выходит на свою громкость.
     */
    fun trim(c: BlendCurves, side: BlendSide, bar: Double, gainMul: Double): Double {
        val x = min(1.0, max(0.0, bar / max(1e-6, c.endBar)))
        if (side == BlendSide.B) return if (gainMul < 1) gainMul.pow(1 - x) else 1.0
        return if (gainMul > 1) gainMul.pow(-x) else 1.0
    }

    /** Значение ручки дека на такте. A до начала перехода — в нейтрали; громкость — с поправкой `trim`. */
    fun deckValue(c: BlendCurves, side: BlendSide, p: DeckParam, bar: Double, gainMul: Double = 1.0): Double {
        val rest = c.rest[p]
        if (side == BlendSide.A && bar < 0) return rest
        val v = BlendMix.valueAt(c[side][p], rest, bar)
        return if (p == DeckParam.GAIN) v * trim(c, side, bar, gainMul) else v
    }

    /** Ручки, у которых в этом переходе есть кривая. */
    fun curvedParams(c: BlendCurves, side: BlendSide): List<DeckParam> =
        DeckParam.entries.filter { !c[side][it].isNullOrEmpty() }

    /** Все значения дека на такте (для ручек без кривой — нейтраль). */
    fun deckValues(c: BlendCurves, side: BlendSide, bar: Double, gainMul: Double = 1.0): DeckValues =
        DeckParam.entries.fold(c.rest) { out, p -> out.with(p, deckValue(c, side, p, bar, gainMul)) }

    /** Такты точек рампы в окне: ключевые + равномерные выборки, по порядку, без повторов. */
    fun spanBars(c: BlendCurves, s: BlendSpan): List<Double> {
        val to = s.bar + s.horizonSec / s.secPerBar
        val stepBars = SAMPLE_SEC / s.secPerBar
        val bars = HashSet<Double>(BlendMix.keyBars(c, s.bar, to))
        // накопление сложением, как на ПК, — те же такты до последнего бита
        var x = s.bar + stepBars
        while (x < to) {
            bars.add(x)
            x += stepBars
        }
        bars.add(to)
        return bars.sorted()
    }

    /** Вне синка B играет со своей скоростью. Соотношение сеток применимо только к общему темпу. */
    internal fun barsOfBPerBarOfA(plan: TransitionPlan): Double =
        if (plan.sync) plan.beatRatio else plan.tempoB / plan.tempoA

    /** Где должен быть B (мс файла) на такте перехода. */
    fun expectedB(plan: TransitionPlan, anB: BlendAnalysis, bar: Double): Double =
        plan.inMs + (bar - plan.inAtBar.toDouble()) * barsOfBPerBarOfA(plan) * BlendPlanner.barMs(anB)

    /** Такт, с которого играет B: у синка — за 2 такта до входа (но не раньше начала файла), у «Эха» — на входе. */
    fun startBar(plan: TransitionPlan, anB: BlendAnalysis): Double {
        val inAt = plan.inAtBar.toDouble()
        if (!plan.sync) return inAt
        val fromFileStart = inAt - plan.inMs / (plan.beatRatio * BlendPlanner.barMs(anB))
        return max(inAt - LEAD_BARS, fromFileStart)
    }
}
