package com.folzy.sonar.core.blend

import kotlin.math.ceil
import kotlin.math.round

data class BlendVocalTiming(val confidence: Double, val spans: List<Span>) {
    enum class Role { MAIN, ADLIB }
    data class Span(val startMs: Double, val endMs: Double, val role: Role)
}

data class BlendTail(
    val audibleEndMs: Double, val vocalEnd: Estimate? = null, val coda: Coda? = null,
    val fadeStart: Estimate? = null, val lastBeat: Estimate? = null,
) {
    data class Estimate(val atMs: Double, val confidence: Double)
    data class Coda(val startMs: Double, val endMs: Double, val confidence: Double)
}

object BlendTailAnalysis {
    /** Только внутренняя пауза с возвратом музыки, без догадок по тишине на краю файла. */
    fun protectedPauseEnd(a: BlendAnalysis): Double? {
        if (!a.gridStable) return null
        val sections = a.sections ?: return null
        for (i in sections.size - 2 downTo 0) {
            val section = sections[i]
            val next = sections[i + 1].bar
            if (section.role != BlendSectionRole.BREAK || !(section.confidence >= 0.7) || next <= section.bar) continue
            val end = BlendPlanner.barTime(a, next)
            if (end > a.startMs && end < a.endMs) return end
        }
        return null
    }

    /** Проверка EOF в планировщике независима от длины звучащего материала. */
    fun fitsMaterial(a: BlendAnalysis, b: BlendAnalysis, outMs: Double, endAMs: Double,
                     inMs: Double, usedB: Double, auto: Boolean): Boolean {
        if (!(outMs >= 0 && outMs < a.endMs && endAMs > outMs && inMs >= 0 && usedB > 0 &&
                inMs + usedB <= b.endMs + 0.1 && inMs + usedB > b.startMs)) return false
        if (!auto) return true
        val pause = protectedPauseEnd(a) ?: return true
        return outMs >= pause
    }

    private const val WINDOW = 6
    private const val STEADY = 0.65
    private const val MIN_RHYTHM = 0.12

    private fun average(values: List<Double>, from: Int, until: Int): Double =
        values.subList(from, until).average()

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val i = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[i - 1] + sorted[i]) / 2 else sorted[i]
    }

    private fun rhythmOf(a: BlendAnalysis): List<Double> {
        val n = minOf(a.bars.energy.size, a.bars.low.size, a.bars.mid.size, a.bars.onsets.size)
        return List(n) { minOf(a.bars.low[it], a.bars.onsets[it]) }
    }

    private fun vocalEnd(a: BlendAnalysis, timing: BlendVocalTiming?): BlendTail.Estimate? {
        if (timing == null || timing.confidence !in 0.75..1.0 ||
            timing.spans.any { !(it.startMs >= 0 && it.startMs < it.endMs && it.endMs <= a.endMs) }
        ) return null
        val end = timing.spans.filter { it.role == BlendVocalTiming.Role.MAIN }.maxOfOrNull { it.endMs } ?: return null
        return BlendTail.Estimate(end, timing.confidence)
    }

    private fun fadeOf(a: BlendAnalysis, rhythm: List<Double>, vocalEnd: BlendTail.Estimate?): BlendTail.Estimate? {
        val n = rhythm.size
        for (i in maxOf(WINDOW, n - 24)..n - 4) {
            if (vocalEnd != null && BlendPlanner.barTime(a, i + 1) < vocalEnd.atMs) continue
            if (a.phrases.any { it.kind == PhraseKind.DROP && it.bar > i && it.bar < n }) continue
            val base = average(rhythm, i - WINDOW, i)
            if (base < MIN_RHYTHM) continue
            val first = average(rhythm, i, i + 2) / base
            val last = average(rhythm, n - 2, n) / base
            if (first < 0.55 || first > 0.88 || last > 0.46 || first - last < 0.32) continue
            var low = first
            var rebound = false
            for (j in i + 1 until n - 1) {
                val pair = average(rhythm, j, j + 2) / base
                if (pair > low + 0.12 || rhythm[j] > base * 1.08) { rebound = true; break }
                low = minOf(low, pair)
            }
            if (!rebound) return BlendTail.Estimate(BlendPlanner.barTime(a, i), 0.8)
        }
        return null
    }

    fun analyze(a: BlendAnalysis, vocals: BlendVocalTiming? = null): BlendTail {
        val vocalEnd = vocalEnd(a, vocals)
        val base = BlendTail(audibleEndMs = a.endMs, vocalEnd = vocalEnd)
        val rhythm = rhythmOf(a)
        val n = rhythm.size
        val span = BlendPlanner.barMs(a)
        if (!a.gridStable || !(a.bpmConf >= 0.55) || !span.isFinite() || span <= 0 ||
            !a.firstBeatMs.isFinite() || n < WINDOW + 4 || rhythm.any { !it.isFinite() }
        ) return base
        val ref = median(rhythm)
        if (ref < MIN_RHYTHM) return base
        val lastBeat = (n - 1 downTo 1).firstOrNull { rhythm[it] >= ref * STEADY && rhythm[it - 1] >= ref * STEADY }
            ?.let { BlendTail.Estimate(BlendPlanner.barTime(a, it), 0.75) }
        val fade = fadeOf(a, rhythm, vocalEnd)?.takeIf { lastBeat != null && it.atMs <= lastBeat.atMs }
        val tail = base.copy(lastBeat = lastBeat, fadeStart = fade)
        if (vocalEnd == null) return tail
        val origin = BlendPlanner.barTime(a, 0)
        val start = maxOf(0.0, ceil((vocalEnd.atMs - origin) / span))
        val end = fade?.let { round((it.atMs - origin) / span) } ?: n.toDouble()
        if (start > n || end > n || end - start < 4 ||
            a.phrases.any { it.kind == PhraseKind.DROP && it.bar >= start && it.bar < n }
        ) return tail
        val baseline = median(a.bars.energy.take(n))
        if (!(baseline >= MIN_RHYTHM)) return tail
        if ((start.toInt() until end.toInt()).any { !(rhythm[it] >= ref * STEADY && a.bars.energy[it] >= baseline * 0.55) }) return tail
        return tail.copy(coda = BlendTail.Coda(BlendPlanner.barTime(a, start.toInt()), BlendPlanner.barTime(a, end.toInt()), minOf(0.85, vocalEnd.confidence)))
    }

    fun rhythmicEntries(a: BlendAnalysis): List<Int?> {
        val rhythm = rhythmOf(a)
        if (!a.gridStable || rhythm.size < 2 || rhythm.any { !it.isFinite() }) return emptyList()
        val ref = median(rhythm)
        if (ref < MIN_RHYTHM) return emptyList()
        val result = MutableList<Int?>(rhythm.size) { null }
        var next: Int? = null
        for (i in rhythm.size - 2 downTo 0) {
            if (rhythm[i] >= ref * STEADY && rhythm[i + 1] >= ref * STEADY) next = i
            result[i] = next
        }
        return result
    }
}
