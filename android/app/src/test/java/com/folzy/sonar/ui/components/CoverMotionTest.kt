package com.folzy.sonar.ui.components

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import org.junit.Test

class CoverMotionTest {
    private val list = Rect(10f, 30f, 58f, 78f)
    private val mini = Rect(30f, 680f, 70f, 720f)
    private val full = Rect(0f, 0f, 380f, 820f)

    @Test fun frameConnectsExactBoundsWithoutOvershoot() {
        assertEquals(list, coverFrame(list, mini, -0.01f))
        assertEquals(Rect(20f, 355f, 64f, 399f), coverFrame(list, mini, 0.5f))
        assertEquals(mini, coverFrame(list, mini, 1.1f))
        assertEquals(mini, coverFrame(mini, full, 0f))
        assertEquals(full, coverFrame(mini, full, 1f))
    }

    @Test fun staleTargetIsIgnoredAndInterruptRestoresOriginal() {
        val motion = CoverMotion()
        val route = CoverHop("sc:2", false, list, 12.dp, null)
        val player = CoverHop("sc:2", true, mini, 8.dp, null)
        motion.mini = CoverPoint("sc:1", 8.dp)
        assertNull(motion.destination(route))
        motion.mini = CoverPoint("sc:2", 8.dp)
        motion.full = CoverPoint("sc:2", 0.dp)
        assertSame(motion.mini, motion.destination(route))
        assertSame(motion.full, motion.destination(player))
        motion.hop = player
        assertEquals(0f, motion.fullAlpha("sc:2"))
        assertEquals(1f, motion.fullAlpha("sc:1"))
        motion.active = true
        motion.progress = .83f
        assertEquals(0f, motion.fullAlpha("sc:2"))
        motion.progress = .975f
        assertEquals(.5f, motion.fullAlpha("sc:2"), .0001f)
        motion.cancel()
        assertEquals(1f, motion.fullAlpha("sc:2"))
        assertEquals(0f, motion.progress)
        assertNull(motion.hop)
        assertFalse(motion.active)
        motion.launch(motion.mini, true)
        assertNull(motion.hop)
    }
}
