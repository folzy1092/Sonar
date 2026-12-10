package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class SleepTimerTest {
    private val now = 1_000_000L

    private fun minutes(n: Int) = SleepTimer.start(SleepOption.Minutes(n), now)

    @Test
    fun minutesDeadlineIsNowPlusMinutes() {
        val timer = minutes(15)
        assertEquals(SleepTimer.Mode.Deadline(now + 15 * 60_000L), timer.mode)
        assertEquals(900.0, timer.remainingSeconds(now)!!, 1e-9)
        assertEquals(840.0, timer.remainingSeconds(now + 60_000L)!!, 1e-9)
    }

    @Test
    fun dueOnlyWhenDeadlinePassed() {
        val timer = minutes(5)
        assertFalse(timer.isDue(now + 299_999L))
        assertTrue(timer.isDue(now + 300_000L))
        assertEquals(0.0, timer.remainingSeconds(now + 999_999L)!!, 1e-9)
    }

    @Test
    fun endOfTrackHasNoClock() {
        val timer = SleepTimer.start(SleepOption.EndOfTrack, now)
        assertTrue(timer.isEndOfTrack)
        assertNull(timer.remainingSeconds(now))
        assertFalse(timer.isDue(now + 10_000_000L))
        assertFalse(minutes(5).isEndOfTrack)
    }

    @Test
    fun volumeIsFullUntilLastThirtySeconds() {
        val timer = minutes(5)
        assertEquals(1.0, timer.factor(now, 0.0, 0.0), 1e-9)
        assertEquals(1.0, timer.factor(now + 270_000L, 0.0, 0.0), 1e-9)
    }

    @Test
    fun volumeFadesQuadraticallyToZero() {
        val timer = minutes(5)
        // за 15 с до конца — половина отрезка, квадрат = 0.25
        assertEquals(0.25, timer.factor(now + 285_000L, 0.0, 0.0), 1e-9)
        assertEquals(0.0, timer.factor(now + 300_000L, 0.0, 0.0), 1e-9)
        assertEquals(0.0, timer.factor(now + 400_000L, 0.0, 0.0), 1e-9)
    }

    @Test
    fun endOfTrackFadesOverLastTwelveSeconds() {
        val timer = SleepTimer.start(SleepOption.EndOfTrack, now)
        assertEquals(1.0, timer.factor(now, 100.0, 200.0), 1e-9)
        assertEquals(0.25, timer.factor(now, 194.0, 200.0), 1e-9)
        assertEquals(0.0, timer.factor(now, 200.0, 200.0), 1e-9)
    }

    @Test
    fun endOfTrackFadeIsThirdOfShortTrack() {
        val timer = SleepTimer.start(SleepOption.EndOfTrack, now)
        // трек 9 с: затухание 3 с; за 1.5 с до конца — половина
        assertEquals(1.0, timer.factor(now, 5.0, 9.0), 1e-9)
        assertEquals(0.25, timer.factor(now, 7.5, 9.0), 1e-9)
    }

    @Test
    fun endOfTrackWithUnknownDurationKeepsVolume() {
        val timer = SleepTimer.start(SleepOption.EndOfTrack, now)
        assertEquals(1.0, timer.factor(now, 50.0, 0.0), 1e-9)
        assertFalse(timer.isFading(now, 50.0, 0.0))
    }

    @Test
    fun fadingStartsASecondEarlier() {
        val timer = minutes(5)
        assertFalse(timer.isFading(now, 0.0, 0.0))
        assertTrue(timer.isFading(now + 269_500L, 0.0, 0.0))
        val track = SleepTimer.start(SleepOption.EndOfTrack, now)
        assertFalse(track.isFading(now, 100.0, 200.0))
        assertTrue(track.isFading(now, 188.0, 200.0))
    }

    @Test
    fun clampKeepsSliderRange() {
        assertEquals(SleepPick.MIN, SleepPick.clamp(0.0))
        assertEquals(SleepPick.MAX, SleepPick.clamp(999.0))
        assertEquals(47, SleepPick.clamp(46.6))
        assertEquals(SleepPick.FALLBACK, SleepPick.clamp(Double.NaN))
        assertEquals(SleepPick.FALLBACK, SleepPick.clamp(Double.POSITIVE_INFINITY))
    }

    @Test
    fun presetOnlyWhenSliderStandsOnIt() {
        assertEquals(45, SleepPick.preset(45))
        assertNull(SleepPick.preset(46))
        assertEquals(listOf(15, 30, 45, 60, 90), SleepPick.PRESETS)
    }

    @Test
    fun stopAtClampsMinutes() {
        assertEquals(now + 30 * 60_000L, SleepPick.stopAtMs(now, 30))
        assertEquals(now + 180 * 60_000L, SleepPick.stopAtMs(now, 500))
        assertEquals(now + 5 * 60_000L, SleepPick.stopAtMs(now, 1))
    }

    @Test
    fun changeRoundsLeftTimeUpToMinute() {
        assertEquals(10, SleepPick.minutesFromLeft(541.0))
        assertEquals(9, SleepPick.minutesFromLeft(540.0))
        assertEquals(SleepPick.MIN, SleepPick.minutesFromLeft(10.0))
        assertEquals(SleepPick.MAX, SleepPick.minutesFromLeft(100_000.0))
        assertEquals(SleepPick.MIN, SleepPick.minutesFromLeft(-5.0))
    }

    @Test
    fun labelShowsMinutesAndHours() {
        assertEquals("12:05", SleepTimer.label(725.0))
        assertEquals("0:01", SleepTimer.label(0.2))
        assertEquals("0:00", SleepTimer.label(-3.0))
        assertEquals("1:00:00", SleepTimer.label(3600.0))
        assertEquals("1:01:01", SleepTimer.label(3661.0))
    }
}
