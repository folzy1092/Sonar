package com.folzy.sonar.playback

// Правки очереди для волны Sonar Mix — без побочных эффектов, поверх `QueueModel` (`QueueOps.kt`). iPhone: `topUpWave` дописывает
// порцию в конец `order`, `rebuildWave` отрезает `order[keep...]`.

/** Дописать [added] в конец очереди (и порядка игры — даже при перемешивании, как `topUpWave` на iPhone). Текущий трек не трогается. */
fun <T> QueueModel<T>.appended(added: List<T>): QueueModel<T> {
    if (added.isEmpty()) return this
    val start = items.size
    return copy(items = items + added, order = order + (start until start + added.size))
}

/**
 * Оставить в порядке игры первые [keep] треков (текущий и уже сыгранные входят), остальные убрать — и из [QueueModel.items]
 * тоже: иначе перемешивание вернуло бы их. [keep] не меньше `pos + 1`: текущий трек не отрезается.
 */
fun <T> QueueModel<T>.truncated(keep: Int): QueueModel<T> {
    val kept = keep.coerceAtLeast(pos + 1)
    if (kept >= order.size) return this
    val gone = order.drop(kept).toSet()
    val remap = HashMap<Int, Int>()
    val newItems = ArrayList<T>(items.size - gone.size)
    items.forEachIndexed { index, item ->
        if (index in gone) return@forEachIndexed
        remap[index] = newItems.size
        newItems.add(item)
    }
    return copy(items = newItems, order = order.take(kept).map { remap.getValue(it) })
}
