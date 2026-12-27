package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.core.storage.rowLimit

// Что делает тап по плейлисту в «Добавить в плейлист» — порт `AddToPlaylistSheet.row` iPhone: трек уже лежит — убирается
// (повторный тап), иначе добавляется; если копий несколько — выбор конкретной записи остаётся в самом списке.

enum class AddOutcome { Added, Removed, AlreadyIn, Multiple, Full, Changed }

object AddToPlaylistLogic {
    /** Куда встаёт трек — `general.add_position` iPhone; настроек на Android пока нет, поэтому по умолчанию — в начало. */
    private const val ADD_AT_START = true

    fun reason(playlist: SonarPlaylist, track: Track, limited: Boolean): AddOutcome? {
        val copies = playlist.tracks.count { it.ref == track.ref }
        return when {
            copies > 1 -> AddOutcome.Multiple
            copies == 0 && playlist.tracks.size >= (playlist.rowLimit(limited) ?: Int.MAX_VALUE) -> AddOutcome.Full
            else -> null
        }
    }

    fun tap(store: PlaylistStore, playlistId: String, track: Track, expected: SonarPlaylist? = null): AddOutcome {
        val list = store.playlist(playlistId) ?: return AddOutcome.Changed
        if (expected != null && list != expected) return AddOutcome.Changed
        reason(list, track, store.limited())?.let { return it }
        val at = list.tracks.indexOfFirst { it.ref == track.ref }
        if (at >= 0) {
            val selection = store.selection(list, store.ownerGeneration(), offline = false)
            val removed = store.removeChecked(listOf(PlaylistSpot(at, list.tracks[at])), playlistId, selection)
            return if (removed.isEmpty()) AddOutcome.Changed else AddOutcome.Removed
        }
        if (store.add(listOf(track), playlistId, ADD_AT_START, list) > 0) return AddOutcome.Added
        return reason(list, track, store.limited()) ?: AddOutcome.Changed
    }

    /** «Новый плейлист…»: создать сразу с треком. Возвращает название созданного; пустое имя — `null`. */
    fun createWith(store: PlaylistStore, name: String, track: Track): String? {
        val id = store.create(name, listOf(track)) ?: return null
        return store.playlist(id)?.name
    }
}
