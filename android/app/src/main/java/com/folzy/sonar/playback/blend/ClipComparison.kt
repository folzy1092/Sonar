package com.folzy.sonar.playback.blend

import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

/** Один курсор на обе пробы. Нажатие во время рампы разворачивает её с текущего значения. */
internal class ClipComparison(private val first: FloatArray, private val second: FloatArray? = null) {
    val selected = AtomicInteger(0)
    private var mix = 0f
    private var frame = 0
    val frames = maxOf(first.size, second?.size ?: first.size) / 2

    init {
        require(frames > 0)
        fun level(v: FloatArray): Pair<Double, Float> {
            var sum = 0.0
            var peak = 0f
            for (sample in v) {
                sum += sample.toDouble() * sample
                peak = maxOf(peak, abs(sample))
            }
            val rms = sqrt(sum / v.size)
            require(rms.isFinite() && rms > 1e-6)
            return rms to peak
        }
        val (a, pa) = level(first)
        val (b, pb) = if (second == null) a to pa else level(second)
        val target = minOf(a, b, a * .9 / pa, b * .9 / pb)
        fun scale(v: FloatArray, gain: Float) {
            for (i in v.indices) v[i] *= gain
        }
        scale(first, (target / a).toFloat())
        second?.let { scale(it, (target / b).toFloat()) }
    }

    fun read(out: FloatArray): Int {
        val useB = second != null && selected.get() == 1
        val target = if (useB) 1f else 0f
        val end = (if (useB) checkNotNull(second).size else first.size) / 2
        val n = minOf(maxOf(0, end - frame), out.size / 2)
        if (frame == 0) mix = target
        for (i in 0 until n) {
            mix += (target - mix).coerceIn(-1f / 288, 1f / 288)
            val edge = minOf(1f, (end - 1 - frame) / 192f)
            for (ch in 0..1) {
                val index = 2 * frame + ch
                val a = first.getOrNull(index) ?: 0f
                val b = second?.getOrNull(index) ?: 0f
                out[2*i+ch] = (a + mix * (b - a)) * edge
            }
            frame++
        }
        return 2 * n
    }
}
