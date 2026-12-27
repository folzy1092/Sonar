package com.folzy.sonar.core.blend

import kotlin.math.pow
import kotlin.math.sqrt

// Такты, энергия по тактам и фразы для сведения (docs/BLEND.md §4.3, пп. 6–7) — порт
// `ios/Sonar/Core/Blend/BlendStructure.swift` ↔ `windows/src/player/blend/structure.ts`; менять во всех местах.
//
// Фразы: границы по 8 тактов, но если на 4-м такте «новизна» (ядро Фута по сходству тактов) даёт
// явный пик — граница там. Метки считаются от медианы энергии без крайних фраз, иначе тихое интро и
// аутро тянут её вниз и «дроп» не отличить от тела трека.

/** Признаки тактов и хрома каждого такта (для новизны). */
class BlendBarFeatures(val bars: BlendBars, val chroma: List<FloatArray>)

object BlendStructure {
    const val PHRASE_BARS = 8
    const val SHORT_PHRASE_BARS = 4

    /** Полуширина ядра Фута, тактов. */
    const val KERNEL_BARS = 4
    const val QUIET_RATIO = 0.6
    const val DROP_RATIO = 1.6

    /** Сколько тактов подряд должна расти энергия, чтобы фраза была «build». */
    const val BUILD_BARS = 4

    /** Начала полных тактов (мс) от доли «раз». */
    fun barStarts(g: BlendGrid, downbeat: Int, endMs: Double): List<Double> {
        val out = ArrayList<Double>()
        var b = 0
        while (true) {
            val t = g.beatTime(downbeat + BEATS_PER_BAR * b)
            if (t + BEATS_PER_BAR.toDouble() * g.beatMs > endMs) return out
            out.add(t)
            b += 1
        }
    }

    private fun round3(x: Double): Double = BlendMath.jsRound(x * 1000) / 1000

    private fun normalized(xs: List<Double>): List<Double> {
        val top = xs.fold(0.0) { a, b -> maxOf(a, b) }
        return xs.map { if (top > 0) round3(it / top) else 0.0 }
    }

    /** Средние признаки кадров каждого такта + хрома такта (для новизны). */
    fun barFeatures(f: BlendFrames, starts: List<Double>, barMs: Double): BlendBarFeatures {
        val energy = ArrayList<Double>()
        val low = ArrayList<Double>()
        val mid = ArrayList<Double>()
        val onsets = ArrayList<Double>()
        val highAttack = ArrayList<Double>()
        val chroma = ArrayList<FloatArray>()
        for (t in starts) {
            val a = maxOf(0, BlendMath.jsRoundInt(BlendFeatures.frameAt(t)))
            val b = minOf(f.count, maxOf(a + 1, BlendMath.jsRoundInt(BlendFeatures.frameAt(t + barMs))))
            var sumRms = 0.0
            var sumLow = 0.0
            var sumMid = 0.0
            var high = 0.0
            var sumOnsets = 0.0
            val c = FloatArray(12)
            for (i in a until b) {
                sumRms += f.rms[i].toDouble()
                sumLow += f.low[i].toDouble()
                sumMid += f.mid[i].toDouble()
                high += f.fluxHigh[i].toDouble()
                sumOnsets += f.fluxLow[i].toDouble() + f.fluxMid[i].toDouble() + f.fluxHigh[i].toDouble()
                for (k in 0 until 12) c[k] = (c[k].toDouble() + f.chroma[i * 12 + k].toDouble()).toFloat()
            }
            val n = (b - a).toDouble()
            energy.add(sumRms / n)
            low.add(sumLow / n)
            mid.add(sumMid / n)
            onsets.add(sumOnsets / n)
            highAttack.add(if (sumOnsets > 1e-8) high / sumOnsets else 0.0)
            chroma.add(c)
        }
        val kicks = BlendGroove.kickMasks(f, starts, barMs)
        val profile = BlendPulse.localPulse(f, starts, barMs, kicks)
        val tonal = BlendLocalKey.tonalWindows(chroma)
        val bars = BlendBars(
            normalized(energy), normalized(low), normalized(mid), normalized(onsets),
            kicks = kicks, pulse = profile.pulse, accents = profile.accents,
            localKey = tonal.keys, localKeyConf = tonal.confidence, highAttack = highAttack,
        )
        return BlendBarFeatures(bars, chroma)
    }

    private fun barVectors(bars: BlendBars, chroma: List<FloatArray>): List<DoubleArray> =
        chroma.mapIndexed { i, c ->
            val total = c.fold(0.0) { a, v -> a + v.toDouble() }
            val sum = if (total == 0.0) 1.0 else total
            DoubleArray(15) { k ->
                when {
                    k < 12 -> c[k].toDouble() / sum
                    k == 12 -> bars.energy[i]
                    k == 13 -> bars.low[i]
                    else -> bars.mid[i]
                }
            }
        }

