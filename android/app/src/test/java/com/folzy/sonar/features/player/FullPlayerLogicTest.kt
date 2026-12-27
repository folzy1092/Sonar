package com.folzy.sonar.features.player

import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.RepeatMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

// Логика полноэкранного плеера: время, свайп обложки, размер названия, чип источника, закрытие вниз, очередь.
class FullPlayerLogicTest {
    @Test
    fun upcomingBlendTimeFollowsPlanAndDisappearsWhenInvalid() {
        fun time(phase: BlendPhase, from: String = "a", to: String = "b", at: Double = 175000.0) =
            PlayerTime.blendCue(phase, "a", "b", from, to, at, 62000, 180000)
        assertEquals("2:55", time(BlendPhase.PLANNED))
        assertEquals("2:50", time(BlendPhase.PREROLLING, at = 170000.0))
        assertNull(time(BlendPhase.PLANNED, from = "old"))
        assertNull(time(BlendPhase.PLANNED, to = "moved"))
        assertNull(time(BlendPhase.PLANNED, at = 62000.0))
        assertNull(time(BlendPhase.PLANNED, at = 180000.0))
        assertNull(time(BlendPhase.PLANNED, at = Double.NaN))
        for (phase in listOf(BlendPhase.IDLE, BlendPhase.RUNNING, BlendPhase.PROMOTING, BlendPhase.FALLBACK))
            assertNull(time(phase))
    }

    private fun track(ref: String) = Track(ref = ref, title = ref, artist = "a")

    private fun state(size: Int, pos: Int, repeat: RepeatMode = RepeatMode.Off) =
        PlaybackState(queue = (0 until size).map { track("t$it") }, pos = pos, repeat = repeat)

    @Test
    fun timeIsMinutesAndSeconds() {
        assertEquals("0:00", PlayerTime.format(0))
        assertEquals("0:09", PlayerTime.format(9_999))
        assertEquals("3:05", PlayerTime.format(185_000))
        assertEquals("72:05", PlayerTime.format(4_325_000))
    }

    @Test
    fun timeWithoutDurationOrNegativeIsZero() {
        assertEquals("0:00", PlayerTime.format(-5_000))
        assertEquals(0f, PlayerTime.fraction(5_000, 0))
    }

    @Test
    fun fractionIsClamped() {
        assertEquals(0.5f, PlayerTime.fraction(50, 100))
        assertEquals(1f, PlayerTime.fraction(500, 100))
        assertEquals(0f, PlayerTime.fraction(-1, 100))
    }

    @Test
    fun seekTargetFollowsFraction() {
        assertEquals(30_000L, PlayerTime.seekTarget(0.25f, 120_000))
        assertEquals(120_000L, PlayerTime.seekTarget(2f, 120_000))
        assertEquals(0L, PlayerTime.seekTarget(-1f, 120_000))
    }

    @Test
    fun footerSharesTimeRowOnlyWhenThereIsRoomAfterBothMarks() {
        assertEquals(PlayerFooterLayout.Inline, playerFooterLayout(360f, 60f, 204f))
        assertEquals(PlayerFooterLayout.Inline, playerFooterLayout(324f, 60f, 204f))
        assertEquals(PlayerFooterLayout.SeparateFooter, playerFooterLayout(323f, 60f, 204f))
        assertEquals(PlayerFooterLayout.StackedTimes, playerFooterLayout(100f, 60f, 204f))
    }

    @Test
    fun swipeBelowThirdOfWidthSpringsBack() {
        assertNull(CoverSwipe.direction(dx = -100f, predicted = -120f, width = 400f))
    }

    @Test
    fun swipePastThirdOfWidthCounts() {
        assertEquals(SwipeDirection.Left, CoverSwipe.direction(dx = -140f, predicted = -140f, width = 400f))
        assertEquals(SwipeDirection.Right, CoverSwipe.direction(dx = 140f, predicted = 140f, width = 400f))
    }

    @Test
    fun fastShortSwipeCounts() {
        val predicted = CoverSwipe.predicted(dx = 40f, velocity = 1_000f)
        assertEquals(SwipeDirection.Right, CoverSwipe.direction(dx = 40f, predicted = predicted, width = 400f))
    }

    @Test
    fun flingBackwardsDoesNotCount() {
        assertNull(CoverSwipe.direction(dx = 60f, predicted = -900f, width = 400f))
    }

    @Test
    fun noMovementOrNoWidthIsNoSwipe() {
        assertNull(CoverSwipe.direction(0f, 500f, 400f))
        assertNull(CoverSwipe.direction(-300f, -300f, 0f))
    }

    @Test
    fun offsetFollowsFingerWhenNeighborExists() {
        assertEquals(-123f, CoverSwipe.offset(-123f, 400f, free = true))
    }

    @Test
    fun offsetResistsWithoutNeighbor() {
        val limit = 400f * CoverSwipe.RESIST_SHARE
        val pulled = CoverSwipe.offset(-1_000f, 400f, free = false)
        assertTrue(pulled < 0 && -pulled < limit)
        assertEquals(0f, CoverSwipe.offset(0f, 400f, free = false))
        assertTrue(CoverSwipe.offset(50f, 400f, free = false) in 1f..50f)
    }

