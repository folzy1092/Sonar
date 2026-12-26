package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Общие с windows/src/player/blend/pulse.ts надёжность сетки и акценты в окне перехода. */
internal object BlendPulse {
    class Profile(val pulse: List<Int>, val accents: List<Int>)

    fun localPulse(f: BlendFrames, starts: List<Double>, barMs: Double, kicks: List<Int>): Profile {
        val pulse = ArrayList<Int>(starts.size)
        val accents = ArrayList<Int>(starts.size)
        val beat = barMs / 4
        val radius = minOf(145.0, beat * 0.36)
        fun flux(i: Int) = f.fluxLow[i] + 0.25 * f.fluxMid[i]
        var threshold = 0.0
        for (i in 0 until f.count) threshold = maxOf(threshold, flux(i) * 0.075)
        for ((bar, start) in starts.withIndex()) {
            var total = 0.0
            var hits = 0
            val strong = DoubleArray(4)
            for (k in strong.indices) {
                val t = start + k * beat
                val from = maxOf(1, ceil(BlendFeatures.frameAt(t - radius)).toInt())
                val end = minOf(f.count - 2, floor(BlendFeatures.frameAt(t + radius)).toInt())
                var peak = threshold
                var index = -1
                for (i in from..end) {
                    val v = flux(i)
                    if (v > peak && v > flux(i - 1) && v >= flux(i + 1)) {
                        peak = v
                        index = i
                    }
                }
                if (index < 0) continue
                val error = abs(BlendFeatures.frameTimeMs(index) - t)
                hits++
                total += ((90 - error) / 65).coerceIn(0.0, 1.0)
                if (error <= 45) {
                    for (j in index..minOf(index + 2, f.count - 1)) {
                        strong[k] = maxOf(strong[k], f.low[j] + 0.2 * f.mid[j])
                    }
                }
            }
            // Регулярные удары за пределами окна — признак смещения, даже если на сетке пусто.
            val score = if (hits >= 2) BlendMath.jsRoundInt(100 * total / hits) else {
                val off = (0..3).count { (kicks[bar] and (0xE shl (it * 4))) != 0 }
                if (off >= 3) 0 else -1
            }
            pulse.add(score)
            val limit = 0.45 * strong.max()
            var mask = 0
            for (k in strong.indices) if (strong[k] > limit) mask = mask or (1 shl k)
            accents.add(mask)
        }
        return Profile(pulse, accents)
    }

    private fun steady(bars: BlendBars, from: Int, n: Int): Boolean {
        val pulse = bars.pulse ?: return true
        var weak = 0
        for (i in from until minOf(from + n, pulse.size)) {
            val value = pulse[i]
            if (value < 0) continue
            if (value < 35 || (value < 60 && ++weak >= 2)) return false
        }
        return true
    }

    /** «Раз» и третья доля быстрого такта должны совпасть с сильными долями медленного. */
    private fun octave(slow: BlendBars, s: Int, fast: BlendBars, f: Int, n: Int): Boolean {
        val slowHits = slow.accents ?: return false
        val fastHits = fast.accents ?: return false
        var support = 0
        for (i in 0 until n) {
            val mask = fastHits.getOrNull(f + i) ?: continue
            val pair = ((slowHits.getOrNull(s + i / 2) ?: 0) shr (2 * (i % 2))) and 3
            if (pair == 0) continue
            if (mask == 10) return false
            if (mask == 5 && pair == 3) support++
        }
        return support >= 2
    }

    fun localSync(a: BlendBars, b: BlendBars, out: Int, entry: Int, bars: Int, ratio: Double): Boolean {
        if (!steady(a, out, bars) || !steady(b, entry, ceil(bars * ratio).toInt())) return false
        if (ratio == 1.0 || (a.pulse == null && b.pulse == null)) return true
        return if (ratio == 2.0) octave(a, out, b, entry, bars * 2) else octave(b, entry, a, out, bars)
    }
}
