package com.folzy.sonar.playback

import com.folzy.sonar.core.blend.BlendAnalysis
import kotlin.math.abs
import kotlin.math.log2

/** Same normalised bar features and distance as fixed-tempo-wave.ts and TempoSound.swift. */
internal data class TempoSound(
    val attack: Double, val bass: Double, val body: Double, val power: Double,
    val change: Double, val bpm: Double?,
) {
    private fun distance(b: TempoSound) =
        0.35 * abs(attack - b.attack) + 0.25 * abs(bass - b.bass) + 0.15 * abs(body - b.body) +
            0.1 * abs(power - b.power) + 0.15 * abs(change - b.change)

    fun rank(candidate: TempoSound, current: TempoSound = this): Double? {
        fun gap(a: TempoSound) = if (a.bpm != null && candidate.bpm != null) abs(log2(a.bpm / candidate.bpm)) else 0.12
        val sound = distance(candidate)
        if (sound > 0.22 || gap(this) > 0.45 || gap(current) > 0.35) return null
        return sound + 0.2 * current.distance(candidate) + 0.2 * gap(this) + 0.3 * gap(current)
    }

    companion object {
        fun of(a: BlendAnalysis): TempoSound? {
            val b = a.bars
            val n = minOf(b.onsets.size, b.low.size, b.mid.size, b.energy.size)
            if (n == 0) return null
            val attack = b.onsets.take(n).average()
            val bass = b.low.take(n).average()
            val body = b.mid.take(n).average()
            val power = b.energy.take(n).average()
            val change = (1 until n).sumOf { abs(b.onsets[it] - b.onsets[it - 1]) } / maxOf(1, n - 1)
            if (power <= 0 || listOf(attack, bass, body, power, change).any { it !in 0.0..1.0 }) return null
            val bpm = a.bpm.takeIf { a.gridStable && it.isFinite() && it > 0 && a.bpmConf in 0.6..1.0 }
            return TempoSound(attack, bass, body, power, change, bpm)
        }
    }
}
