package com.folzy.sonar.features.player

/** Selection addresses visible occurrences, not catalog refs. Selection itself never changes playback. */
internal object QueueSelectionRules {
    fun editable(rows: Set<Int>, start: Int, end: Int): Boolean =
        rows.isNotEmpty() && rows.all { it in start until end }

    /** Emit display metadata only, in queue order. Never copy a partial list or an unbounded Binder payload. */
    fun titles(rows: Set<Int>, size: Int, read: (Int) -> Pair<String, String>): String? {
        if (rows.isEmpty() || rows.any { it !in 0 until size }) return null
        val out = StringBuilder()
        for (row in rows.sorted()) {
            val (artist, title) = read(row)
            if (out.length.toLong() + artist.length + title.length + 4 > 128_000L) return null
            val label = listOf(artist.trim(), title.trim()).filter { it.isNotEmpty() }.joinToString(" · ")
            if (out.isNotEmpty()) out.append('\n')
            out.append(label.replace('\n', ' ').replace('\r', ' '))
        }
        return out.toString().takeIf { it.isNotBlank() }
    }
}

/** Rotation within the same process only: queue epochs may be reused after a process restart. */
internal data class QueueSelectionSnapshot(
    val owner: Long, val epoch: Long, val position: Int, val size: Int, val keepHead: Boolean,
) {
    private companion object { val process = kotlin.random.Random.nextLong() }
    private fun header() = longArrayOf(process, owner, epoch, position.toLong(), size.toLong(), if (keepHead) 1L else 0L)
    fun save(rows: Set<Int>): LongArray = header() + rows.map(Int::toLong)

    fun restore(data: LongArray): Set<Int>? {
        val expected = header()
        if (position !in 0 until size || !expected.indices.all { data.getOrNull(it) == expected[it] }) return null
        val rows = LinkedHashSet<Int>()
        for (index in expected.size until data.size) {
            val row = data[index]
            if (row < 0 || row >= size || !rows.add(row.toInt())) return null
        }
        return rows
    }
}
