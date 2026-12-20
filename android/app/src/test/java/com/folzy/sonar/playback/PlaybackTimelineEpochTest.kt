package com.folzy.sonar.playback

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
    fun replacementPlaybackServiceDoesNotReuseTimelineFromDestroyedService() {
        val old = PlaybackTimelineEpoch().current
        val replacement = PlaybackTimelineEpoch()
        assertTrue(replacement.current > old)
        assertFalse(replacement.accepts(old))
    }
}
