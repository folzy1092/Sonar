package com.folzy.sonar.playback

/** Номера строк снимка, включая историю. Граница вставки ставится перед строкой или за последней. */
internal data class QueueBatch(
    val epoch: Long,
    val owner: Long,
    val positions: Set<Int>,
    val insertBefore: Int? = null,
) {
    fun <T> apply(queue: QueueModel<T>, keepNext: Boolean): QueueBatchResult<T>? {
        val start = queue.pos + if (keepNext) 2 else 1
        if (queue.current == null || positions.isEmpty() ||
            positions.any { it !in start until queue.order.size }) return null
        val moved = queue.order.filterIndexed { i, _ -> i in positions }
        val deleted = if (insertBefore == null) moved.toSet() else emptySet()
        val after = if (insertBefore == null) queue.withoutUpcoming(deleted) else {
            if (insertBefore !in start..queue.order.size) return null
            val at = insertBefore - positions.count { it < insertBefore }
            val newOrder = queue.order.filterIndexed { i, _ -> i !in positions }.toMutableList()
            newOrder.addAll(at, moved)
            if (newOrder == queue.order) return null
            queue.copy(order = newOrder)
        }
        return QueueBatchResult(queue, after, deleted, moved)
    }
}

internal class QueueBatchResult<T>(
    private val before: QueueModel<T>,
    val after: QueueModel<T>,
    val deleted: Set<Int>,
    val moved: List<Int>,
) {
    /** Новые рекомендации идут в конец обеих версий очереди, чтобы «Отменить» не теряло продолжение. */
    fun withTail(append: (QueueModel<T>) -> QueueModel<T>) =
        QueueBatchResult(append(before), append(after), deleted, moved)

    fun deletedItems() = deleted.map(before.items::get)

    /** Допустим только тот же снимок после правки. Позиция могла уйти вперёд, в том числе во время Blend. */
    fun undo(live: QueueModel<T>, keepNext: Boolean, available: (T) -> Boolean): QueueModel<T>? {
        if (live.pos < before.pos || live.current == null || live.order != after.order || live.items != after.items) return null
        val original = before.items.indices.filterNot(deleted::contains)
        val prefix = live.order.take(live.pos + if (keepNext) 2 else 1).map { original[it] }
        val held = prefix.toSet()
        val lost = deleted.filterTo(hashSetOf()) { !available(before.items[it]) }
        return before.copy(order = prefix + before.order.filterNot(held::contains), pos = live.pos).withoutUpcoming(lost)
    }
}
