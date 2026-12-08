package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Правила кэша волны — порт `WaveCachePlanTests` (iOS). */
class WaveCachePlanTest {
    private fun plan(
        upcoming: List<String>,
        current: String? = null,
        cached: Set<String> = emptySet(),
        downloaded: Set<String> = emptySet(),
        attempted: Set<String> = emptySet(),
        enabled: Boolean = true,
    ) = WaveCachePlan.plan(upcoming, current, cached, downloaded, attempted, enabled)

    @Test
    fun fetchesUpcomingInOrderWithoutCachedDownloadedAttemptedOrDuplicates() {
        val result = plan(
            upcoming = listOf("a", "b", "a", "c", "d", "e"),
            cached = setOf("b"),
            downloaded = setOf("c"),
            attempted = setOf("d"),
        )
        assertEquals(listOf("a", "e"), result.fetch)
        assertEquals(emptyList(), result.evict)
    }

    @Test
    fun windowIsFifteenAhead() {
        val upcoming = (1..20).map { "t$it" }
        assertEquals(upcoming.take(WaveCachePlan.AHEAD), plan(upcoming).fetch)
    }

    @Test
    fun evictsEverythingOutsideWindowButKeepsCurrent() {
        val result = plan(
            upcoming = listOf("n1", "n2"),
            current = "now",
            cached = setOf("old", "now", "n1", "played"),
        )
        assertEquals(listOf("n2"), result.fetch)
        assertEquals(listOf("old", "played"), result.evict)
    }

    @Test
    fun trackBeyondWindowIsEvicted() {
        val upcoming = (1..16).map { "t$it" }
        assertEquals(listOf("t16"), plan(upcoming, cached = setOf("t1", "t16")).evict)
    }

    @Test
    fun disabledClearsCacheAndFetchesNothing() {
        val result = plan(upcoming = listOf("a"), cached = setOf("z", "y"), enabled = false)
        assertEquals(emptyList(), result.fetch)
        assertEquals(listOf("y", "z"), result.evict)
    }

    @Test
    fun nextPlayableFindsNearestLocalAfterPosition() {
        val refs = listOf("a", "b", "c", "d")
        assertEquals(2, WaveCachePlan.nextPlayable(0, refs) { it == "c" || it == "d" })
        assertEquals(3, WaveCachePlan.nextPlayable(2, refs) { it == "a" || it == "d" })
    }

    @Test
    fun nextPlayableIsNullWhenNothingAhead() {
        val refs = listOf("a", "b", "c")
        assertNull(WaveCachePlan.nextPlayable(2, refs) { true })
        assertNull(WaveCachePlan.nextPlayable(0, refs) { it == "a" })
        assertNull(WaveCachePlan.nextPlayable(5, refs) { true })
        assertNull(WaveCachePlan.nextPlayable(0, emptyList()) { true })
    }

    private val queue = listOf("a", "b", "c", "d")
    private val localCD = { ref: String -> ref == "c" || ref == "d" }

    @Test
    fun skipTargetJumpsToLocalInOfflineWave() {
        assertEquals(2, WaveCachePlan.skipTarget(isWave = true, fresh = false, online = false, pos = 0, refs = queue, isLocal = localCD))
    }

    @Test
    fun skipTargetStaysWhenCurrentIsLocalOnlineNotWaveOrFresh() {
        assertNull(WaveCachePlan.skipTarget(true, false, false, 2, queue, localCD))
        assertNull(WaveCachePlan.skipTarget(true, false, true, 0, queue, localCD))
        assertNull(WaveCachePlan.skipTarget(false, false, false, 0, queue, localCD))
        assertNull(WaveCachePlan.skipTarget(true, true, false, 0, queue, localCD))
    }

    @Test
    fun skipTargetIsNullWithoutLocalAheadOrBadPosition() {
        assertNull(WaveCachePlan.skipTarget(true, false, false, 0, queue) { false })
        assertNull(WaveCachePlan.skipTarget(true, false, false, 9, queue, localCD))
    }
}
