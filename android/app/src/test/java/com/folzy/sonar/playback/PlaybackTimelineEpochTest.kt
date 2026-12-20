package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class PlaybackTimelineEpochTest {
    @Test
    fun replayingTheSameCatalogTrackInvalidatesPreviousTimelineCommit() {
        val epoch = PlaybackTimelineEpoch()
        val draggedOn = epoch.current
        assertTrue(epoch.accepts(draggedOn))

        // Reload, repeat-one, or promotion starts another instance even with the same ref and duration.
        epoch.replace()
        assertTrue(epoch.current > draggedOn)
        assertFalse(epoch.accepts(draggedOn))
        assertTrue(epoch.accepts(epoch.current))
    }

    @Test
    fun coverToggleUsesLiveIdentityWhenTheMainLooperRunsIt() {
        val epoch = PlaybackTimelineEpoch()
        var ref: String? = "sc:original"
        var toggles = 0
        val tappedEpoch = epoch.current
        val command = { epoch.runIfCurrent(tappedEpoch, "sc:original", ref) { toggles++ } }

        command()
        assertEquals(1, toggles, "same active track uses the ordinary play/pause action")
        ref = "sc:next"
        command()
        ref = null
        command()
        assertEquals(1, toggles, "track advanced or was cleared between release and command execution")
        ref = "sc:original"
        epoch.replace()
        command()
        assertEquals(1, toggles, "same catalog track now belongs to a different playback instance")
        PlaybackTimelineEpoch().runIfCurrent(tappedEpoch, "sc:original", ref) { toggles++ }
        assertEquals(1, toggles, "replacement playback service cannot receive an old tap")
    }

    @Test
    fun replacementPlaybackServiceDoesNotReuseTimelineFromDestroyedService() {
        val old = PlaybackTimelineEpoch().current
        val replacement = PlaybackTimelineEpoch()
        assertTrue(replacement.current > old)
        assertFalse(replacement.accepts(old))
    }
}