    private fun cosine(a: DoubleArray, b: DoubleArray): Double {
        var ab = 0.0
        var aa = 0.0
        var bb = 0.0
        for (i in a.indices) {
            ab += a[i] * b[i]
            aa += a[i] * a[i]
            bb += b[i] * b[i]
        }
        return if (aa > 0 && bb > 0) ab / sqrt(aa * bb) else 1.0
    }

    /** Новизна на границе каждого такта: ядро-шахматка по матрице косинусного сходства. */
    fun novelty(vectors: List<DoubleArray>): List<Double> {
        val n = vectors.size
        val out = DoubleArray(n)
        if (n <= 1) return out.toList()
        for (b in 1 until n) {
            var s = 0.0
            var count = 0
            for (i in -KERNEL_BARS until KERNEL_BARS) {
                for (j in -KERNEL_BARS until KERNEL_BARS) {
                    val x = b + i
                    val y = b + j
                    if (x < 0 || y < 0 || x >= n || y >= n) continue
                    val sign = if ((i < 0) == (j < 0)) 1.0 else -1.0
                    s += sign * cosine(vectors[x], vectors[y])
                    count += 1
                }
            }
            out[b] = if (count > 0) maxOf(0.0, s / count.toDouble()) else 0.0
        }
        return out.toList()
    }

    /** Номера тактов, с которых начинаются фразы: по 8, раньше на 4, если там явный пик новизны. */
    fun phraseBounds(nov: List<Double>): List<Int> {
        val n = nov.size
        if (n == 0) return emptyList()
        val mean = nov.fold(0.0) { a, v -> a + v } / n.toDouble()
        val sd = sqrt(nov.fold(0.0) { a, v -> a + (v - mean).pow(2) } / n.toDouble())
        val out = arrayListOf(0)
        var b = 0
        while (true) {
            val short = b + SHORT_PHRASE_BARS
            val long = b + PHRASE_BARS
            val early = short < n && nov[short] > mean + sd && nov[short] >= (if (long < n) nov[long] else 0.0)
            b = if (early) short else long
            if (b >= n) return out
            out.add(b)
        }
    }

    private fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val s = xs.sorted()
        val m = s.size shr 1
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    private fun avg(xs: List<Double>): Double =
        if (xs.isEmpty()) 0.0 else xs.fold(0.0) { a, v -> a + v } / xs.size.toDouble()

    private fun rises(xs: List<Double>): Boolean {
        var run = 0
        var prev: Double? = null
        for (x in xs) {
            val p = prev
            if (p != null) run = if (x > p) run + 1 else 0
            if (run >= BUILD_BARS) return true
            prev = x
        }
        return false
    }

    private class Span(val a: Int, val b: Int)

    /** Метки фраз по энергии и низу тактов. */
    fun phraseKinds(bars: BlendBars, bounds: List<Int>): List<BlendPhrase> {
        val n = bars.energy.size
        val spans = bounds.mapIndexed { i, bar -> Span(bar, if (i + 1 < bounds.size) bounds[i + 1] else n) }
        val energy = spans.map { avg(bars.energy.subList(it.a, it.b)) }
        val low = spans.map { avg(bars.low.subList(it.a, it.b)) }
        val inner = if (spans.size > 2) spans.subList(1, spans.size - 1) else spans
        val ref = median(inner.flatMap { bars.energy.subList(it.a, it.b) })
        val quiet = energy.map { it < QUIET_RATIO * ref }
        val kinds = MutableList(spans.size) { PhraseKind.BODY }
        var i = 0
        while (i < spans.size && quiet[i]) {
            kinds[i] = PhraseKind.INTRO
            i += 1
        }
        var j = spans.size - 1
        while (j > 0 && quiet[j] && kinds[j] != PhraseKind.INTRO) {
            kinds[j] = PhraseKind.OUTRO
            j -= 1
        }
        for (s in spans.indices) {
            if (kinds[s] != PhraseKind.BODY) continue
            val p = s - 1
            val jump = p >= 0 && energy[s] >= DROP_RATIO * energy[p] && low[s] >= DROP_RATIO * low[p]
            if (jump && (kinds[p] == PhraseKind.BUILD || quiet[p])) {
                kinds[s] = PhraseKind.DROP
            } else if (rises(bars.energy.subList(spans[s].a, spans[s].b))) {
                kinds[s] = PhraseKind.BUILD
            }
        }
        return spans.mapIndexed { idx, span -> BlendPhrase(span.a, kinds[idx]) }
    }

    fun phrases(bars: BlendBars, chroma: List<FloatArray>): List<BlendPhrase> =
        phraseKinds(bars, phraseBounds(novelty(barVectors(bars, chroma))))
}
