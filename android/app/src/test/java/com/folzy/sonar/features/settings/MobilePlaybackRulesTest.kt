package com.folzy.sonar.features.settings

import org.junit.Assert.*
import org.junit.Test

class MobilePlaybackRulesTest {
    @Test fun crossesThresholdOnlyOnARealTimeline() {
        for ((pos, duration) in listOf(0L to 0L, 0L to 8_000L, -1L to 1L, 81_000L to 80_000L, 69_999L to 80_000L))
            assertFalse(MobilePlaybackRules.preview(pos, duration))
        assertTrue(MobilePlaybackRules.preview(70_000L, 80_000L))
        assertTrue(MobilePlaybackRules.preview(1L, 4_000L))
        assertTrue(MobilePlaybackRules.preview(80_000L, 80_000L))
    }
    @Test fun singleKeepsTheExactTappedOccurrence() {
        val items = listOf("x" to 3, "r" to 8, "r" to 11)
        var calls = 0
        MobilePlaybackRules.row(items, 2, false) { queue, index ->
            assertEquals(listOf("r" to 11), queue); assertEquals(0, index); calls++
        }
        assertEquals(1, calls)
    }
    @Test fun enabledPreservesOrderPositionAndDuplicates() {
        val items = listOf("x", "r", "r")
        MobilePlaybackRules.row(items, 2, true) { queue, index -> assertSame(items, queue); assertEquals(2, index) }
    }
    @Test fun outOfRangeDoesNotPlay() {
        for (on in listOf(false, true)) for (i in listOf(-1, 2))
            MobilePlaybackRules.row(listOf(0, 1), i, on) { _, _ -> fail("invalid row") }
    }
}
