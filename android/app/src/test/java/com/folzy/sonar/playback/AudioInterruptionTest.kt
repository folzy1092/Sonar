package com.folzy.sonar.playback

import com.folzy.sonar.core.share.SettingsFileV2
import kotlin.test.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AudioInterruptionTest {
    @Test fun smoothOnlyStartsOnPlaybackAndMultipliesTheCurrentSleepGain() = runTest {
        var gain = 1f
        val focus = AudioInterruption(this, { testScheduler.currentTime }) { gain = it }
        focus.baseGain = .5f
        assertFalse(focus.suppressed(InterruptionMode.Smooth, true))
        advanceTimeBy(10_000)
        assertEquals(.1f, gain)
        focus.playing()
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(.3f, gain, .001f)
        focus.playing()
        focus.baseGain = .25f
        assertEquals(.15f, gain, .001f)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(.25f, gain)
    }

    @Test fun newLossCancelsOldRampAndUserPauseCancelsPendingReturn() = runTest {
        var gain = 1f
        val focus = AudioInterruption(this, { testScheduler.currentTime }) { gain = it }
        focus.suppressed(InterruptionMode.Smooth, true)
        focus.playing()
        advanceTimeBy(400)
        assertTrue(gain > .2f)
        focus.suppressed(InterruptionMode.Smooth, true)
        advanceTimeBy(3000)
        assertEquals(.2f, gain)
        focus.reset()
        focus.playing()
        advanceTimeBy(400)
        assertEquals(1f, gain)
        focus.suppressed(InterruptionMode.Smooth, true)
        focus.playing()
        advanceTimeBy(400)
        focus.reset()
        advanceTimeBy(3000)
        assertEquals(1f, gain)
    }

    @Test fun onlyActivePauseRequestsPauseAndImmediateDoesNotTouchVolume() = runTest {
        val focus = AudioInterruption(this, { testScheduler.currentTime }) { error("unexpected gain") }
        for (mode in InterruptionMode.entries) assertFalse(focus.suppressed(mode, false))
        assertTrue(focus.suppressed(InterruptionMode.Pause, true))
        assertFalse(focus.suppressed(InterruptionMode.Immediate, true))
        focus.playing()
        assertEquals(InterruptionMode.Smooth, InterruptionMode.read("future"))
    }

    @Test fun disablingNormalPreloadNeverDropsASuccessorAlreadyPlaying() {
        assertTrue(GaplessPlayback.preload(true, false))
        assertFalse(GaplessPlayback.preload(false, false))
        assertFalse(GaplessPlayback.preload(true, true))
        assertFalse(GaplessPlayback.preload(false, true))
        assertTrue(GaplessPlayback.canDrop(0, 2))
        assertFalse(GaplessPlayback.canDrop(1, 2))
        assertFalse(GaplessPlayback.canDrop(0, 1))
    }

    @Test fun androidProfileDefaultsRoundTripAndUnknownChoicesAreRejected() {
        assertEquals(true, SettingsFileV2.defaults[GaplessPlayback.KEY])
        assertEquals("duck", SettingsFileV2.defaults[InterruptionMode.KEY])
        for (mode in InterruptionMode.entries) {
            val fields = mapOf(InterruptionMode.KEY to mode.raw, GaplessPlayback.KEY to false)
            assertEquals(fields, SettingsFileV2.decode(SettingsFileV2.encode(fields)))
        }
        assertNull(SettingsFileV2.decode("""["sonarprefs",2,"android",[["audio.on_interruption","future"]]]"""))
    }
}
