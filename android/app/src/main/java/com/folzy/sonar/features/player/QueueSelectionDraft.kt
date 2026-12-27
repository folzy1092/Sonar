package com.folzy.sonar.features.player

import com.folzy.sonar.playback.PlaybackState

/** Только для пересоздания Activity. После перезапуска процесса счётчики очереди могут повториться. */
internal object QueueSelectionDraft {
    private fun snapshot(state: PlaybackState) = QueueSelectionSnapshot(
        state.accountGeneration, state.queueLayoutEpoch, state.pos, state.queue.size, state.keepPartyHead,
    )

    fun save(state: PlaybackState, rows: Set<Int>): LongArray = snapshot(state).save(rows)

    fun restore(state: PlaybackState, data: LongArray): Set<Int>? =
        if (state.current == null) null else snapshot(state).restore(data)
}
