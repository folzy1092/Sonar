package com.folzy.sonar.features.home

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.playback.AlbumOrigin
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.playback.QueueLibrary

/** Точное место в источнике и в очереди. Две одинаковые песни могут стоять подряд. */
internal data class HomeResume(
    val track: Track, val title: String, val row: Int, val total: Int,
    val album: AlbumOrigin?, val playlist: PlaylistOrigin?, val local: Boolean,
    val pos: Int, val timeline: Long, val layout: Long, val owner: Long, val generation: Long,
) {
    suspend fun verify(fetchAlbum: suspend (String) -> AlbumPage, fetchTrack: suspend (String) -> Track?): Boolean {
        if (local) return true
        if (album == null) return fetchTrack(track.ref)?.let { it.available && it.ref == track.ref } == true
        val page = fetchAlbum(album.album)
        return page.album.ref == album.album && page.tracks.size == total &&
            page.tracks.getOrNull(row)?.let { it.available && album.matches(it) } == true
    }

    companion object {
        fun resolve(
            state: PlaybackState, owner: Long, blocked: Boolean, library: QueueLibrary,
            hidden: Collection<String>, removed: Set<String>,
        ): HomeResume? {
            val track = state.current ?: return null
            val duration = state.durationMs.takeIf { it > 0 } ?: track.durationMs.toLong()
            if (blocked || !privateListening.publicSince(state.visibilityMark) || owner != state.accountGeneration || state.isRecap || state.isPlaying ||
                state.isLoading || state.waitingForAudio || state.failedRef != null || state.error != null ||
                state.positionMs !in 1 until duration || !track.available || track.ref in removed ||
                state.queue.getOrNull(state.pos)?.ref != track.ref || RoomContext.isRoom(state.context) ||
                state.fixedTempoTitle != null || state.lyricsLoop != null || state.keepPartyHead) return null
            val origins = state.queueOrigins
            val album = origins.albums[state.pos]
            val playlist = origins.playlists[state.pos]
            if ((playlist == null) == (album == null) || state.pos in origins.automatic) return null
            val local = library.available(track.ref)
            val ref = ServiceRegistry.parse(track.ref) ?: return null
            if (ref.kind != RefKind.Track || track.ref.substringAfter(':').isBlank() ||
                !local && (library.offline || !ref.info.implemented)) return null
            val title: String
            val row: Int
            val total: Int
            if (playlist != null) {
                if (playlist.playlistId in hidden || !library.allows(playlist, track)) return null
                val source = library.playlist(playlist.playlistId) ?: return null
                if (!source.matches(playlist, track, allowed = true)) return null
                val list = source.selection.list
                row = source.rank(playlist.itemId) ?: return null
                if (list.hidden || !list.tracks[row].available) return null
                title = list.name
                total = list.tracks.size
            } else {
                if (album == null || !album.matches(track)) return null
                title = state.context ?: return null
                row = album.row
                total = album.total
            }
            if (title.isBlank() || !library.current()) return null
            return HomeResume(track, title, row, total, album, playlist, local, state.pos,
                state.timelineEpoch, state.queueLayoutEpoch, owner, library.generation)
        }
    }
}
