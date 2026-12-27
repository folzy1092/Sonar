package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class BlendSectionRole {
    @SerialName("intro") INTRO,
    @SerialName("verse") VERSE,
    @SerialName("build") BUILD,
    @SerialName("chorus") CHORUS,
    @SerialName("break") BREAK,
    @SerialName("outro") OUTRO,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
data class BlendSection(val bar: Int, val role: BlendSectionRole, val confidence: Double)

/** Зеркало windows/src/player/blend/sections.ts. Сравниваем одинаковые позиции фраз по хроме и динамике. */
internal object BlendSections {
    private class Span(val bar: Int, val n: Int, val level: Double, val rises: Int, val change: Double)

    private fun distance(bars: BlendBars, chroma: List<FloatArray>, a: Int, b: Int, n: Int): Double {
        var total = 0.0
        var known = 0
        for (k in 0 until n) {
            val x = chroma[a + k]
            val y = chroma[b + k]
            var aa = 0.0
            var bb = 0.0
            var ab = 0.0
            for (j in 0 until 12) {
                aa += x[j].toDouble() * x[j]
                bb += y[j].toDouble() * y[j]
                ab += x[j].toDouble() * y[j]
            }
            if (aa <= 0 || bb <= 0) continue
            total += 1 - ab / sqrt(aa * bb) + 0.5 * abs(bars.energy[a + k] - bars.energy[b + k]) +
                0.4 * abs(bars.onsets[a + k] - bars.onsets[b + k])
            known++
        }
        return if (known >= n * 0.75) total / known else Double.POSITIVE_INFINITY
    }

    fun sectionsOf(bars: BlendBars, chroma: List<FloatArray>, phrases: List<BlendPhrase>): List<BlendSection> {
        val spans = phrases.mapIndexed { i, phrase ->
            val bar = phrase.bar
            val end = phrases.getOrNull(i + 1)?.bar ?: bars.energy.size
            var level = 0.0
            var rises = 0
            for (j in bar until end) {
                level += 0.55 * bars.energy[j] + 0.25 * bars.onsets[j] + 0.2 * bars.low[j]
                if (j > bar && bars.energy[j] > bars.energy[j - 1]) rises++
            }
            Span(bar, end - bar, level / (end - bar), rises, bars.energy[end - 1] - bars.energy[bar])
        }
        val out = spans.map { BlendSection(it.bar, BlendSectionRole.UNKNOWN, 0.0) }.toMutableList()
        val peak = spans.maxOfOrNull { it.level } ?: return out
        if (spans.size < 3 || peak < 0.1) return out
        val repeats = DoubleArray(spans.size)
        for ((i, x) in spans.withIndex()) {
            if (x.n < 4) continue
            if (x.level < 0.42 * peak) {
                when {
                    i == 0 -> out[i] = BlendSection(x.bar, BlendSectionRole.INTRO, 0.85)
                    i == spans.lastIndex -> out[i] = BlendSection(x.bar, BlendSectionRole.OUTRO, 0.85)
                    spans[i - 1].level > 0.5 * peak && spans[i + 1].level > 0.5 * peak ->
                        out[i] = BlendSection(x.bar, BlendSectionRole.BREAK, 0.8)
                }
            } else if (x.change >= 0.25 * peak && x.rises >= 0.6 * (x.n - 1) &&
                i < spans.lastIndex && spans[i + 1].level >= x.level) {
                out[i] = BlendSection(x.bar, BlendSectionRole.BUILD, 0.8)
            } else {
                // Соседняя часть петли не считается повтором. Поиск ограничен 32 фразами.
                for (j in maxOf(0, i - 32)..i - 2) {
                    val y = spans[j]
                    if (y.n != x.n || out[j].role != BlendSectionRole.UNKNOWN || abs(y.level - x.level) > 0.12 * peak) continue
                    val delta = distance(bars, chroma, x.bar, y.bar, x.n)
                    if (delta > 0.15) continue
                    val score = BlendMath.jsRound(minOf(0.95, 0.9 - delta) * 100) / 100
                    repeats[i] = maxOf(repeats[i], score)
                    repeats[j] = maxOf(repeats[j], score)
                }
            }
        }
        val loud = 0.82 * peak
        val low = (0.42 * peak)..(0.72 * peak)
        if (spans.indices.any { repeats[it] > 0 && spans[it].level >= loud } &&
            spans.indices.any { repeats[it] > 0 && spans[it].level in low }) {
            for ((i, x) in spans.withIndex()) {
                if (repeats[i] <= 0) continue
                if (x.level >= loud) out[i] = BlendSection(x.bar, BlendSectionRole.CHORUS, repeats[i])
                else if (x.level in low) out[i] = BlendSection(x.bar, BlendSectionRole.VERSE, repeats[i])
            }
        }
        return out
    }

    // В одиночном дропе требуем два сильных такта, чтобы не реагировать на один удар.
    fun climaxEnd(a: BlendAnalysis): Int {
        if (!a.gridStable) return 0
        val energy = a.bars.energy
        var end = 0
        for ((bar, kind) in a.phrases) {
            if (kind != PhraseKind.DROP || bar < 2 || bar >= energy.lastIndex) continue
            val level = minOf(energy[bar], energy[bar + 1])
            val before = (energy[bar - 2] + energy[bar - 1]) / 2
            if (level >= 0.7 && level >= before + 0.2) end = maxOf(end, bar + 2)
        }
        return end
    }

    fun cutFactor(sections: List<BlendSection>?, anchor: Int, end: Int): Double {
        if (sections == null || anchor >= end) return 1.0
        for (i in sections.indices.reversed()) {
            if ((sections.getOrNull(i + 1)?.bar ?: end) <= anchor) break
            val section = sections[i]
            if (section.confidence >= 0.7 &&
                (section.role == BlendSectionRole.CHORUS || section.role == BlendSectionRole.BREAK)) return 0.15
        }
        return 1.0
    }
}
