package com.folzy.sonar.features.player

import com.folzy.sonar.playback.PlaybackState

/** Только для пересоздания Activity. После перезапуска процесса счётчики очереди могут повториться. */
internal object QueueSelectionDraft {
    private val process = kotlin.random.Random.nextLong()

    private fun header(state: PlaybackState) = longArrayOf(
        process, state.accountGeneration, state.queueLayoutEpoch, state.pos.toLong(),
        state.queue.size.toLong(), if (state.keepPartyHead) 1L else 0L,
    )

    fun save(state: PlaybackState, rows: Set<Int>): LongArray =
        header(state) + rows.map(Int::toLong)

    fun restore(state: PlaybackState, data: LongArray): Set<Int>? {
        val expected = header(state)
        if (!expected.indices.all { data.getOrNull(it) == expected[it] }) return null
        val first = state.pos + if (state.keepPartyHead) 2 else 1
        if (first !in state.queue.indices) return null
        val rows = LinkedHashSet<Int>()
        for (index in expected.size until data.size) {
            val row = data[index]
            if (row < first || row >= state.queue.size || !rows.add(row.toInt())) return null
        }
        return rows
    }
}
