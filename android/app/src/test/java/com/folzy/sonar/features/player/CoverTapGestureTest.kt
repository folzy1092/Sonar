package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class CoverTapGestureTest {
    private fun gesture() = CoverTapGesture(touchSlop = 8f, longPressMs = 500L)

    @Test
    fun shortTapDispatchesOnlyOnItsFirstReleaseInTheSameCall() {
        val actions = mutableListOf<String>()
        val tap = gesture()
        // DOWN and motion under slop are not dispatches.
        assertTrue(tap.move(0f, 0f, 0L))
        assertTrue(tap.move(2f, -2f, 20L))
        assertEquals(emptyList(), actions)
        if (tap.release(2f, -2f, 65L)) actions += "toggle"
        assertEquals(listOf("toggle"), actions)
        assertFalse(tap.release(2f, -2f, 66L))
    }

    @Test
    fun longHoldAndConsumedOrCancelledUpDoNotToggle() {
        assertFalse(gesture().release(0f, 0f, 500L))
        assertFalse(gesture().release(0f, 0f, 100L, interrupted = true))
        val cancelled = gesture()
        cancelled.cancel()
        assertFalse(cancelled.release(0f, 0f, 100L))
    }

    @Test
    fun crossingSlopInAnyDirectionCannotTurnBackIntoATap() {
        for ((dx, dy) in listOf(20f to 0f, -20f to 0f, 0f to 20f, 0f to -20f, 6f to 6f)) {
            val swipe = gesture()
            assertFalse(swipe.move(dx, dy, 75L))
            assertFalse(swipe.release(0f, 0f, 125L))
        }
    }

    @Test
    fun otherFingerOrParentOwnershipAlsoCancelsLaterCleanRelease() {
        val tap = gesture()
        assertFalse(tap.move(0f, 0f, 50L, interrupted = true))
        assertFalse(tap.release(0f, 0f, 85L))
    }

    @Test
    fun movementFirstReportedOnReleaseIsStillNotATap() {
        assertFalse(gesture().release(25f, 0f, 50L))
        assertFalse(gesture().release(Float.NaN, 0f, 50L))
    }
}
