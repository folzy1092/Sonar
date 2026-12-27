package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.search.SearchMatch
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistDuration
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.format.tracksCount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// Экраны Любимых и своего плейлиста — общая логика без Compose. Порт `PlaylistScreen` iPhone
// (`ios/Sonar/Features/Library/PlaylistScreen.swift`: `countLine`, `emptyText`, удаление трека с возвратом).

/** Что на экране списка, если треков нет. */
enum class ListEmpty { Liked, Playlist, Service, Downloaded, Offline }

/** Что нужно экрану списка от хранилища: удалить трек и вернуть его на то же место. */
class TrackListBackend(
    private val removeSpots: (List<PlaylistSpot>) -> List<PlaylistSpot>,
    private val restoreSpots: (List<PlaylistSpot>) -> Int,
) {
    /** Убрать трек с места [index]; вернуть, что реально убрано (для «Отменить»). */
    fun remove(index: Int, track: Track): List<PlaylistSpot> = removeSpots(listOf(PlaylistSpot(index, track)))

    /** Вернуть убранное на прежние места. */
    fun restore(spots: List<PlaylistSpot>): Int = if (spots.isEmpty()) 0 else restoreSpots(spots)

    companion object {
        fun liked(store: LibraryStore): TrackListBackend = TrackListBackend(store::removeLikedAt, store::restoreLiked)

        fun playlist(store: PlaylistStore, id: String): TrackListBackend =
            TrackListBackend({ store.removeAt(it, id) }, { store.restore(it, id) })
    }
}

internal data class LibraryAnchor(val index: Int, val offset: Int)

/** Перед треками шапка, необязательная сводка скачивания и промежуток. Ключ отличает повтор от первого появления трека. */
internal fun libraryAnchor(keys: List<String>, firstKey: Any?, offset: Int, minHeightPx: Int, showDownloads: Boolean = false): LibraryAnchor? {
    if (firstKey !is String) return null
    val row = keys.indexOf(firstKey)
    if (row < 0) return null
    val firstTrack = if (showDownloads) 3 else 2
    return LibraryAnchor(row + firstTrack, offset.coerceIn(0, (minHeightPx - 1).coerceAtLeast(0)))
}

object TrackListLogic {
    /** Only the owner sees playlist management. An ordinary local list has no server owner. */
    fun showOwnerMenu(list: SonarPlaylist, viewer: String?, offline: Boolean): Boolean = !offline && list.owned(viewer)

    /** «217 треков, 6 ч 51 мин» у своего плейлиста, как на ПК; у Любимых и пустого — только число. */
    fun countLine(count: Int, durationMs: Long, withDuration: Boolean): String =
        if (withDuration && durationMs > 0) tracksCount(count) + ", " + PlaylistDuration.text(durationMs) else tracksCount(count)

    fun countLine(playlist: SonarPlaylist): String = countLine(playlist.tracks.size, playlist.durationMs, withDuration = true)

    /** Ключи строк: ref трека, а у повтора (синк мог принести дубль) — с номером, иначе LazyColumn упадёт. */
    fun keys(tracks: List<Track>): List<String> {
        val seen = HashMap<String, Int>()
        return tracks.map { track ->
            val n = seen.merge(track.ref, 1, Int::plus) ?: 1
            if (n == 1) track.ref else "${track.ref}#$n"
        }
    }

    /** Исходные позиции даже при одинаковых ref. Фильтр сервиса применяется до ранжирования. */
    fun view(
        tracks: List<Track>,
        query: String,
        source: SourceFilter,
        checkActive: () -> Unit = {},
    ): List<Int> {
        if (query.isBlank()) return if (source == SourceFilter.All) tracks.indices.toList()
            else tracks.indices.filter { source.keeps(tracks[it].ref) }
        val match = SearchMatch(query)
        val groups = Array(SearchMatch.RANKS) { mutableListOf<Int>() }
        tracks.forEachIndexed { index, track ->
            if (index % 64 == 0) checkActive()
            if (source.keeps(track.ref)) {
                val rank = match.rank(track)
                if (rank != SearchMatch.NO_MATCH) groups[rank].add(index)
            }
        }
        checkActive()
        return groups.flatMap { it }
    }

    /** Пустая коллекция и непустая без доступных на устройстве треков требуют разных подсказок. */
    fun emptyKind(tracks: List<Track>, liked: Boolean, filteredOffline: Boolean = false): ListEmpty? = when {
        tracks.isNotEmpty() -> null
        filteredOffline -> ListEmpty.Offline
        liked -> ListEmpty.Liked
        else -> ListEmpty.Playlist
    }

    /** Состояние «Отменить» после удаления: убрано ничего — плашки нет. */
    fun undoFor(spots: List<PlaylistSpot>): UndoRemoval? = if (spots.isEmpty()) null else UndoRemoval(spots)
}

/** Убранное свайпом: плашка «Отменить» возвращает его на прежние места. */
data class UndoRemoval(val spots: List<PlaylistSpot>) {
    val track: Track get() = spots.first().track
}

/** Живой плейлист по id: `null` в потоке — плейлист удалили (экран закрывается). */
fun PlaylistStore.playlistFlow(id: String): Flow<SonarPlaylist?> = playlists.map { list -> list.firstOrNull { it.id == id } }
