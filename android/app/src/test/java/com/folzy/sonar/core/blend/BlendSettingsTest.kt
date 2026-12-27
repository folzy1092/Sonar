package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Настройки сведения — порт `ios/SonarTests/BlendSettingsTests.swift` ↔ `settings.test.ts`; менять во всех местах.

class BlendSettingsTest {
    private fun keys(
        type: Any? = "auto",
        length: Any? = 10,
        cut: Any? = 16,
        tempo: Any? = 8,
        key: Any? = true,
    ): BlendKeys = BlendKeys(type, length, cut, tempo, key)

    @Test
    fun manualTimingDoesNotChangeTrimLimit() {
        val input = keys(cut = 7).copy(timing = "startBefore", startBefore = 99)
        val actual = BlendPrefs.blendSettings(input)
        assertEquals(BlendTiming.StartBefore(45.0), actual.timing)
        assertEquals(7.0, actual.cutSec)
        assertEquals(BlendTiming.CutLimit, BlendPrefs.blendSettings(input.copy(timing = "cutLimit")).timing)
    }

    @Test
    fun queueSetAndPartyShareHeldTempoAndManualTimingWithoutChangingSound() {
        val settings = BlendSettings.defaults.copy(timing = BlendTiming.StartBefore(17.0), cutSec = 4.0)
        val opts = settings.playbackOptions(0.935, 1.083, linkedA = false, linkedB = true)
        assertTrue(opts.heldTempo)
        assertEquals(settings.timing, opts.timing)
        assertEquals(4.0, opts.cutSec)
        assertEquals(0.935, opts.rateA)
        assertEquals(1.083, opts.rateB)
        assertFalse(opts.linkedA)
        assertTrue(opts.linkedB)
        assertFalse(opts == settings.copy(timing = BlendTiming.CutLimit).playbackOptions(0.935, 1.083, false, true))
    }

    @Test
    fun defaultsMatchSpec() {
        val s = BlendPrefs.blendSettings(keys())
        assertEquals(BlendSettings(BlendType.AUTO, lengthSec = 10.0, cutSec = 16.0, tempoTolPct = 8.0, keyShift = true), s)
        assertEquals(BlendSettings.defaults, s)
    }

    @Test
    fun brokenAndOldValuesDoNotBreakPlanner() {
        val s = BlendPrefs.blendSettings(keys(type = "wobble", length = 12, cut = 99, tempo = -3, key = "да"))
        assertEquals(BlendSettings(BlendType.AUTO, lengthSec = 10.0, cutSec = 45.0, tempoTolPct = 0.0, keyShift = true), s)
    }

    @Test
    fun lengthIsNearestOfThree() {
        assertEquals(6.0, BlendPrefs.blendSettings(keys(length = 7)).lengthSec, 0.0)
        assertEquals(16.0, BlendPrefs.blendSettings(keys(length = 20)).lengthSec, 0.0)
        assertEquals(10.0, BlendPrefs.blendSettings(keys(length = Double.NaN)).lengthSec, 0.0)
    }

    @Test
    fun keyShiftOffOnlyByExplicitFalse() {
        assertFalse(BlendPrefs.blendSettings(keys(key = false)).keyShift)
        assertTrue(BlendPrefs.blendSettings(keys(key = null)).keyShift)
    }

    @Test
    fun boolIsNotANumber() {
        // на ПК `typeof true !== 'number'` — логическое значение не превращается в 1
        assertEquals(16.0, BlendPrefs.blendSettings(keys(cut = true)).cutSec, 0.0)
        assertEquals(8.0, BlendPrefs.blendSettings(keys(tempo = "12")).tempoTolPct, 0.0)
    }

    @Test
    fun modeReadFromBlendAndCrossfade() {
        assertEquals(TransitionMode.NORMAL, BlendPrefs.transitionMode(false, 0.0))
        assertEquals(TransitionMode.CROSSFADE, BlendPrefs.transitionMode(false, 6.0))
        assertEquals(TransitionMode.BLEND, BlendPrefs.transitionMode(true, 0.0))
        assertEquals(TransitionMode.BLEND, BlendPrefs.transitionMode(true, 4.0))
    }

    @Test
    fun blendKeepsSafetyCrossfade() {
        val a = BlendPrefs.applyMode(TransitionMode.BLEND, 4.0)
        assertTrue(a.blend)
        assertEquals(4.0, a.crossfade, 0.0)
        val b = BlendPrefs.applyMode(TransitionMode.BLEND, 0.0)
        assertTrue(b.blend)
        assertEquals(0.0, b.crossfade, 0.0)
    }

    @Test
    fun crossfadeWithoutLengthTakesSixSeconds() {
        val a = BlendPrefs.applyMode(TransitionMode.CROSSFADE, 0.0)
        assertFalse(a.blend)
        assertEquals(6.0, a.crossfade, 0.0)
        val b = BlendPrefs.applyMode(TransitionMode.CROSSFADE, 9.0)
        assertFalse(b.blend)
        assertEquals(9.0, b.crossfade, 0.0)
    }

    @Test
    fun normalTurnsBothOff() {
        val r = BlendPrefs.applyMode(TransitionMode.NORMAL, 9.0)
        assertFalse(r.blend)
        assertEquals(0.0, r.crossfade, 0.0)
    }

    @Test
    fun modeRoundTrips() {
        for (mode in TransitionMode.entries) {
            val r = BlendPrefs.applyMode(mode, 0.0)
            assertEquals(mode, BlendPrefs.transitionMode(r.blend, r.crossfade))
        }
    }
}
