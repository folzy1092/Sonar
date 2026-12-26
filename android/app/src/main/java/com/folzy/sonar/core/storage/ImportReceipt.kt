package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track
import kotlinx.serialization.Serializable

/** Только в локальном снимке медиатеки. После удаления и повторного добавления даже тот же ref уже ручной. */
@Serializable
internal data class ImportReceipt(
    val profile: String?,
    val source: String?,
    val createdAt: Long,
    val refs: Set<String>,
    val touched: Set<String> = emptySet(),
    val edited: Boolean = false,
    // У старых импортов нет идентификаторов. Продолжаем учитывать их правки по ref.
    val entries: Set<String>? = null,
) {
    fun belongsTo(list: SonarPlaylist, currentProfile: String?) =
        profile == currentProfile && source == list.sourceRef && createdAt == list.createdAt &&
            list.owner == null && !list.isCollab

    fun observing(before: SonarPlaylist, after: SonarPlaylist, oldIds: List<String>?, newIds: List<String>?): ImportReceipt {
        if (entries != null) {
            if (oldIds == null || newIds == null || oldIds.size != before.tracks.size || newIds.size != after.tracks.size)
                return copy(entries = emptySet(), edited = true)
            if (oldIds == newIds && before.tracks == after.tracks && before.name == after.name && before.hidden == after.hidden) return this
            val positions = oldIds.withIndex().associate { it.value to it.index }
            val unchanged = hashSetOf<String>()
            var highest = -1
            for ((i, key) in newIds.withIndex()) {
                val old = positions[key] ?: continue
                if (key !in entries) continue
                if (old > highest && before.tracks[old] == after.tracks[i]) unchanged.add(key)
                highest = maxOf(highest, old)
            }
            var lowest = oldIds.size
            for (key in newIds.asReversed()) {
                val old = positions[key] ?: continue
                if (key !in entries) continue
                if (old > lowest) unchanged.remove(key)
                lowest = minOf(lowest, old)
            }
            return copy(entries = unchanged, edited = true)
        }
        if (before.tracks == after.tracks && before.name == after.name && before.hidden == after.hidden) return this
        val old = before.tracks.groupBy { it.ref }
        val new = after.tracks.groupBy { it.ref }
        val changed = touched.toMutableSet()
        for (ref in refs) if (old[ref] != new[ref]) changed += ref

        // Добавления в начало и удаление соседей сдвигают индексы, но не меняют взаимный порядок оставшихся песен.
        val common = refs - changed
        val earlier = before.tracks.map { it.ref }.filter { it in common }
        val later = after.tracks.map { it.ref }.filter { it in common }
        for (i in earlier.indices) if (earlier[i] != later[i]) {
            changed += earlier[i]
            changed += later[i]
        }
        return copy(touched = changed, edited = true)
    }
}

internal data class ImportUndo(val before: SonarPlaylist, val receipt: ImportReceipt, val ids: List<String>?) {
    val removed = before.tracks.indices.filterTo(hashSetOf()) { i ->
        if (receipt.entries != null) ids?.getOrNull(i) in receipt.entries
        else before.tracks[i].ref in receipt.refs && before.tracks[i].ref !in receipt.touched
    }
    val retained = before.tracks.filterIndexed { i, _ -> i !in removed }
    val conflicts: List<Track> = retained.filter { it.ref in receipt.refs }
    val removesPlaylist: Boolean = !receipt.edited && retained.isEmpty()
}
