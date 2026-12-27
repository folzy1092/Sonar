package com.folzy.sonar.features.player

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class QueueSelectionRulesTest {
    @Test fun pastCurrentAndPreparedHeadCanBeSelectedButNotMutatedOrDragged() {
        val snap = QueueSelectionSnapshot(2, 11, 1, 5, true)
        val mixed = setOf(0, 1, 2, 4)
        assertEquals(mixed, snap.restore(snap.save(mixed)))
        for (row in 0..2) assertFalse(QueueSelectionRules.editable(setOf(row, 4), 3, 5))
        assertTrue(QueueSelectionRules.editable(setOf(3, 4), 3, 5))
        assertFalse(QueueSelectionRules.editable(emptySet(), 3, 5))
        assertFalse(QueueSelectionRules.editable(setOf(5), 3, 5))
        val last = snap.copy(position = 4, keepHead = false)
        assertEquals(setOf(0, 4), last.restore(last.save(setOf(0, 4))))
    }

    @Test fun selectionDoesNotSurviveAChangeOfQueueOwnerOrderOrPreparedHead() {
        val snap = QueueSelectionSnapshot(2, 11, 1, 5, false)
        val data = snap.save(setOf(0, 1, 4))
        for (other in listOf(snap.copy(owner = 3), snap.copy(epoch = 12), snap.copy(position = 2),
            snap.copy(size = 4), snap.copy(keepHead = true))) assertNull(other.restore(data))
        for (invalid in listOf(data + (-1L), data + 5L, data + 0L, data + Long.MAX_VALUE,
            data.copyOf(3), data.copyOf().apply { this[0]++ })) assertNull(snap.restore(invalid))
    }

    @Test fun copyUsesOnlySelectedDisplayLabelsInQueueOrderKeepingDuplicates() {
        val rows = listOf("A" to "Echo", "" to "Title", "A" to "Echo", "B" to "X\nY")
        assertEquals("A · Echo\nA · Echo\nB · X Y", QueueSelectionRules.titles(setOf(3, 2, 0), 4, rows::get))
        assertEquals("Title", QueueSelectionRules.titles(setOf(1), 4, rows::get))
        assertNull(QueueSelectionRules.titles(setOf(4), 4) { error("invalid index") })
        assertNull(QueueSelectionRules.titles(emptySet(), 4) { error("not selected") })
    }

    @Test fun copyRejectsOversizeRatherThanSilentlyDroppingTracks() {
        assertNull(QueueSelectionRules.titles(setOf(0, 1), 2) { if (it == 0) "" to "tiny" else "" to "a".repeat(128_000) })
    }
}
