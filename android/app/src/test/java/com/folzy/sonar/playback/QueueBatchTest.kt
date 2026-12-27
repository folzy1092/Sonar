package com.folzy.sonar.playback

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import org.junit.Test

class QueueBatchTest {
    private val base = QueueModel(listOf("a","b","a","d","e","f"), listOf(2,0,4,1,5,3), 0,
        QueueOrigins(manual = setOf(0,3), automatic = setOf(4)))
    private fun edit(vararg rows: Int, at: Int? = null, hold: Boolean = false) =
        QueueBatch(1,2,rows.toSet(),at).apply(base,hold)

    @Test fun removeCopiesThenAdvanceAndUndo() {
        val batch = assertNotNull(edit(1,2))
        assertEquals(listOf("a","b","f","d"), batch.after.ordered)
        assertEquals(setOf(3),batch.after.origins.inOrder(batch.after.order).manual)
        val back = assertNotNull(batch.undo(batch.after.jumpTo(1), false) { true })
        assertEquals(listOf(2,1,0,4,5,3),back.order)
        assertEquals("b",back.current)
        assertEquals(base.origins,back.origins)
    }

    @Test fun dragKeepsInternalOrderAndBothDecks() {
        assertNull(edit(1,2,at=6,hold=true))
        assertNull(edit(3,4,at=1,hold=true))
        val batch = assertNotNull(edit(5,3,at=2,hold=true))
        assertEquals(listOf(2,0,1,3,4,5),batch.after.order)
        assertEquals(base,batch.undo(batch.after,true) { true })
        val back = assertNotNull(batch.undo(batch.after.jumpTo(2),true) { true })
        assertEquals(listOf(2,0,1,3),back.order.take(4))
        assertEquals("b",back.current)
        assertEquals(listOf("d","e","f"),back.upcoming)
    }

    @Test fun clearExcludesDisappearedSources() {
        val batch = assertNotNull(edit(1,2,3,4,5))
        assertEquals(listOf("a"),batch.after.ordered)
        val back = assertNotNull(batch.undo(batch.after,false) { it != "a" && it != "d" })
        assertEquals(listOf("a","e","b","f"),back.ordered)
        assertEquals(QueueOrigins(automatic = setOf(1)),back.origins.inOrder(back.order))
        assertNull(batch.undo(batch.after.append(listOf("other")),false) { true })
    }

    @Test fun noOpOrStaleSelectionIsIgnored() {
        assertNull(edit(0,1))
        assertNull(edit(1,6))
        assertNull(edit(2,3,at=3))
        assertNull(edit(2,3,at=7))
        assertNull(edit())
    }
}
