package com.folzy.sonar.playback.wave

import com.folzy.sonar.playback.QueueModel
import com.folzy.sonar.playback.appended
import com.folzy.sonar.playback.truncated
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class WaveQueueTest {
    @Test
    fun appendedGoesToEndOfOrderEvenWhenShuffled() {
        val q = QueueModel(listOf("a", "b", "c"), listOf(2, 0, 1), 1)
        val after = q.appended(listOf("d", "e"))
        assertEquals(listOf("a", "b", "c", "d", "e"), after.items)
        assertEquals(listOf("c", "a", "b", "d", "e"), after.ordered)
        assertEquals(1, after.pos)
    }

    @Test
    fun appendedEmptyKeepsQueue() {
        val q = QueueModel(listOf("a"), listOf(0), 0)
        assertSame(q, q.appended(emptyList()))
    }

    @Test
    fun truncatedKeepsCurrentAndNextAndReindexes() {
        val q = QueueModel(listOf("a", "b", "c", "d", "e"), listOf(2, 0, 4, 1, 3), 1)
        val after = q.truncated(3)
        assertEquals(listOf("c", "a", "e"), after.ordered)
        assertEquals(setOf("a", "c", "e"), after.items.toSet())
        assertEquals(3, after.items.size, "убранные уходят и из items — перемешивание их не вернёт")
        assertEquals("a", after.current)
        assertEquals(1, after.pos)
        assertEquals(listOf("e"), after.upcoming)
    }

    @Test
    fun truncatedNeverCutsCurrent() {
        val q = QueueModel(listOf("a", "b", "c"), listOf(0, 1, 2), 1)
        assertEquals(listOf("a", "b"), q.truncated(0).ordered)
    }

    @Test
    fun truncatedBeyondEndIsSame() {
        val q = QueueModel(listOf("a", "b"), listOf(0, 1), 0)
        assertSame(q, q.truncated(5))
    }
}
