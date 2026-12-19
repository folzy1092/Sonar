package com.folzy.sonar.playback

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// Скорость и тон без Android — порт `TrackSound` (`ios/Sonar/Core/Library/TrackSound.swift`) и `setRate` / `setPitch`
// из `PlaybackEngine.swift`. **Связь тона со скоростью — менять во всех местах: ПК (`windows/src/player/tempo.svelte.ts`),
// iOS, Android.**

object SoundMath {
    const val RATE_MIN = 0.5
    const val RATE_MAX = 2.0
    const val PITCH_MAX = 12.0

    /** The selected track can change before the old ExoPlayer media item is replaced. Never label B with A's speed. */
    fun activeDeckRate(trackRef: String?, mediaRef: String?, loading: Boolean, speed: Float): Double? =
        if (!loading && trackRef != null && trackRef == mediaRef && speed.isFinite() && speed > 0) speed.toDouble() else null

    /** Скорость 0.5…2, шаг 0.01. */
    fun clampRate(value: Double): Double = roundTo(min(RATE_MAX, max(RATE_MIN, value)), 100.0)

    /** Тон ±12 полутонов, шаг 0.1. */
    fun clampPitch(semitones: Double): Double = roundTo(min(PITCH_MAX, max(-PITCH_MAX, semitones)), 10.0)

    /** Тон, который звучит при связи со скоростью (×2 — октава вверх): `12·log2(rate)`, шаг 0.1. */
    fun linkedSemitones(rate: Double): Double = roundTo(12 * ln(rate) / ln(2.0), 10.0)

    /** Множитель частоты для сдвига на [semitones]: 12 — ×2. */
    fun pitchRatio(semitones: Double): Double = 2.0.pow(semitones / 12)

    /**
     * Новая скорость, когда тон двигают при связи: скорость идёт за тоном (как у пластинки, −2 пт ≈ ×0.89). Шаг тона
     * 0.1 пт мельче шага скорости 0.01 — если скорость не сдвинулась, сдвигаем хотя бы на 0.01 в ту же сторону.
     */
    fun rateForLinkedPitch(semitones: Double, currentRate: Double): Double {
        val target = pitchRatio(semitones)
        if (clampRate(target) == currentRate && semitones != linkedSemitones(currentRate)) {
            return clampRate(currentRate + if (semitones > linkedSemitones(currentRate)) 0.01 else -0.01)
        }
        return clampRate(target)
    }

    /**
     * Что отдать Sonic в Media3 (`PlaybackParameters(speed, pitch)`): скорость — темп, `pitch` — множитель частоты
     * отдельно от темпа. Связано — тон идёт за скоростью (varispeed iPhone), иначе тон свой.
     */
    fun playbackParams(rate: Double, pitchSemitones: Double, linked: Boolean): Pair<Float, Float> =
        rate.toFloat() to (if (linked) rate else pitchRatio(pitchSemitones)).toFloat()

    /** Как `.rounded()` в Swift: половина — от нуля (у Kotlin `round` — к чётному). */
    fun roundHalfAway(x: Double): Double = if (x < 0) -floor(-x + 0.5) else floor(x + 0.5)

    private fun roundTo(value: Double, scale: Double): Double = roundHalfAway(value * scale) / scale
}
