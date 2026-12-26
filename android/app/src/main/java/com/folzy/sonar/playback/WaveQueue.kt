package com.folzy.sonar.playback

// Правки очереди для волны Sonar Mix — без побочных эффектов, поверх `QueueModel` (`QueueOps.kt`). iPhone: `topUpWave` дописывает
// порцию в конец `order`, `rebuildWave` отрезает `order[keep...]`.

/** Дописать [added] в конец очереди (и порядка игры — даже при перемешивании, как `topUpWave` на iPhone). Текущий трек не трогается. */
fun <T> QueueModel<T>.appended(added: List<T>): QueueModel<T> {
    if (added.isEmpty()) return this
    val start = items.size
    val indices = start until (start + added.size)
    return copy(
        items = items + added, order = order + indices,
        origins = origins.copy(automatic = origins.automatic + indices),
    )
}

/** Снимаем ещё не сыгранные рекомендации. Ручные вставки могут идти между ними. */
fun <T> QueueModel<T>.truncated(keep: Int): QueueModel<T> =
    withoutUpcoming(origins.waveTail(order, pos, keep).toSet())
