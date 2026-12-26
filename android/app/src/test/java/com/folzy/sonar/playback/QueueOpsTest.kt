package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertSame
import org.junit.Test

// Правки очереди на списках строк — с перемешиванием и без. Как `PlaybackEngine.enqueue / removeUpcoming / moveUpcoming`.
class QueueOpsTest {
    @Test fun partyTakesOverOneAutomaticOccurrenceAndKeepsManualCopies() {
        val (a, b, x) = listOf("a", "b", "x").map { Track(it, it, "Artist") }
        val queue = QueueModel(listOf(a), listOf(0), 0).partyNext(b, null)
        assertTrue(queue.origins.manual.isEmpty())
        val manual = queue.partyManual(listOf(b), next = true, queued = b.ref)
        assertEquals(listOf(a, b), manual.ordered)
        assertEquals(setOf(1), manual.origins.manual)
        assertSame(manual, manual.partyNext(x, b.ref))
        val repeated = manual.partyManual(listOf(b, x, b), next = false, queued = null)
        assertEquals(listOf(b, b, x, b), repeated.upcoming)
        assertEquals(listOf(b, x, b), repeated.removeUpcoming(1).upcoming)
        assertSame(repeated, repeated.removeUpcoming(-1))
        assertSame(repeated, repeated.partyNext(a, null))
    }

    @Test fun partyLateSwapNeverDropsOrReordersAManualTail() {
        val (a, b, c, x) = listOf("a", "b", "c", "x").map { Track(it, it, "Artist") }
        val queued = QueueModel(listOf(a), listOf(0), 0).partyNext(b, null)
        assertEquals(listOf(c), queued.partyNext(c, b.ref).upcoming)
        val withTail = queued.partyManual(listOf(x), next = false, queued = b.ref)
        assertSame(withTail, withTail.partyNext(c, b.ref))
        val moved = withTail.partyManual(listOf(b), next = true, queued = b.ref)
        assertEquals(listOf(b, x), moved.upcoming)
        assertEquals(setOf(1, 2), moved.origins.inOrder(moved.order).manual)
        assertSame(queued, queued.partyNext(c.copy(available = false), b.ref))
        assertSame(queued, queued.partyNext(c, x.ref))
    }

    @Test
    fun delayedMenuEditDoesNotRemoveTheNextOccurrenceAfterHandoff() {
        val shown = PlaybackState(pos = 2, queueLayoutEpoch = 9L, accountGeneration = 1)
        assertEquals(true, QueueRowSelection.sameUpcoming(shown, shown.copy(positionMs = 3525L)))
        assertEquals(false, QueueRowSelection.sameUpcoming(shown, shown.copy(pos = 3)))
        assertEquals(false, QueueRowSelection.sameUpcoming(shown, shown.copy(queueLayoutEpoch = 10)))
        assertEquals(false, QueueRowSelection.sameUpcoming(shown, shown.copy(accountGeneration = 2)))
    }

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

    @Test
    fun historyReplayPreservesExactShuffledOccurrenceAndContinuation() {
        val items = listOf("same", "before", "same", "after", "now")
        val queue = QueueModel(items, listOf(1, 0, 3, 2, 4), pos = 4)
        val layout = PlaybackTimelineEpoch()
        assertTrue(QueueRowSelection.accepts(1, layout.current, layout.current, queue.order.size))
        val first = queue.jumpTo(1)
        assertEquals(0, first.order[first.pos])
        assertEquals(listOf("after", "same", "now"), first.upcoming)
        val second = queue.jumpTo(3)
        assertEquals(2, second.order[second.pos])
        assertEquals(listOf("now"), second.upcoming)
        assertSame(queue.order, first.order)
        assertSame(queue.items, first.items)
        // The current track can advance without invalidating the same visible occurrence.
        val advanced = first.jumpTo(2)
        assertTrue(QueueRowSelection.accepts(1, layout.current, layout.current, advanced.order.size))
    }

    @Test
    fun queueReorderReplacementAndNewServiceRejectStaleRowEvenForSameRef() {
        val layout = PlaybackTimelineEpoch()
        val tap = layout.current
        layout.replace()
        assertFalse(QueueRowSelection.accepts(1, tap, layout.current, 5))
        assertTrue(QueueRowSelection.accepts(1, layout.current, layout.current, 5))
        assertFalse(QueueRowSelection.accepts(1, tap, PlaybackTimelineEpoch().current, 5))
        assertFalse(QueueRowSelection.accepts(-1, layout.current, layout.current, 5))
        assertFalse(QueueRowSelection.accepts(5, layout.current, layout.current, 5))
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
