package com.folzy.sonar.core.blend

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow

// Зеркало windows/src/player/blend/arrangement.ts. Время реплик дано в миллисекундах исходной записи.
internal object BlendArrangement {
    fun reliableSpans(cues: BlendVocalTiming?, duration: Double): List<BlendVocalTiming.Span> {
        if (cues == null || cues.confidence !in 0.75..1.0) return emptyList()
        return cues.spans.filter { it.startMs >= 0 && it.startMs < it.endMs && it.endMs <= duration }
            .sortedBy { it.startMs }
    }

    private fun weight(span: BlendVocalTiming.Span) = if (span.role == BlendVocalTiming.Role.MAIN) 1.0 else 0.25

    /** Слышимое пересечение в секундах. Начало шкалы B — фактический вход, темп соответствует движку. */
    fun vocalOverlap(
        plan: TransitionPlan, a: List<BlendVocalTiming.Span>, b: List<BlendVocalTiming.Span>,
        barA: Double, barB: Double, held: Boolean,
    ): Double {
        val join = plan.inAtBar.toDouble()
        val until = if (plan.kind == BlendKind.ECHO) join + BlendPlanner.ECHO_DRY_FADE_BARS else plan.bars.toDouble()
        if (a.isEmpty() || b.isEmpty() || join >= until) return 0.0
        val ratio = BlendTimeline.barsOfBPerBarOfA(plan)
        fun startB(bar: Double) = plan.inMs + (bar - join) * ratio * barB
        val curves = BlendMix.curvesFor(plan, 24_000.0)
        val gain = 10.0.pow(plan.gainDb / 20)
        var seconds = 0.0
        for (left in a) {
            val start = maxOf(join, (left.startMs - plan.outMs) / barA)
            if (start >= until) break
            val end = minOf(until, (left.endMs - plan.outMs) / barA)
            if (start >= end) continue
            for (right in b) {
                if (right.startMs >= startB(end)) break
                if (right.endMs <= startB(start)) continue
                var from = maxOf(start, join + (right.startMs - plan.inMs) / (ratio * barB))
                val hi = minOf(end, join + (right.endMs - plan.inMs) / (ratio * barB))
                val weight = weight(left) * weight(right)
                while (from < hi) {
                    val width = minOf(0.125, hi - from)
                    val at = from + width / 2
                    val level = BlendTimeline.deckValue(curves, BlendSide.A, DeckParam.GAIN, at, gain) *
                        BlendTimeline.deckValue(curves, BlendSide.B, DeckParam.GAIN, at, gain)
                    val tempo = if (held) plan.tempoA else BlendMix.tempoAt(plan, at) ?: plan.tempoA
                    seconds += width * 240 / tempo * level * weight
                    from += 0.125
                }
            }
        }
        return seconds
    }

    private fun strong(bars: BlendBars, index: Int) = (bars.low.getOrNull(index) ?: 0.0) >= 0.6 &&
        (bars.onsets.getOrNull(index) ?: 0.0) >= 0.6 && (bars.energy.getOrNull(index) ?: 0.0) >= 0.6

    fun denseAt(a: BlendAnalysis, index: Int) = a.gridStable && strong(a.bars, index) && strong(a.bars, index + 1)

    /** Ждём два устойчивых такта баса B. При непрерывном басе ищем спад A вблизи середины. */
    fun bassTransfer(a: BlendAnalysis, b: BlendAnalysis, out: Int, entry: Int, n: Int, ratio: Double): Double? {
        if (!a.gridStable || !b.gridStable) return null
        // Обе карты v2 различают отсутствие серии и отсутствие анализа. К оценке v1 здесь не возвращаемся.
        if (a.bars.kicks != null && b.bars.kicks != null) return BlendGroove.guidedSwap(a.bars, b.bars, out, entry, n, ratio)
        val middle = n / 2.0
        fun hit(j: Int) = (b.bars.low.getOrNull(j) ?: 0.0) >= 0.4 && (b.bars.onsets.getOrNull(j) ?: 0.0) >= 0.35
        val first = (entry until b.bars.low.size).firstOrNull { hit(it) && hit(it + 1) } ?: return null
        val attack = (first - entry) / ratio
        if (attack > middle && (a.bars.low.getOrNull(out + middle.toInt()) ?: 0.0) >= 0.4) {
            return minOf(n - 0.25, attack)
        }
        val from = maxOf(1, ceil(middle - 1).toInt(), ceil(attack).toInt())
        for (i in from..minOf(n - 1, (middle + 1).toInt())) {
            val before = a.bars.low.getOrNull(out + i - 1) ?: continue
            val after = a.bars.low.getOrNull(out + i) ?: continue
            val j = entry + floor(i * ratio).toInt()
            if (before - after > 0.3 && (b.bars.low.getOrNull(j) ?: 0.0) >= 0.4) return i.toDouble()
        }
        return null
    }
}
