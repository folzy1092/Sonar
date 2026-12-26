package com.folzy.sonar.core.blend

/** Доли от измеренного диапазона энергии сета в начале, середине и конце. */
data class SetEnergy(val warmup: Int, val peak: Int, val finish: Int) {
    init { require(warmup in 0..100 && peak in 0..100 && finish in 0..100) }

    internal fun target(index: Int, count: Int, lo: Double, hi: Double): Double {
        val t = (index.toDouble() / maxOf(1, count - 1)).coerceIn(0.0, 1.0)
        val percent = if (t <= 0.5) warmup + (peak - warmup) * (2 * t) else peak + (finish - peak) * (2 * t - 1)
        return lo + (hi - lo) * (percent / 100.0)
    }

    /** На все промежутки одна шкала, даже если свободные треки лежат по разные стороны закрепления. */
    internal fun targets(input: List<SetInput>, count: Int): ((Int) -> Double)? {
        val values = input.mapNotNull { row ->
            if (row.loudness == null || row.bpm == null) null else BlendParty.trackEnergy(row.loudness, row.bpm)
        }
        val lo = values.minOrNull() ?: return null
        val hi = values.max()
        return { index -> target(index, count, lo, hi) }
    }

    companion object {
        fun preset(curve: SetCurve) = when (curve) {
            SetCurve.FLAT -> SetEnergy(50, 50, 50)
            SetCurve.RISE -> SetEnergy(0, 50, 100)
            SetCurve.FALL -> SetEnergy(100, 50, 0)
            SetCurve.WAVE -> SetEnergy(0, 100, 0)
        }
    }
}
