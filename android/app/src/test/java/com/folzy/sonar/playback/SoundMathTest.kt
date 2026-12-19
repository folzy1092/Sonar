package com.folzy.sonar.playback

import kotlin.test.assertEquals
import org.junit.Test

// Те же числа, что у `TrackSound` на iPhone: связь тона со скоростью.
class SoundMathTest {
    @Test
    fun activeDeckNotRetiredOrUnresolvedTrackIsSourceForLyricsAndUi() {
        for (rate in listOf(1.05f, 0.97f, 0.93f, 1.2f, 1f)) {
            assertEquals(rate.toDouble(), SoundMath.activeDeckRate("B", "B", false, rate))
        }
        assertEquals(null, SoundMath.activeDeckRate("B", "A", false, 1.05f))
        assertEquals(null, SoundMath.activeDeckRate("B", "B", true, 1.05f))
        assertEquals(null, SoundMath.activeDeckRate(null, null, false, 1.05f))
        assertEquals(null, SoundMath.activeDeckRate("B", "B", false, Float.NaN))
    }

    @Test
    fun pitchRatioIsOctaveForTwelveSemitones() {
        assertEquals(2.0, SoundMath.pitchRatio(12.0), 1e-12)
        assertEquals(0.5, SoundMath.pitchRatio(-12.0), 1e-12)
        assertEquals(1.0, SoundMath.pitchRatio(0.0), 1e-12)
        assertEquals(1.4983070768766815, SoundMath.pitchRatio(7.0), 1e-12)
    }

    @Test
    fun linkedSemitonesFollowRate() {
        assertEquals(0.0, SoundMath.linkedSemitones(1.0))
        assertEquals(12.0, SoundMath.linkedSemitones(2.0))
        assertEquals(-12.0, SoundMath.linkedSemitones(0.5))
        assertEquals(3.9, SoundMath.linkedSemitones(1.25))
    }

    @Test
    fun clampRateKeepsRangeAndStep() {
        assertEquals(0.5, SoundMath.clampRate(0.1))
        assertEquals(2.0, SoundMath.clampRate(9.0))
        assertEquals(1.23, SoundMath.clampRate(1.2349))
    }

    @Test
    fun clampPitchKeepsRangeAndStep() {
        assertEquals(12.0, SoundMath.clampPitch(30.0))
        assertEquals(-12.0, SoundMath.clampPitch(-30.0))
        assertEquals(1.3, SoundMath.clampPitch(1.26))
        // половина — от нуля, как `.rounded()` в Swift
        assertEquals(-0.3, SoundMath.clampPitch(-0.25))
    }

    @Test
    fun linkedPitchMovesRateLikeRecord() {
        // −2 пт ≈ ×0.89
        assertEquals(0.89, SoundMath.rateForLinkedPitch(-2.0, 1.0))
        assertEquals(2.0, SoundMath.rateForLinkedPitch(12.0, 1.0))
    }

    @Test
    fun linkedPitchStepSmallerThanRateStepStillMovesRate() {
        // +0.1 пт — ×1.0058, это 1.01 после округления; скорость 1.0 → хотя бы на шаг вверх
        assertEquals(1.01, SoundMath.rateForLinkedPitch(0.1, 1.0))
        assertEquals(0.99, SoundMath.rateForLinkedPitch(-0.1, 1.0))
        // тон не менялся — скорость тоже
        assertEquals(1.0, SoundMath.rateForLinkedPitch(0.0, 1.0))
    }

    @Test
    fun playbackParamsLinkedPitchEqualsRate() {
        assertEquals(1.5f to 1.5f, SoundMath.playbackParams(1.5, 7.0, linked = true))
    }

    @Test
    fun playbackParamsUnlinkedKeepsOwnPitch() {
        val (speed, pitch) = SoundMath.playbackParams(0.75, 12.0, linked = false)
        assertEquals(0.75f, speed)
        assertEquals(2.0f, pitch)
    }
}
