package com.folzy.sonar.core.blend

import kotlin.math.ceil

/** Зеркало windows/src/player/blend/groove.ts. В каждом такте 16 позиций для низких атак. */
internal object BlendGroove {
    fun kickMasks(f: BlendFrames, starts: List<Double>, barMs: Double): List<Int> {
        val masks = IntArray(starts.size)
        if (starts.isEmpty() || !(barMs > 0.0)) return masks.toList()
        var top = 0.0
        var rise = 0.0
        for (i in 0 until f.count) {
            top = maxOf(top, f.low[i].toDouble())
            rise = maxOf(rise, f.fluxLow[i].toDouble())
        }
        if (!(top > 0 && rise > 0)) return masks.toList()
        for (i in 1 until f.count - 2) {
            val peak = f.fluxLow[i].toDouble()
            if (peak < 0.24 * rise || peak <= f.fluxLow[i - 1] || peak < f.fluxLow[i + 1]) continue
            val energy = maxOf(f.low[i], f.low[i + 1], f.low[i + 2]).toDouble()
            if (energy < 0.04 * top || energy < 0.2 * maxOf(f.mid[i], f.mid[i + 1], f.mid[i + 2]) ||
                (i >= 2 && f.low[i - 2] > 0.65 * energy)) continue
            val tick = BlendMath.jsRoundInt((BlendFeatures.frameTimeMs(i) - starts[0]) * 16 / barMs)
            if (tick in 0 until 16 * masks.size) {
                val bar = tick shr 4
                masks[bar] = masks[bar] or (1 shl (tick and 15))
            }
        }
        return masks.toList()
    }

    /** Абсолютные позиции в шестнадцатых. Склеиваем соседние биты, одиночки и пары не образуют серии. */
    fun groove(masks: List<Int>, from: Int, until: Double): List<Int> {
        val attacks = ArrayList<Int>()
        var first = 0
        var previous = -16
        var length = 0
        for (i in maxOf(0, from) until minOf(masks.size, ceil(until).toInt())) {
            for (k in 0 until 16) {
                val tick = i * 16 + k
                if (masks[i] and (1 shl k) == 0 || tick >= until * 16) continue
                val gap = tick - previous
                if (gap < 2) continue
                if (gap > 8) {
                    length = 0
                    first = tick
                }
                length++
                if (length == 3) {
                    attacks.add(first)
                    attacks.add(previous)
                }
                if (length >= 3) attacks.add(tick)
                previous = tick
            }
        }
        return attacks
    }

    fun guidedSwap(a: BlendBars, b: BlendBars, out: Int, entry: Int, n: Int, ratio: Double): Double? {
        val aHits = a.kicks ?: return null
        val bHits = b.kicks ?: return null
        if (!(ratio > 0.0)) return null
        val middle = n / 2.0
        val incoming = groove(bHits, entry, entry + n * ratio + 1).map { (it / 16.0 - entry) / ratio }
        val first = incoming.firstOrNull() ?: return null
        if (first > middle && (a.low.getOrNull(out + middle.toInt()) ?: 0.0) >= 0.4) {
            return minOf(n - 0.25, first)
        }
        val outgoing = groove(aHits, out, (out + n).toDouble())
        var target = middle
        if (outgoing.isNotEmpty()) {
            val last = outgoing.last()
            val after = (last + last - outgoing[outgoing.lastIndex - 1]) / 16.0 - out
            if (after >= middle - 1 && after < middle) target = after
        }
        // Устойчивое ослабление A около середины важнее номинальной середины.
        for (i in maxOf(1, ceil(middle - 1).toInt())..minOf(n - 1, (middle + 1).toInt())) {
            val before = a.low.getOrNull(out + i - 1) ?: continue
            val after = a.low.getOrNull(out + i) ?: continue
            if (before - after > 0.3) {
                target = i.toDouble()
                break
            }
        }
        return incoming.firstOrNull { it >= target && it <= middle + 1 && it <= n - 0.25 }
    }
}
