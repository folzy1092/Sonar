package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertSame
import org.junit.Test

// Правки очереди на списках строк — с перемешиванием и без. Как `PlaybackEngine.enqueue / removeUpcoming / moveUpcoming`.
class QueueOpsTest {
    private fun plain(vararg items: String, pos: Int = 0) = QueueModel(items.toList(), items.indices.toList(), pos)

    private fun shuffled(): QueueModel<String> {
        val items = listOf("a", "b", "c", "d", "e")
        // текущий — «c» (индекс 2), порядок игры: c, e, a, d, b
        return QueueModel(items, listOf(2, 4, 0, 3, 1), pos = 0)
    }

    @Test
    fun fullCapsuleAppendsInOrderToColdAndWarmQueue() {
        val batch = (1..15).map { "sc:$it" }
        val cold = plain().append(batch)
        assertEquals(batch, cold.ordered)
        assertEquals(batch.first(), cold.current)
        val before = shuffled()
        val warm = before.append(batch)
        assertEquals(before.ordered + batch, warm.ordered)
        assertEquals(before.current, warm.current)
        assertSame(before, before.append(emptyList()))
    }

    @Test
    fun playNextPutsTrackRightAfterCurrent() {
        val q = plain("a", "b", "c", pos = 1).enqueue("x", next = true)
        assertEquals(listOf("a", "b", "x", "c"), q.ordered)
        assertEquals("b", q.current)
        assertEquals(listOf("x", "c"), q.upcoming)
    }

    @Test
    fun addToQueuePutsTrackAtTheEnd() {
        val q = plain("a", "b", "c").enqueue("x", next = false)
        assertEquals(listOf("a", "b", "c", "x"), q.ordered)
        assertEquals("a", q.current)
    }

    @Test
    fun enqueueIntoEmptyQueueMakesItCurrent() {
        val q = QueueModel<String>(emptyList(), emptyList(), 0).enqueue("x", next = false)
        assertEquals("x", q.current)
        assertEquals(listOf("x"), q.ordered)
        assertEquals(0, q.pos)
    }

    @Test
    fun enqueueWithShuffleKeepsOrderAndAddsToItsPlace() {
        val next = shuffled().enqueue("x", next = true)
        assertEquals(listOf("c", "x", "e", "a", "d", "b"), next.ordered)
        val last = shuffled().enqueue("x", next = false)
        assertEquals(listOf("c", "e", "a", "d", "b", "x"), last.ordered)
        assertEquals("c", last.current)
    }

    @Test
    fun removeUpcomingDropsOnlyThatTrack() {
        val q = plain("a", "b", "c", "d", pos = 1).removeUpcoming(1)
        assertEquals(listOf("a", "b", "c"), q.ordered)
        assertEquals("b", q.current)
        assertEquals(listOf("c"), q.upcoming)
    }

    @Test
    fun removeUpcomingWithShuffleFollowsPlayOrder() {
        val q = shuffled().removeUpcoming(0)
        assertEquals(listOf("c", "a", "d", "b"), q.ordered)
        assertEquals("c", q.current)
        // индексы уплотнены: после удаления «e» перемешивание не вернёт его
        assertEquals(listOf("a", "b", "c", "d"), q.items)
    }

    @Test
    fun removeUpcomingOutOfRangeChangesNothing() {
        val q = plain("a", "b", "c", pos = 1)
        assertSame(q, q.removeUpcoming(1))
        assertSame(q, q.removeUpcoming(-1))
    }

    @Test
    fun moveUpcomingToFrontAndToEnd() {
        val base = plain("a", "b", "c", "d", pos = 0)
        assertEquals(listOf("a", "c", "b", "d"), base.moveUpcoming(1, toEnd = false).ordered)
        assertEquals(listOf("a", "c", "d", "b"), base.moveUpcoming(0, toEnd = true).ordered)
        assertEquals("a", base.moveUpcoming(2, toEnd = false).current)
    }

    @Test
    fun moveUpcomingWithShuffleKeepsCurrentAndTracks() {
        val q = shuffled().moveUpcoming(2, toEnd = false)
        assertEquals(listOf("c", "d", "e", "a", "b"), q.ordered)
        assertEquals("c", q.current)
        assertEquals(listOf("a", "b", "c", "d", "e"), q.ordered.sorted())
    }

    @Test
    fun jumpToSetsPositionInPlayOrder() {
        assertEquals("d", plain("a", "b", "c", "d").jumpTo(3).current)
        assertEquals("a", plain("a", "b", "c", "d", pos = 2).jumpTo(0).current)
        assertEquals("e", shuffled().jumpTo(1).current)
        assertEquals(listOf("a", "d", "b"), shuffled().jumpTo(1).upcoming)
    }

    @Test
    fun jumpToOutsideQueueChangesNothing() {
        val q = plain("a", "b")
        assertSame(q, q.jumpTo(2))
        assertSame(q, q.jumpTo(-1))
    }

    // Подгруженный следующий после правки очереди (`PreloadSync`)

    private fun nextRef(q: QueueModel<String>): String? = q.upcoming.firstOrNull()

    @Test
    fun removingNextTrackMakesPreloadStale() {
        val before = plain("a", "b", "c")
        val after = before.removeUpcoming(0)
        // номер «следом» тот же (pos + 1), а трек другой
        assertEquals(true, PreloadSync.isStale(nextRef(before), nextRef(after), loaded = "b"))
    }

    @Test
    fun removingFarTrackKeepsPreload() {
        val before = plain("a", "b", "c", "d")
        val after = before.removeUpcoming(1)
        assertEquals(false, PreloadSync.isStale(nextRef(before), nextRef(after), loaded = "b"))
    }

    @Test
    fun removingLastNextLeavesLoadedTrackStale() {
        val before = plain("a", "b")
        val after = before.removeUpcoming(0)
        assertEquals(true, PreloadSync.isStale(nextRef(before), nextRef(after), loaded = "b"))
    }

    @Test
    fun loadedTrackThatDiffersFromPlanIsStale() {
        assertEquals(true, PreloadSync.isStale("b", "b", loaded = "x"))
        assertEquals(false, PreloadSync.isStale("b", "b", loaded = null))
        assertEquals(false, PreloadSync.isStale("b", "b", loaded = "b"))
    }
}
