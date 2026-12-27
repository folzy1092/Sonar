package com.folzy.sonar.features.player

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class QueueSelectionDraftTest {
    private val duplicate = Track("sc:1", "Дубль", "Тест")
    private val state = PlaybackState(
        queue = List(6) { duplicate }, current = duplicate, pos = 1,
        queueLayoutEpoch = 4_000_000_000L, accountGeneration = 7,
    )

    @Test
    fun rotationPreservesTwoDistinctOccurrencesAndEmptySelection() {
        for (picked in listOf(emptySet(), setOf(2, 4), setOf(0, 1, 4))) {
            val saved = QueueSelectionDraft.save(state, picked)
            assertEquals(picked, QueueSelectionDraft.restore(state.copy(positionMs = 5000), saved))
        }
    }

    @Test
    fun changesOfProcessOwnerRowOrderOrPreparedTransitionDropTheDraft() {
        val saved = QueueSelectionDraft.save(state, setOf(2, 4))
        for (now in listOf(
            state.copy(accountGeneration = 9), state.copy(queueLayoutEpoch = 4_000_000_001L),
            state.copy(pos = 2), state.copy(queue = state.queue.dropLast(1)), state.copy(keepPartyHead = true),
        )) assertNull(QueueSelectionDraft.restore(now, saved))
        assertNull(QueueSelectionDraft.restore(state, saved.copyOf().apply { this[0]++ }))
        assertNull(QueueSelectionDraft.restore(state, saved.copyOf(2)))
        assertNull(QueueSelectionDraft.restore(state, saved + Long.MAX_VALUE))
        assertNull(QueueSelectionDraft.restore(state, saved + 2L))
        assertNull(QueueSelectionDraft.restore(state, saved + (-1L)))
    }
}
