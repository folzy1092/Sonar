package com.folzy.sonar.core.blend

import kotlin.math.abs
import kotlin.math.log2

class BlendFixedTempoTarget private constructor(val bpm: Double, val seedRef: String, val seedRate: Double) {
    fun rate(analysis: BlendAnalysis): Double? {
        if (!reliable(analysis)) return null
        if (analysis.ref == seedRef) return seedRate
        // Keep the initial grid, not the half/double ratio chosen for one pairwise transition.
        val rate = bpm / analysis.bpm
        return rate.takeIf { abs(it - 1) <= 0.06 + 1e-9 }
    }

    companion object {
        private fun reliable(a: BlendAnalysis): Boolean =
            a.gridStable && a.bpm.isFinite() && a.bpm > 0 && a.bpmConf in 0.6..1.0

        fun of(seed: BlendAnalysis, effectiveRate: Double): BlendFixedTempoTarget? {
            val bpm = seed.bpm * effectiveRate
            if (!reliable(seed) || effectiveRate !in 0.5..2.0 || !bpm.isFinite()) return null
            return BlendFixedTempoTarget(bpm, seed.ref, effectiveRate)
        }

        fun userPitch(linked: Boolean, ownRate: Double, pitch: Double): Double =
            if (linked) 12 * log2(ownRate) else pitch
    }
}
