package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class PlayerCloseTest {
    @Test
    fun pullTracksFingerIncludingChangeOfDirection() {
        var offset = PlayerClose.offsetAfter(0f, 4f)
        offset = PlayerClose.offsetAfter(offset, 190f)
        assertEquals(194f, offset)
        offset = PlayerClose.offsetAfter(offset, -80f)
        assertEquals(114f, offset)
        assertFalse(PlayerClose.shouldClose(offset, 0f, 140f, released = true))
        assertEquals(0f, PlayerClose.offsetAfter(offset, -170f))
    }

    @Test
    fun consumedOrInterruptedGestureCannotDismissEvenPastThreshold() {
        assertFalse(PlayerClose.shouldClose(194f, 30f, 140f, released = false))
        assertTrue(PlayerClose.shouldClose(194f, 30f, 140f, released = true))
    }

    @Test
    fun sidewaysPullDoesNotDismiss() {
        assertFalse(PlayerClose.shouldClose(150f, -210f, 140f, released = true))
    }
}
