package com.folzy.sonar.core.blend

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Настройки сведения — порт `ios/SonarTests/BlendSettingsTests.swift` ↔ `settings.test.ts`; менять во всех местах.

class BlendSettingsTest {
    @Test
    fun onlyTransitionCharacterChangesAutomaticSettings() {
        assertEquals(BlendSettings.defaults, BlendPrefs.blendSettings(null))
        assertEquals(BlendSettings.defaults, BlendPrefs.blendSettings("unknown"))
        assertEquals(BlendSettings.defaults.copy(type = BlendType.FILTER), BlendPrefs.blendSettings("filter"))
    }

    @Test
    fun playbackOptionsKeepHeldTempoAndTrackSound() {
        val options = BlendPrefs.blendSettings("filter").playbackOptions(1.02, 0.96, true, false)
        assertTrue(options.heldTempo)
        assertEquals(1.02, options.rateA)
        assertEquals(0.96, options.rateB)
        assertTrue(options.linkedA)
        assertFalse(options.linkedB)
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
