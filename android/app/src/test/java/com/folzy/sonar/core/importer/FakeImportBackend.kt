package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServicePlaylist
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.AlbumPage
import com.folzy.sonar.core.providers.LinkItem
import com.folzy.sonar.core.providers.PlaylistContents
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Заглушка сервисов для переноса: плейлисты и альбомы из карт, поиск — функцией. Ничего не ходит в сеть. */
class FakeImportBackend(
    private val order: List<ServiceID> = listOf(ServiceID.Sc, ServiceID.Ym),
    private val playlists: Map<String, List<Track>> = emptyMap(),
    private val albums: Map<String, List<Track>> = emptyMap(),
    private val resolved: LinkItem? = null,
    private val onSearch: suspend (String, ServiceID) -> List<Track> = { _, _ -> emptyList() },
) : ImportBackend {
    val queries = CopyOnWriteArrayList<Pair<ServiceID, String>>()
    private val active = AtomicInteger()

    @Volatile
    var maxActive = 0
        private set

    override suspend fun resolve(raw: String): LinkItem = resolved ?: throw ServiceError("SoundCloud: не нашлось")

    override suspend fun playlist(ref: String): PlaylistContents {
        val tracks = playlists[ref] ?: throw ServiceError("Неизвестный плейлист $ref")
        return PlaylistContents(ServicePlaylist(ref, "Дорога", "Ян", "https://c/p.jpg", tracks.size), tracks)
    }

    override suspend fun album(ref: String): AlbumPage {
        val tracks = albums[ref] ?: throw ServiceError("Неизвестный альбом $ref")
        return AlbumPage(Album(ref, "Альбом", "Артист", coverUrl = "https://c/a.jpg", trackCount = tracks.size), tracks)
    }

    override suspend fun order(): List<ServiceID> = order

    override suspend fun search(query: String, service: ServiceID): List<Track> {
        queries += service to query
        val now = active.incrementAndGet()
        maxActive = maxOf(maxActive, now)
        try {
            return onSearch(query, service)
        } finally {
            active.decrementAndGet()
        }
    }

    companion object {
        fun spotify(n: Int, artist: String = "Artist$n", title: String = "Song$n", durationMs: Int = 200_000) =
            Track(ref = "sp:$n", title = title, artist = artist, durationMs = durationMs)

        fun yandex(n: Int, artist: String = "Artist$n", title: String = "Song$n", durationMs: Int = 200_500) =
            Track(
                ref = "ym:$n", title = title, artist = artist, artists = listOf(ArtistRef("yma:$n", artist)),
                durationMs = durationMs,
            )

        fun soundCloud(n: Int) = Track(ref = "sc:$n", title = "Song$n", artist = "Artist$n", durationMs = 200_000)
    }
}
