package com.folzy.sonar.playback.fx

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Одна и та же кривая для графика и компенсации. */
object EqCurve {
    const val CURVE_POINTS = 256
    const val CURVE_SAMPLE_RATE = 48_000.0
    const val CURVE_MIN_HZ = 20.0
    const val CURVE_MAX_HZ = 20_000.0

    fun position(frequency: Double): Double = ln(frequency / CURVE_MIN_HZ) / ln(CURVE_MAX_HZ / CURVE_MIN_HZ)

    data class Response(
        val rate: Int,
        val estimate: Boolean,
        val points: List<Pair<Double, Double>>,
        val bands: List<Pair<Double, Double>?>,
        val peak: Double,
        val span: Double,
    ) {
        val headroom: Double get() = max(0.0, peak)
        val unavailable: List<Int> get() = bands.indices.filter { bands[it] == null }
    }

    /** АЧХ каскада, включая накопление усиления соседних полос. Коэффициенты округлены как в Equalizer.rebuild. */
    fun response(gains: List<Double>, sampleRate: Int?, count: Int = CURVE_POINTS): Response {
        val actual = sampleRate?.takeIf { it in 8000..384000 }
        val rate = actual?.toDouble() ?: CURVE_SAMPLE_RATE
        val top = min(CURVE_MAX_HZ, rate / 2 - 1)
        val filters = EqMath.filters(EqMath.normalize(gains), rate).filterNot { it.isIdentity }.map {
            Biquad(it.b0.toFloat().toDouble(), it.b1.toFloat().toDouble(), it.b2.toFloat().toDouble(),
                it.a1.toFloat().toDouble(), it.a2.toFloat().toDouble())
        }
        fun db(frequency: Double) = filters.sumOf { it.responseDb(frequency, rate) }
        val n = count.coerceIn(2, 4096)
        val points = List(n) { i ->
            val part = i.toDouble() / (n - 1)
            val frequency = (CURVE_MIN_HZ * (top / CURVE_MIN_HZ).pow(part)).toFloat().toDouble()
            part to db(frequency)
        }
        val bands = EqMath.frequencies.map { hz ->
            if (EqMath.available(hz, rate)) position(hz) / position(top) to db(hz) else null
        }
        // Полки продолжаются за границей видимого графика. Для запаса считаем и их предельные значения.
        val visible = points + bands.filterNotNull()
        val peak = maxOf(visible.maxOf { it.second }, db(0.0), db(rate / 2))
        val span = max(EqMath.MAX_DB, visible.maxOf { abs(it.second) })
        return Response(rate.toInt(), actual == null, points, bands, peak, span)
    }
}
