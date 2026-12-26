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
) {
    fun belongsTo(list: SonarPlaylist, currentProfile: String?) =
        profile == currentProfile && source == list.sourceRef && createdAt == list.createdAt &&
            list.owner == null && !list.isCollab

    fun observing(before: SonarPlaylist, after: SonarPlaylist): ImportReceipt {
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

internal data class ImportUndo(val before: SonarPlaylist, val receipt: ImportReceipt) {
    val conflicts: List<Track> = before.tracks.filter { it.ref in receipt.touched }
    val retained: List<Track> = before.tracks.filter { it.ref !in receipt.refs || it.ref in receipt.touched }
    val removesPlaylist: Boolean = !receipt.edited && retained.isEmpty()
}
