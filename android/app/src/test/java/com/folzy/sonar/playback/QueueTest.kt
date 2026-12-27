package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Те же случаи, что `windows/src/player/queue.test.ts` и iOS `PlayerSettingsTests` (очередь).
class QueueTest {
    @Test
    fun estimatesQueueWithRepeatedTracksSpeedAndDelayedBlendEntry() {
        assertEquals(QueueTime(138.0, 2.0), QueueTime.estimate(listOf(120.0, 120.0, 60.0), 2.0, 6.0))
        val time = QueueTime.estimate(listOf(120.0, 60.0), 2.0, 6.0, QueueTime.Entry(94.0, 10.0))
        assertEquals(QueueTime(72.0, 2.0), time)
        assertEquals("0:42", time?.remaining(60000))
        assertEquals("0:00", time?.remaining(360000))
        assertEquals("1:00:01", QueueTime(3600.1, 1.0).remaining(0))
        assertNull(QueueTime.estimate(listOf(120.0, 0.0), 1.0, 0.0))
        assertNull(QueueTime.estimate(listOf(120.0), Double.NaN, 0.0))
    }

    @Test
    fun naturalEndPreviewFollowsRepeatAndSleepWithoutAdvertisingCurrentTrack() {
        assertEquals(2, QueueMath.nextPreviewPos(1, 3, RepeatMode.Off, stopAtEnd = false))
        assertEquals(0, QueueMath.nextPreviewPos(2, 3, RepeatMode.All, stopAtEnd = false))
        assertNull(QueueMath.nextPreviewPos(2, 3, RepeatMode.Off, stopAtEnd = false))
        assertNull(QueueMath.nextPreviewPos(1, 3, RepeatMode.One, stopAtEnd = false))
        assertNull(QueueMath.nextPreviewPos(1, 3, RepeatMode.All, stopAtEnd = true))
        assertNull(QueueMath.nextPreviewPos(0, 1, RepeatMode.All, stopAtEnd = false))
        assertNull(QueueMath.nextPreviewPos(-1, 3, RepeatMode.All, stopAtEnd = false))
    }

    @Test
    fun makeOrderWithoutShuffleIsSequential() {
        assertEquals(listOf(0, 1, 2, 3), QueueMath.makeOrder(4, 2, false))
    }

    @Test
    fun makeOrderShuffleKeepsCurrentFirstAndAllTracks() {
        val order = QueueMath.makeOrder(6, 3, true) { 0.42 }
        assertEquals(3, order[0])
        assertEquals(listOf(0, 1, 2, 3, 4, 5), order.sorted())
    }

    @Test
    fun makeOrderShuffleOfOneOrZeroTracksIsPlain() {
        assertEquals(listOf(0), QueueMath.makeOrder(1, 0, true))
        assertEquals(emptyList(), QueueMath.makeOrder(0, 0, true))
    }

    @Test
    fun nextPosGoesOnAndEndsWithoutRepeat() {
        assertEquals(1, QueueMath.nextPos(0, 3, RepeatMode.Off, manual = false))
        assertNull(QueueMath.nextPos(2, 3, RepeatMode.Off, manual = false))
    }

    @Test
    fun nextPosRepeatAllWrapsAround() {
        assertEquals(0, QueueMath.nextPos(2, 3, RepeatMode.All, manual = false))
    }

    @Test
    fun nextPosRepeatOneHoldsTrackButNotNextButton() {
        assertEquals(1, QueueMath.nextPos(1, 3, RepeatMode.One, manual = false))
        assertEquals(2, QueueMath.nextPos(1, 3, RepeatMode.One, manual = true))
    }

    @Test
    fun nextPosOfEmptyQueueIsNull() {
        assertNull(QueueMath.nextPos(0, 0, RepeatMode.All, manual = true))
    }

    @Test
    fun prevPosStopsAtStartForAnyRepeat() {
        assertEquals(1, QueueMath.prevPos(2, 3, RepeatMode.Off))
        for (mode in RepeatMode.entries) assertEquals(0, QueueMath.prevPos(0, 3, mode))
    }

    @Test
    fun countsAsPlayAfterThirtySecondsOrHalfOfShortTrack() {
        assertFalse(QueueMath.countsAsPlay(29_000, 200_000))
        assertTrue(QueueMath.countsAsPlay(30_000, 200_000))
        assertTrue(QueueMath.countsAsPlay(20_000, 40_000))
        assertFalse(QueueMath.countsAsPlay(29_999, 0))
        assertTrue(QueueMath.countsAsPlay(30_000, 0))
    }

    @Test
    fun repeatCyclesOffAllOneOff() {
        assertEquals(RepeatMode.All, RepeatMode.Off.next)
        assertEquals(RepeatMode.One, RepeatMode.All.next)
        assertEquals(RepeatMode.Off, RepeatMode.One.next)
    }

    @Test
    fun enqueueNextPutsRightAfterCurrent() {
        assertEquals(listOf(0, 3, 1, 2), QueueMath.enqueue(listOf(0, 1, 2), 0, 3, next = true))
    }

    @Test
    fun enqueueLastGoesToTheEnd() {
        assertEquals(listOf(2, 0, 1, 3), QueueMath.enqueue(listOf(2, 0, 1), 1, 3, next = false))
    }

    @Test
    fun enqueueIntoEmptyQueueIsSingleTrack() {
        assertEquals(listOf(0), QueueMath.enqueue(emptyList(), 0, 0, next = true))
    }

    @Test
    fun removeUpcomingDropsOnlyUpcoming() {
        val order = listOf(0, 1, 2, 3, 4)
        assertEquals(listOf(0, 1, 3, 4), QueueMath.removeUpcoming(order, 1, 0))
        assertEquals(listOf(0, 1, 2, 3), QueueMath.removeUpcoming(order, 1, 2))
        assertEquals(order, QueueMath.removeUpcoming(order, 1, 3))
        assertEquals(order, QueueMath.removeUpcoming(order, 1, -1))
    }

    @Test
    fun moveUpcomingToNextOrToEnd() {
        val order = listOf(0, 1, 2, 3, 4)
        assertEquals(listOf(0, 1, 4, 2, 3), QueueMath.moveUpcoming(order, 1, 2, toEnd = false))
        assertEquals(listOf(0, 1, 3, 4, 2), QueueMath.moveUpcoming(order, 1, 0, toEnd = true))
        assertEquals(order, QueueMath.moveUpcoming(order, 4, 0, toEnd = false))
    }
}
