package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class PlaybackPlanTest {
    @Test
    fun retriesGoPlainThenFreshThenSafeThenBrokenThenSkip() {
        assertEquals(Attempt.Fresh, Attempt.Plain.afterFailure)
        assertEquals(Attempt.Safe, Attempt.Fresh.afterFailure)
        assertEquals(Attempt.Broken, Attempt.Safe.afterFailure)
        assertNull(Attempt.Broken.afterFailure)
    }

    @Test
    fun attemptsAskForTheRightStream() {
        assertFalse(Attempt.Plain.fresh)
        assertFalse(Attempt.Plain.broken)
        assertTrue(Attempt.Fresh.fresh)
        assertFalse(Attempt.Fresh.broken)
        assertTrue(Attempt.Safe.fresh)
        assertTrue(Attempt.Safe.safe)
        assertFalse(Attempt.Safe.broken)
        assertTrue(Attempt.Broken.fresh)
        assertFalse(Attempt.Broken.safe)
        assertTrue(Attempt.Broken.broken)
        assertFalse(Attempt.Plain.safe)
        assertFalse(Attempt.Fresh.safe)
    }

    @Test
    fun onlySafeAttemptAsksForSafeStream() {
        assertEquals(listOf(Attempt.Safe), Attempt.entries.filter { it.safe })
    }

    @Test
    fun chainEndsAfterFourAttempts() {
        val chain = generateSequence(Attempt.Plain) { it.afterFailure }.toList()
        assertEquals(listOf(Attempt.Plain, Attempt.Fresh, Attempt.Safe, Attempt.Broken), chain)
    }

    @Test
    fun preloadWaitsUntilLessThanLeadLeft() {
        assertFalse(PlaybackPlan.shouldPreload(durationMs = 200_000, positionMs = 0))
        assertFalse(PlaybackPlan.shouldPreload(durationMs = 200_000, positionMs = 170_000))
        assertTrue(PlaybackPlan.shouldPreload(durationMs = 200_000, positionMs = 170_001))
        assertTrue(PlaybackPlan.shouldPreload(durationMs = 200_000, positionMs = 199_000))
    }

    @Test
    fun shortTrackPreloadsRightAway() {
        assertTrue(PlaybackPlan.shouldPreload(durationMs = 20_000, positionMs = 0))
        assertTrue(PlaybackPlan.shouldPreload(durationMs = 29_999, positionMs = 0))
        assertFalse(PlaybackPlan.shouldPreload(durationMs = 30_000, positionMs = 0))
    }

    @Test
    fun preloadNeedsKnownDuration() {
        assertFalse(PlaybackPlan.shouldPreload(durationMs = 0, positionMs = 0))
        assertFalse(PlaybackPlan.shouldPreload(durationMs = Long.MIN_VALUE + 1, positionMs = 5_000))
    }

    @Test
    fun negativePositionCountsAsStart() {
        assertFalse(PlaybackPlan.shouldPreload(durationMs = 200_000, positionMs = -5_000))
    }

    @Test
    fun skipMovesOnAndIgnoresRepeatOne() {
        assertEquals(1, PlaybackPlan.skipAfterFailure(0, 3, RepeatMode.Off, 1))
        assertEquals(1, PlaybackPlan.skipAfterFailure(0, 3, RepeatMode.One, 1))
    }

    @Test
    fun skipAtEndWithoutRepeatStops() {
        assertNull(PlaybackPlan.skipAfterFailure(2, 3, RepeatMode.Off, 1))
    }

    @Test
    fun skipWholeQueueFailedStopsInsteadOfLooping() {
        assertEquals(0, PlaybackPlan.skipAfterFailure(2, 3, RepeatMode.All, 1))
        assertNull(PlaybackPlan.skipAfterFailure(0, 3, RepeatMode.All, 3))
        assertNull(PlaybackPlan.skipAfterFailure(0, 1, RepeatMode.All, 1))
    }

    @Test
    fun preloadTargetsTheTrackThatPlaysNext() {
        assertEquals(1, PlaybackPlan.preloadPos(0, 3, RepeatMode.Off))
        assertNull(PlaybackPlan.preloadPos(2, 3, RepeatMode.Off))
        assertEquals(0, PlaybackPlan.preloadPos(2, 3, RepeatMode.All))
    }

    @Test
    fun preloadSkipsLoopedTrack() {
        assertNull(PlaybackPlan.preloadPos(1, 3, RepeatMode.One))
        assertNull(PlaybackPlan.preloadPos(0, 1, RepeatMode.All))
        assertTrue(PlaybackPlan.loopsCurrent(1, 3, RepeatMode.One))
        assertTrue(PlaybackPlan.loopsCurrent(0, 1, RepeatMode.All))
        assertFalse(PlaybackPlan.loopsCurrent(0, 3, RepeatMode.All))
        assertFalse(PlaybackPlan.loopsCurrent(0, 1, RepeatMode.Off))
    }

    @Test
    fun previousAfterThreeSecondsRestartsTrack() {
        assertEquals(PreviousAction.Restart, PlaybackPlan.previous(3_001, 2, 5, RepeatMode.Off))
    }

    @Test
    fun previousWithinThreeSecondsGoesToPreviousTrack() {
        assertEquals(PreviousAction.GoTo(1), PlaybackPlan.previous(3_000, 2, 5, RepeatMode.Off))
        assertEquals(PreviousAction.GoTo(1), PlaybackPlan.previous(0, 2, 5, RepeatMode.All))
    }

    @Test
    fun previousOnFirstPositionRestartsTrack() {
        assertEquals(PreviousAction.Restart, PlaybackPlan.previous(500, 0, 5, RepeatMode.All))
    }

    @Test
    fun reorderKeepsCurrentTrackWhenShuffleTurnsOn() {
        val (order, pos) = PlaybackPlan.reorder(listOf(0, 1, 2, 3, 4), 2, 5, shuffle = true) { 0.5 }
        assertEquals(0, pos)
        assertEquals(2, order[pos])
        assertEquals(listOf(0, 1, 2, 3, 4), order.sorted())
    }

    @Test
    fun reorderRestoresPlainOrderAndFindsCurrentTrack() {
        val (order, pos) = PlaybackPlan.reorder(listOf(3, 1, 4, 0, 2), 2, 5, shuffle = false)
        assertEquals(listOf(0, 1, 2, 3, 4), order)
        assertEquals(4, pos)
    }

    @Test
    fun reorderOfEmptyQueueChangesNothing() {
        assertEquals(emptyList<Int>() to 0, PlaybackPlan.reorder(emptyList(), 0, 0, shuffle = true))
    }
}
