package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

/** Как на ПК и iPhone. FNV-1a по UTF-8 «ref#номер копии в исходном списке». */
internal fun queueRank(ref: String, occurrence: Int): UInt {
    var rank = 2166136261u
    for (byte in "$ref#$occurrence".toByteArray()) rank = (rank xor (byte.toUInt() and 255u)) * 16777619u
    return rank
}

internal fun <T> QueueModel<T>.pin(positions: Set<Int>, on: Boolean, keepHead: Boolean): QueueModel<T> {
    val first = pos + if (keepHead) 2 else 1
    if (positions.isEmpty() || positions.any { it !in first until order.size }) return this
    val selected = positions.mapTo(hashSetOf()) { order[it] }
    val pins = if (on) origins.pinned + selected else origins.pinned - selected
    val reordered = if (!on) order else {
        val (fixed, rest) = order.drop(first).partition { it in pins }
        order.take(first) + fixed + rest
    }
    return copy(order = reordered, origins = origins.copy(pinned = pins))
}

/** Берём только живые позиции order. В items могут оставаться записи, скрытые офлайн-фильтром. */
internal fun QueueModel<Track>.reorderPinned(shuffle: Boolean, keepHead: Boolean): Pair<List<Int>, Int> {
    val current = order.getOrNull(pos) ?: return order to pos
    val front = order.drop(pos + 1).filterIndexed { i, row -> keepHead && i == 0 || row in origins.pinned }
    if (front.isEmpty()) return PlaybackPlan.reorder(order, pos, shuffle)
    val fixed = front.toHashSet()
    val rest = order.filter { it != current && it !in fixed }.sorted()
    if (!shuffle) {
        val at = rest.count { it < current }
        return (rest.take(at) + current + front + rest.drop(at)) to at
    }
    val counts = HashMap<String, Int>()
    val ranks = items.map { item ->
        val copy = counts[item.ref] ?: 0
        counts[item.ref] = copy + 1
        queueRank(item.ref, copy)
    }
    return (listOf(current) + front + rest.sortedWith(compareBy<Int> { ranks[it] }.thenBy { it })) to 0
}
