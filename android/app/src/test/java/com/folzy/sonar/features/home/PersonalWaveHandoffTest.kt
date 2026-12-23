package com.folzy.sonar.features.home

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.PersonalWaveAction
import com.folzy.sonar.playback.wave.WaveState
import com.folzy.sonar.playback.wave.personalWaveAction
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalWaveHandoffTest {
    @Test
    fun `playing old queue is not the personal wave while its replacement is preparing`() {
        // WaveDriver.publish keeps active from the outgoing session but publishes the NEW pending seed.
        // Old track-seeded wave still plays, new personal station (null seed) hasn't replaced it yet.
        val pending = WaveState(active = true, seed = null, loading = true)
        assertFalse(HomeLogic.myWavePlaying(pending, isPlaying = true))
        assertFalse(HomeLogic.myWavePlaying(pending, isPlaying = false))

        val committed = pending.copy(loading = false)
        assertTrue(HomeLogic.myWavePlaying(committed, isPlaying = true))
        assertFalse(HomeLogic.myWavePlaying(committed, isPlaying = false))
    }

    @Test
    fun `second tap while preparing personal station is neither a restart nor a toggle`() {
        for (oldActive in listOf(false, true)) for (oldPlaying in listOf(false, true)) {
            val state = WaveState(active = oldActive, loading = true)
            assertEquals(PersonalWaveAction.WaitForStart, state.personalWaveAction(true, oldPlaying))
            assertEquals(PersonalWaveAction.WaitForStart, state.personalWaveAction(false, oldPlaying))
        }
    }

    @Test
    fun `only committed personal queue with current audio can be toggled`() {
        val own = WaveState(active = true)
        assertEquals(PersonalWaveAction.Start, own.personalWaveAction(false, true))
        assertEquals(PersonalWaveAction.Start, WaveState().personalWaveAction(true, true))
        assertEquals(PersonalWaveAction.Pause, own.personalWaveAction(true, true))
        assertEquals(PersonalWaveAction.Resume, own.personalWaveAction(true, false))
        val seeded = own.copy(seed = Track("sc:123", "Old", "Band"))
        assertEquals(PersonalWaveAction.Start, seeded.personalWaveAction(true, true))
        assertEquals(PersonalWaveAction.Start, seeded.copy(loading = true).personalWaveAction(true, true))
    }
}
