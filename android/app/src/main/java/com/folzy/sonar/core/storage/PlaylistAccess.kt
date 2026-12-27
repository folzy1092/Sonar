package com.folzy.sonar.core.storage

/** Снимок одного плейлиста. Индексы здесь относятся к сохранённому порядку до поиска и фильтра офлайна. */
internal class PlaylistAccess(val ids: List<String>, limit: Int?) {
    val remaining = limit?.let { (it - ids.size).coerceAtLeast(0) }
    private val playable = if (limit == 500 && ids.size > limit) ids.take(limit).toHashSet() else null
    fun allows(id: String): Boolean = playable?.contains(id) ?: true
    fun allowsIndex(index: Int): Boolean = ids.getOrNull(index)?.let(::allows) == true
    fun queue(visible: List<Int>): List<Int> = visible.filter(::allowsIndex)
}
