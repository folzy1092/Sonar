package com.folzy.sonar.core.blend

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Громкость трека, грубый LUFS (docs/BLEND.md §4.3, п. 9) — порт `ios/Sonar/Core/Blend/BlendLoudness.swift`
// ↔ `windows/src/player/blend/loudness.ts`; менять во всех местах.
//
// K-фильтр (полка +4 дБ и срез низа, как в BS.1770, коэффициенты по RBJ под 11 025 Гц), блоки 400 мс
// с шагом 100 мс, отсечка −70 LUFS и −10 LU от среднего. Точность ±1 LU не нужна — нужна разница
// громкостей двух треков.

object BlendLoudness {
    const val SHELF_HZ = 1681.97
    const val SHELF_DB = 4.0
    const val SHELF_Q = 0.7071
    const val HPF_HZ = 38.13
    const val HPF_Q = 0.5003
    const val BLOCK_MS = 400.0
    const val STEP_MS = 100.0
    const val ABS_GATE = -70.0
    const val REL_GATE = -10.0

    /** Ниже — тишина: громкости нет. */
    const val SILENT_LUFS = -70.0

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double)

    private const val SR = BlendFeatures.SAMPLE_RATE.toDouble()

    private fun highShelf(f0: Double, db: Double, q: Double): Biquad {
        val a = 10.0.pow(db / 40)
        val w = (2 * PI * f0) / SR
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        val s = 2 * sqrt(a) * alpha
        val a0 = a + 1 - (a - 1) * c + s
        return Biquad(
            b0 = (a * (a + 1 + (a - 1) * c + s)) / a0,
            b1 = (-2 * a * (a - 1 + (a + 1) * c)) / a0,
            b2 = (a * (a + 1 + (a - 1) * c - s)) / a0,
            a1 = (2 * (a - 1 - (a + 1) * c)) / a0,
            a2 = (a + 1 - (a - 1) * c - s) / a0,
        )
    }

    private fun highPass(f0: Double, q: Double): Biquad {
        val w = (2 * PI * f0) / SR
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        val a0 = 1 + alpha
        return Biquad((1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, (-2 * c) / a0, (1 - alpha) / a0)
    }

    /** Биквад по отсчётам. Как на ПК: выход хранится во `Float`, а состояние `y1`/`y2` — в `Double`. */
    private fun filter(x: FloatArray, q: Biquad, y: FloatArray, checkActive: () -> Unit) {
        var x1 = 0.0
        var x2 = 0.0
        var y1 = 0.0
        var y2 = 0.0
        for (i in x.indices) {
            if (i % 65536 == 0) checkActive()
            val xi = x[i].toDouble()
            val v = q.b0 * xi + q.b1 * x1 + q.b2 * x2 - q.a1 * y1 - q.a2 * y2
            x2 = x1
            x1 = xi
            y2 = y1
            y1 = v
            y[i] = v.toFloat()
        }
    }

    private fun lufs(meanSquare: Double): Double = -0.691 + 10 * log10(meanSquare)

    /** Интегральная громкость моно 11 025 Гц, ~LUFS с точностью 0.1. */
    fun loudness(mono: FloatArray, checkActive: () -> Unit = {}): Double =
        loudness(mono, null, checkActive)

    fun loudness(mono: FloatArray, local: MutableList<Double>?, checkActive: () -> Unit): Double {
        // Биквад хранит предыдущее состояние отдельно, второй проход может писать в тот же буфер.
        val k = FloatArray(mono.size)
        filter(mono, highShelf(SHELF_HZ, SHELF_DB, SHELF_Q), k, checkActive)
        filter(k, highPass(HPF_HZ, HPF_Q), k, checkActive)
        if (local != null) for (first in k.indices step SR.toInt()) {
            checkActive()
            val last = minOf(first + SR.toInt(), k.size)
            var power = 0.0
            for (i in first until last) power += k[i].toDouble() * k[i]
            val value = lufs(power / (last - first))
            local.add(if (value.isFinite()) maxOf(SILENT_LUFS, BlendMath.round(value, 1)) else SILENT_LUFS)
        }
        val block = BlendMath.jsRoundInt((BLOCK_MS / 1000) * SR)
        val step = BlendMath.jsRoundInt((STEP_MS / 1000) * SR)
        val blocks = ArrayList<Double>()
        var start = 0
        while (start + block <= k.size) {
            checkActive()
            var s = 0.0
            for (i in start until start + block) s += k[i].toDouble() * k[i].toDouble()
            val ms = s / block
            if (ms > 0 && lufs(ms) > ABS_GATE) blocks.add(ms)
            start += step
        }
        if (blocks.isEmpty()) return SILENT_LUFS
        val gate = lufs(blocks.sum() / blocks.size) + REL_GATE
        val kept = blocks.filter { lufs(it) > gate }
        return BlendMath.jsRound(lufs(kept.sum() / kept.size) * 10) / 10
    }
}
