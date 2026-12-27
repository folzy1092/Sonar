package com.folzy.sonar.playback

import com.folzy.sonar.playback.blend.CrossfadeMath
import kotlin.math.ceil

/** Время в секундах, по фактическому порядку с повторами. Позиция меняется отдельно от прогноза. */
internal data class QueueTime(val seconds: Double, val rate: Double) {
    fun remaining(positionMs: Long): String {
        val rest = ceil((seconds - positionMs.coerceAtLeast(0) / 1000.0 / rate).coerceAtLeast(0.0)).toLong()
        fun two(n: Long) = n.toString().padStart(2, '0')
        val minutes = if (rest >= 3600) "${rest / 3600}:${two(rest / 60 % 60)}" else (rest / 60).toString()
        return "$minutes:${two(rest % 60)}"
    }

    data class Entry(val start: Double, val skip: Double)

    companion object {
        fun estimate(lengths: List<Double>, rate: Double, overlap: Double, entry: Entry? = null): QueueTime? {
            if (lengths.isEmpty() || !rate.isFinite() || rate <= 0) return null
            var total = 0.0
            for ((i, length) in lengths.withIndex()) {
                if (!length.isFinite() || length <= 0) return null
                total += length / rate
                if (i == 0) continue
                val from = lengths[i - 1]
                total -= if (i == 1 && entry != null && entry.start in 0.0..from && entry.skip >= 0 && entry.skip < length) {
                    (from - entry.start + entry.skip) / rate
                } else CrossfadeMath.overlapSpan(overlap, from / rate, length / rate)
            }
            return if (total.isFinite()) QueueTime(total, rate) else null
        }
    }
}
