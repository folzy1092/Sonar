package com.folzy.sonar.app.root

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.RepeatMode
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiniSwipeLogicTest {
    private val a = Track(ref = "sc:a", title = "A", artist = "artist")
    private val b = Track(ref = "sc:b", title = "B", artist = "artist")
    private val playing = PlaybackState(
        current = a, queue = listOf(a, b, a), pos = 0, isPlaying = true,
        queueLayoutEpoch = 5, timelineEpoch = 8, positionMs = 30_000, durationMs = 120_000,
    )
    private val mini = miniPlayerState(playing, setOf(b.ref))!!

    @Test fun dragMovesCardBeforeReleaseAndResistsAtEnds() {
        assertEquals(-48f, miniSwipeOffset(-48f, 308f, true))
        assertEquals(125f, miniSwipeOffset(125f, 308f, true))
        assertEquals(-308f, miniSwipeOffset(-900f, 308f, true))
        assertTrue(miniSwipeOffset(120f, 308f, false) in 0f..46.2f)
        assertEquals(0f, miniSwipeOffset(0f, 308f, false))
    }

    @Test fun releaseThresholdAndVerticalIntentStayUnchanged() {
        assertFalse(miniSwipeAccepted(69f, 0f, 70f))
        assertTrue(miniSwipeAccepted(-70f, 10f, 70f))
        assertTrue(miniSwipeAccepted(70f, 10f, 70f))
        assertFalse(miniSwipeAccepted(70f, 60f, 70f))
        assertFalse(miniSwipeHorizontal(10f, 100f))
    }

    @Test fun previewIsNextQueueOccurrenceWithoutChangingTransportOrProgress() {
        val next = miniSwipeNeighbor(mini, playing, setOf(b.ref), "next")!!
        assertEquals(b.ref, next.trackRef)
        assertEquals(1, next.queuePosition)
        assertEquals(0f, next.progress())
        assertTrue(next.isLiked)
        assertEquals(0.25f, mini.progress())
        assertNull(miniSwipeNeighbor(mini, playing, emptySet(), "previous"))
        assertNull(miniSwipeNeighbor(mini, playing, emptySet(), "off"))
        assertNull(miniSwipeNeighbor(mini, playing, emptySet(), "like"))
    }

    @Test fun repeatAndDuplicateRefsAreAddressedByPositionNotReference() {
        val end = playing.copy(current = a, pos = 2)
        val current = miniPlayerState(end, emptySet())!!
        assertNull(miniSwipeNeighbor(current, end, emptySet(), "next"))
        assertEquals(1, miniSwipeNeighbor(current, end, emptySet(), "previous")!!.queuePosition)
        val wrapped = miniSwipeNeighbor(current, end.copy(repeat = RepeatMode.All), emptySet(), "next")!!
        assertEquals(0, wrapped.queuePosition)
        assertEquals(a.ref, wrapped.trackRef)
        assertFalse(sameMiniSwipeEntry(current, wrapped))
    }

    @Test fun staleQueueTimelineRoomAndRecapCannotPreviewOrDispatchOldTrack() {
        assertNull(miniSwipeNeighbor(mini, playing.copy(pos = 2), emptySet(), "next"))
        assertNull(miniSwipeNeighbor(mini, playing.copy(queueLayoutEpoch = 6), emptySet(), "next"))
        assertNull(miniSwipeNeighbor(mini, playing.copy(timelineEpoch = 9), emptySet(), "next"))
        assertNull(miniSwipeNeighbor(mini, playing.copy(isRecap = true), emptySet(), "next"))
        assertNull(miniSwipeNeighbor(mini, playing.copy(context = "room:1"), emptySet(), "next"))
        assertFalse(sameMiniSwipeAnchor(mini, mini.copy(timelineEpoch = 9)))
        assertTrue(sameMiniSwipeAnchor(mini, mini.copy(isPlaying = false)))
    }
}
