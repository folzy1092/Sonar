package com.folzy.sonar.features.player

import com.folzy.sonar.playback.SoundState
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class SoundSheetLogicTest {
    @Test
    fun rateLabelDropsOnlyOneTrailingZero() {
        assertEquals("1.0×", SoundSheetLogic.rateLabel(1.0))
        assertEquals("1.25×", SoundSheetLogic.rateLabel(1.25))
        assertEquals("1.5×", SoundSheetLogic.rateLabel(1.5))
        assertEquals("0.75×", SoundSheetLogic.rateLabel(0.75))
        assertEquals("2.0×", SoundSheetLogic.rateLabel(2.0))
        assertEquals("0.5×", SoundSheetLogic.rateLabel(0.5))
    }

    @Test
    fun presetLabelIsCompact() {
        assertEquals(listOf("0.75×", "1×", "1.25×", "1.5×", "2×"), SoundSheetLogic.PRESETS.map(SoundSheetLogic::presetLabel))
    }

    @Test
    fun pitchLabelHasSignAndOneDecimal() {
        assertEquals("0 st", SoundSheetLogic.pitchLabel(0.0))
        assertEquals("+1.5 st", SoundSheetLogic.pitchLabel(1.5))
        assertEquals("−1.5 st", SoundSheetLogic.pitchLabel(-1.5))
        assertEquals("+12.0 st", SoundSheetLogic.pitchLabel(12.0))
        assertEquals("0 st", SoundSheetLogic.pitchLabel(0.04))
        assertEquals("−0.1 st", SoundSheetLogic.pitchLabel(-0.05))
    }

    @Test
    fun presetHighlightedOnlyWhenRateEqualsIt() {
        assertEquals(1.0, SoundSheetLogic.selectedPreset(1.0))
        assertEquals(1.25, SoundSheetLogic.selectedPreset(1.25))
        assertEquals(2.0, SoundSheetLogic.selectedPreset(2.0))
        assertNull(SoundSheetLogic.selectedPreset(1.1))
        assertNull(SoundSheetLogic.selectedPreset(0.5))
    }

    @Test
    fun draggedRateWinsOverRealOne() {
        val sound = SoundState(rate = 1.0)
        assertEquals(1.0, SoundSheetLogic.shownRate(sound, null))
        assertEquals(1.4, SoundSheetLogic.shownRate(sound, 1.4))
        // после сведения дек ещё на коэффициенте перехода: подпись — то, что звучит; под пальцем всё равно палец
        assertEquals(1.05, SoundSheetLogic.shownRate(sound, null, 1.05))
        assertEquals(1.4, SoundSheetLogic.shownRate(sound, 1.4, 1.05))
    }

    @Test
    fun toneFollowsDraggedRateOnlyWhenLinked() {
        val free = SoundState(rate = 1.0, pitch = 2.0)
        assertEquals(2.0, SoundSheetLogic.shownSemitones(free, 1.5))
        val linked = SoundState(rate = 1.0, pitch = 2.0, pitchLinked = true)
        assertEquals(0.0, SoundSheetLogic.shownSemitones(linked, null))
        assertEquals(12.0, SoundSheetLogic.shownSemitones(linked, 2.0))
    }

    @Test
    fun pitchButtonsStepHalfToneAndClamp() {
        val sound = SoundState(pitch = 1.0)
        assertEquals(1.5, SoundSheetLogic.steppedPitch(sound, 1))
        assertEquals(0.5, SoundSheetLogic.steppedPitch(sound, -1))
        assertEquals(12.0, SoundSheetLogic.steppedPitch(SoundState(pitch = 12.0), 1))
        assertEquals(-12.0, SoundSheetLogic.steppedPitch(SoundState(pitch = -12.0), -1))
    }

    @Test
    fun linkedPitchButtonStartsFromSoundingTone() {
        val linked = SoundState(rate = 2.0, pitchLinked = true)
        assertEquals(12.0, linked.semitones)
        assertEquals(12.0, SoundSheetLogic.steppedPitch(linked, 1))
        assertEquals(11.5, SoundSheetLogic.steppedPitch(linked, -1))
    }
}
