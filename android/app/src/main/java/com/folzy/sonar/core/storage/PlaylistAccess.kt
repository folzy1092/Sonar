package com.folzy.sonar.core.storage

import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.model.Track

/** Снимок одного плейлиста. Индексы относятся к сохранённому порядку до поиска и фильтра офлайна. */
internal class PlaylistAccess(val ids: List<String>, limit: Int?) {
    val remaining = limit?.let { (it - ids.size).coerceAtLeast(0) }
    private val count = if (limit == PlaylistCompare.FREE_ROWS) minOf(ids.size, limit) else ids.size
    private val playable by lazy { ids.take(count).toHashSet() }
    fun allows(id: String): Boolean = id in playable
    fun allowsIndex(index: Int): Boolean = index in 0 until count
    fun queue(visible: List<Int>): List<Int> = visible.filter(::allowsIndex)
}

/** Квота касается только обычного личного списка. */
internal fun SonarPlaylist.rowLimit(testFree: Boolean): Int? =
    if (testFree && owner == null && !isCollab) PlaylistCompare.FREE_ROWS else null

/** Одна ревизия меню и списка, включая порядок одинаковых треков. */
internal class PlaylistSelection(
    val list: SonarPlaylist,
    val owner: Long,
    val profile: String?,
    val offline: Boolean,
    val limit: Int?,
    val access: PlaylistAccess,
) {
    fun current(store: PlaylistStore, generation: Long, offlineNow: Boolean): Boolean =
        owner == generation && offline == offlineNow && store.matches(this)

    fun visible(local: (String) -> Boolean): List<Int> =
        list.tracks.indices.filter { !offline || local(list.tracks[it].ref) }

    fun playable(local: (String) -> Boolean): List<Track> =
        access.queue(visible(local)).map(list.tracks::get)
}

/** Вместимость нового списка проверяем после отбора и после отдельной квоты операции переноса. */
internal data class PlaylistCopySize(val total: Int, val limited: Boolean, val batch: Int = total) {
    val count = minOf(total, batch, if (limited) PlaylistCompare.FREE_ROWS else Int.MAX_VALUE)
    val needsConfirmation get() = count < total
}
