package com.folzy.sonar.features.player

import com.folzy.sonar.playback.QueueModel
import com.folzy.sonar.playback.UpcomingRowTarget
import com.folzy.sonar.playback.QueueOrigins
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class QueueSheetOffsetTest {
    @Test
    fun autoAdvanceKeepsTheExactDuplicate() {
        val queue = QueueModel(listOf("now", "a", "x", "x", "b"), listOf(0, 1, 2, 3, 4), 1)
        val target = UpcomingRowTarget(QueueLogic.upcomingPos(0, 2), 17)
        val offset = requireNotNull(target.offset(queue.pos, 17, queue.order.size))
        assertEquals(1, offset)
        assertEquals(listOf(0, 1, 2, 4, 3), queue.moveUpcoming(offset, true).order)
    }

    @Test
    fun reasonsFollowGroupsEvenWhenReferencesMatch() {
        val groups = QueueOrigins(manual = setOf(1, 2), automatic = setOf(3, 4))
        assertEquals(listOf(1, 3, 5), (0..5).filter(groups::startsGroup))
        assertEquals("Добавлено вручную", groups.labelAt(2))
        assertEquals("Похожее", groups.labelAt(3))
        assertEquals("Из списка", groups.labelAt(5))
    }

    @Test
    fun menuAfterReorderCannotEditADuplicate() {
        assertNull(UpcomingRowTarget(2, 41).offset(0, 42, 5))
    }

    @Test
    fun swipeAfterRemovalCannotEditADuplicate() {
        assertNull(UpcomingRowTarget(2, 41).offset(0, 42, 4))
        assertNull(UpcomingRowTarget(2, 41).offset(0, 41, 2))
    }

    @Test
    fun nowPlayingAndHistoryAreNoLongerEditable() {
        val row = UpcomingRowTarget(2, 41)
        assertNull(row.offset(2, 41, 5))
        assertNull(row.offset(3, 41, 5))
    }
}
