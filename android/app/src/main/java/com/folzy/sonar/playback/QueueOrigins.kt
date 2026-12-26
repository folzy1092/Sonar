package com.folzy.sonar.playback

/** Источник конкретного вхождения в items. Один ref может быть в обоих наборах на разных позициях. */
data class QueueOrigins(
    val manual: Set<Int> = emptySet(),
    val automatic: Set<Int> = emptySet(),
) {
    fun remap(index: (Int) -> Int?): QueueOrigins {
        if (manual.isEmpty() && automatic.isEmpty()) return this
        return QueueOrigins(manual.mapNotNullTo(hashSetOf(), index), automatic.mapNotNullTo(hashSetOf(), index))
    }

    /** Для экрана нужны позиции в порядке игры, а не номера в исходном списке. */
    fun inOrder(order: List<Int>): QueueOrigins {
        if (manual.isEmpty() && automatic.isEmpty()) return this
        val positions = HashMap<Int, Int>(order.size)
        order.forEachIndexed { pos, item -> positions[item] = pos }
        return remap(positions::get)
    }

    /** При перестроении рекомендаций прошлое и ручные вставки остаются на месте. */
    fun waveTail(order: List<Int>, pos: Int, keep: Int): List<Int> =
        order.drop(maxOf(pos + 1, keep, 0)).filterNot(manual::contains)
}
