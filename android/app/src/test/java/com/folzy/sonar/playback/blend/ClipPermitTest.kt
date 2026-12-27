package com.folzy.sonar.playback.blend

import com.folzy.sonar.playback.PlaybackState
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClipPermitTest {
    private val start = PlaybackState(timelineEpoch = 7, queueLayoutEpoch = 2, context = "list",
        accountGeneration = 5, positionMs = 21000, pos = 1)

    @Test fun roomPauseAndLeaderSkipCannotResumeSavedPair() {
        val room = start.copy(context = "room:test")
        val previous = ClipPermit(start, 5)
        assertTrue(previous.allows(start, 5, false))
        assertFalse(previous.allows(room, 5, false))
        assertFalse(ClipPermit(room, 5).allows(room, 5, false))
        val skip = room.copy(timelineEpoch = 8)
        assertFalse(ClipPermit(room, 5).allows(skip, 5, false))
        assertFalse(previous.allows(start.copy(timelineEpoch = 9), 5, false))
    }

    @Test fun ownerSeekReorderDuplicateAndRemoteRevokePendingAudio() {
        val permit = ClipPermit(start, 5)
        for (other in listOf(start.copy(isPlaying = true), start.copy(isLoading = true),
            start.copy(pos = 2), start.copy(queueLayoutEpoch = 3), start.copy(positionMs = 100),
            start.copy(accountGeneration = 6))) assertFalse(permit.allows(other, 5, false))
        assertFalse(permit.allows(start, 6, false))
        assertFalse(permit.allows(start, 5, true))
    }
}
