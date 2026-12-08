package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistStore

// Что делает тап по плейлисту в «Добавить в плейлист» — порт `AddToPlaylistSheet.row` iPhone: трек уже лежит — убирается
// (повторный тап), иначе добавляется; дублей нет никогда (`PlaylistMath.add` пропускает уже лежащие).

enum class AddOutcome { Added, Removed, AlreadyIn }

object AddToPlaylistLogic {
    /** Куда встаёт трек — `general.add_position` iPhone; настроек на Android пока нет, поэтому по умолчанию — в начало. */
    private const val ADD_AT_START = true

    fun tap(store: PlaylistStore, playlistId: String, track: Track): AddOutcome {
        if (store.contains(track.ref, playlistId)) {
            store.remove(setOf(track.ref), playlistId)
            return AddOutcome.Removed
        }
        return if (store.add(listOf(track), playlistId, ADD_AT_START) > 0) AddOutcome.Added else AddOutcome.AlreadyIn
    }

    /** «Новый плейлист…»: создать сразу с треком. Возвращает название созданного; пустое имя — `null`. */
    fun createWith(store: PlaylistStore, name: String, track: Track): String? {
        val id = store.create(name, listOf(track)) ?: return null
        return store.playlist(id)?.name
    }
}