    @Test
    fun neighborsFollowQueueAndRepeat() {
        assertTrue(CoverSwipe.hasNeighbor(SwipeDirection.Left, state(3, 1)))
        assertFalse(CoverSwipe.hasNeighbor(SwipeDirection.Left, state(3, 2)))
        assertTrue(CoverSwipe.hasNeighbor(SwipeDirection.Left, state(3, 2, RepeatMode.All)))
        assertTrue(CoverSwipe.hasNeighbor(SwipeDirection.Right, state(3, 1)))
        assertFalse(CoverSwipe.hasNeighbor(SwipeDirection.Right, state(3, 0)))
        assertFalse(CoverSwipe.hasNeighbor(SwipeDirection.Right, state(0, 0)))
    }

    @Test
    fun repeatCyclesOffAllOne() {
        assertEquals(RepeatMode.All, RepeatMode.Off.next)
        assertEquals(RepeatMode.One, RepeatMode.All.next)
        assertEquals(RepeatMode.Off, RepeatMode.One.next)
    }

    @Test
    fun titleKeepsBigSizeUntilItOverflows() {
        assertEquals(22f, TitleFit.next(22f, overflow = false))
        assertEquals(18f, TitleFit.next(22f, overflow = true))
        assertEquals(18f, TitleFit.next(18f, overflow = true))
        assertEquals(22f, TitleFit.next(40f, overflow = false))
    }

    @Test
    fun contextIconByName() {
        assertEquals(ContextIcon.Wave, PlayerContext.icon("Sonar Mix", likedLabel = "Любимые", mixLabel = "Sonar Mix"))
        assertEquals(ContextIcon.Heart, PlayerContext.icon("Любимые", likedLabel = "Любимые", mixLabel = "Sonar Mix"))
        assertEquals(ContextIcon.Queue, PlayerContext.icon("Поиск", likedLabel = "Любимые", mixLabel = "Sonar Mix"))
        assertEquals(ContextIcon.Queue, PlayerContext.icon(null, likedLabel = "Любимые", mixLabel = "Sonar Mix"))
    }

    @Test
    fun contextLabelFallsBackToQueue() {
        assertEquals("Любимые", PlayerContext.label("Любимые", "Очередь"))
        assertEquals("Очередь", PlayerContext.label(null, "Очередь"))
        assertEquals("Очередь", PlayerContext.label("  ", "Очередь"))
    }

    @Test
    fun closeNeedsDistanceAndVerticalDominance() {
        assertTrue(PlayerClose.shouldClose(dy = 200f, dx = 20f, threshold = 140f))
        assertFalse(PlayerClose.shouldClose(dy = 100f, dx = 0f, threshold = 140f))
        assertFalse(PlayerClose.shouldClose(dy = 200f, dx = 300f, threshold = 140f))
        assertFalse(PlayerClose.shouldClose(dy = -200f, dx = 0f, threshold = 140f))
    }

    @Test
    fun withoutPositionDropsOnlyPosition() {
        val full = state(2, 0).copy(positionMs = 12_345, durationMs = 99_000)
        val cut = full.withoutPosition()
        assertEquals(0L, cut.positionMs)
        assertEquals(full.copy(positionMs = 0), cut)
        val already = state(2, 0)
        assertSame(already, already.withoutPosition())
    }

    @Test
    fun queueActionsSkipUselessOnes() {
        assertEquals(listOf(QueueAction.ToEnd, QueueAction.Remove), QueueLogic.actions(0, 3))
        assertEquals(listOf(QueueAction.PlayNext, QueueAction.ToEnd, QueueAction.Remove), QueueLogic.actions(1, 3))
        assertEquals(listOf(QueueAction.PlayNext, QueueAction.Remove), QueueLogic.actions(2, 3))
        assertEquals(listOf(QueueAction.Remove), QueueLogic.actions(0, 1))
        assertEquals(emptyList(), QueueLogic.actions(0, 3, keepNext = true))
        assertEquals(listOf(QueueAction.ToEnd, QueueAction.Remove), QueueLogic.actions(1, 3, keepNext = true))
        assertEquals(listOf(QueueAction.PlayNext, QueueAction.Remove), QueueLogic.actions(2, 3, keepNext = true))
    }

    @Test
    fun upcomingPositionIsAfterCurrent() {
        assertEquals(5, QueueLogic.upcomingPos(pos = 3, offset = 1))
    }

    @Test
    fun sheetOpensOnCurrentSection() {
        assertEquals(0, QueueLogic.currentSectionIndex(0))
        assertEquals(4, QueueLogic.currentSectionIndex(3))
    }

    @Test
    fun rowKeysSurviveDuplicates() {
        val keys = QueueLogic.keys(listOf("a", "b", "a"), "u")
        assertEquals(3, keys.toSet().size)
        assertEquals("ua#1", keys[0])
        assertEquals("ua#2", keys[2])
        assertEquals(emptyList(), QueueLogic.keys(emptyList(), "u"))
    }
}
