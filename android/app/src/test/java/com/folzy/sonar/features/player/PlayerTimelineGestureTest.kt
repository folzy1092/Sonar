package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class PlayerTimelineGestureTest {
    private fun gesture(x: Float = 190f, start: Long = 60_000, width: Float = 200f, duration: Long = 120_000L) =
        PlayerTimelineGesture(start, duration, width, x, 12f, touchSlop = 8f, longPressMs = 500L)

    @Test
    fun touchDownAndSmallJitterDoNotJumpFromLivePosition() {
        val drag = gesture()
        assertNull(drag.move(190f, 12f))
        assertNull(drag.move(195f, 14f))
        assertEquals(54_000L, drag.move(180f, 12f))
    }

    @Test
    fun sameSignedMovementWorksAnywhereAlongTheTrack() {
        assertEquals(72_000L, gesture(30f).move(50f, 14f))
        assertEquals(72_000L, gesture(110f).move(130f, 12f))
        assertEquals(48_000L, gesture(110f).move(90f, 12f))
    }

    @Test
    fun verticalDistanceChangesOnlyNewMovementAtAnyDensity() {
        for (density in listOf(1f, 2f, 3f)) {
            val drag = PlayerTimelineGesture(60_000, 120_000, 200f, 30f, 12f, 8f, 500L, density)
            assertEquals(72_000L, drag.move(50f, 12f))
            assertEquals(72_000L, drag.move(50f, 12f - 32 * density))
            assertEquals(78_000L, drag.move(90f, 12f - 32 * density))
            assertEquals(76_800L, drag.move(70f, 12f + 76 * density))
            assertEquals(76_800L, drag.release(70f, 12f, 900))
            assertNull(drag.release(70f, 12f, 950))
        }
    }

    @Test
    fun previewUsesTotalTranslationEvenAfterClamping() {
        val drag = gesture(x = 100f)
        assertEquals(120_000L, drag.move(400f, 12f))
        assertEquals(66_000L, drag.move(110f, 12f))
        assertEquals(0L, drag.move(-400f, 12f))
        assertEquals(54_000L, drag.move(90f, 12f))
        assertEquals(60_000L, drag.move(100f, 12f))
    }

    @Test
    fun onlyReleaseCommitsTheFinalRelativeTargetOnce() {
        val drag = gesture(x = 190f)
        assertEquals(54_000L, drag.move(180f, 12f))
        assertEquals(48_000L, drag.release(170f, 12f, heldMs = 900L))
        assertNull(drag.release(10f, 12f, heldMs = 1000L))
        assertNull(drag.move(100f, 12f))
    }

    @Test
    fun shortTapStillUsesAbsoluteXAndLongStationaryPressDoesNotSeek() {
        assertEquals(114_000L, gesture().release(190f, 12f, heldMs = 80L))
        assertNull(gesture().release(190f, 12f, heldMs = 550L))
    }

    @Test
    fun verticalGestureCancelsEvenIfItLaterTravelsHorizontally() {
        val drag = gesture()
        assertNull(drag.move(186f, 35f))
        assertTrue(drag.cancelled)
        assertNull(drag.move(84f, 42f))
        assertNull(drag.release(84f, 42f, heldMs = 70L))
    }

    @Test
    fun interruptionClearsAVisiblePreviewAndCannotCommitLater() {
        val drag = gesture(x = 100f)
        assertEquals(72_000L, drag.move(120f, 12f))
        drag.cancel()
        assertNull(drag.release(120f, 12f, heldMs = 60L))
    }

    @Test
    fun unavailableOrInvalidTimelineNeverSeeks() {
        assertNull(gesture(duration = 0L).release(190f, 12f, heldMs = 80L))
        assertNull(gesture(width = 0f).release(190f, 12f, heldMs = 80L))
        assertNull(gesture().release(Float.NaN, 12f, heldMs = 80L))
    }
}
