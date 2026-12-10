package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.smart.SmartPlaylistDef
import com.folzy.sonar.core.storage.FollowedArtist
import com.folzy.sonar.core.storage.SavedAlbum
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.ui.format.tracksCount

// Что показывает вкладка «Медиатека» — чистая логика без Compose. Порт вычислений `LibraryView` iPhone
// (`ios/Sonar/Features/Library/LibraryView.swift`: `ownPlaylists`, `albums`, `artists`, `likedArtists`, `shelves`,
// `isEmpty`). Менять в обоих местах. Плитка «Скачанное» (A7) — сразу под Любимыми; умные плейлисты — после своих плейлистов; плейлисты сервисов — слот в `LibraryScreen`.

/** Крупные вкладки сверху. */
enum class Shelf { All, Playlists, Albums, Artists }

/** Порядок плиток: как добавлено (новые сверху) или по названию. */
enum class LibrarySort { Added, Title }

/** Фильтр по сервису: `null` — все. */
enum class SourceFilter(val service: ServiceID?) {
    All(null),
    SoundCloud(ServiceID.Sc),
    Yandex(ServiceID.Ym),
    Youtube(ServiceID.Yt),
    ;

    fun keeps(ref: String): Boolean = service == null || ServiceRegistry.serviceOf(ref) == service
}

/** Альбом в медиатеке: сохранённый или взятый из Любимых. */
data class LibraryAlbum(val ref: String, val title: String, val artist: String, val cover: String?)

/** Исполнитель в медиатеке: с подпиской (`followed`) или из Любимых (`count` — сколько там его треков). */
data class LibraryArtist(
    val ref: String,
    val name: String,
    val avatar: String?,
    val cover: String?,
    val count: Int,
    val followed: Boolean = false,
)

/** Условия показа: вкладка, сортировка, сервис, строка поиска; в офлайне альбомов и исполнителей нет. */
data class LibraryFilter(
    val shelf: Shelf = Shelf.All,
    val sort: LibrarySort = LibrarySort.Added,
    val source: SourceFilter = SourceFilter.All,
    val query: String = "",
    val offline: Boolean = false,
)

/** Плитка сетки. `key` уникален внутри экрана. */
sealed interface LibraryTileItem {
    val key: String

    data object Liked : LibraryTileItem {
        override val key = "liked"
    }

    /** «Скачанное»: есть хоть один скачанный трек; сразу под Любимыми. */
    data object Downloaded : LibraryTileItem {
        override val key = "downloaded"
    }

    data class Playlist(val playlist: SonarPlaylist) : LibraryTileItem {
        override val key = "playlist-${playlist.id}"
    }

    /** Умный плейлист: после своих плейлистов, только без фильтра сервиса и не в офлайне ([LibraryLogic.smartPlaylists]). */
    data class Smart(val def: SmartPlaylistDef) : LibraryTileItem {
        override val key = "smart-${def.id}"
    }

    data class AlbumTile(val album: LibraryAlbum) : LibraryTileItem {
        override val key = "album-${album.ref}"
    }

    data class ArtistTile(val artist: LibraryArtist) : LibraryTileItem {
        override val key = "artist-${artist.ref}"
    }
}

/** Что рисовать, когда плиток нет. */
enum class LibraryEmpty { Albums, Artists, NothingFound }

data class LibraryContent(val tiles: List<LibraryTileItem>, val empty: LibraryEmpty?)

object LibraryLogic {
    /** Во «Все» — первые плитки альбомов и исполнителей, на своей вкладке — почти все. */
    const val PREVIEW_LIMIT = 6
    const val FULL_LIMIT = 200

    /** Вкладки: в офлайне — без альбомов и исполнителей (каталог сервисов, без сети его нет). */
    fun shelves(offline: Boolean): List<Shelf> = if (offline) listOf(Shelf.All, Shelf.Playlists) else Shelf.entries

    /** Выбранная вкладка, если её убрали (ушли в офлайн), — «Все». */
    fun shelfFor(shelf: Shelf, offline: Boolean): Shelf = if (shelf in shelves(offline)) shelf else Shelf.All

    /** Пустая строка поиска подходит всему; иначе — вхождение без учёта регистра. */
    fun matches(text: String, query: String): Boolean {
        val q = query.trim()
        return q.isEmpty() || text.contains(q, ignoreCase = true)
    }

    /**
     * Своя часть плиток: Любимые и свои плейлисты — на «Все» и «Плейлисты».
     * Скрытые — только на «Плейлисты». Фильтр сервиса — по происхождению (перенесённые) или по трекам.
     */
    fun ownPlaylists(
        playlists: List<SonarPlaylist>,
        filter: LibraryFilter,
        offlineFilter: OfflineFilter = OfflineFilter.all,
    ): List<SonarPlaylist> {
        val list = playlists.filter { keepsOwn(it, filter, offlineFilter) }
        return if (filter.sort == LibrarySort.Title) list.sortedWith(byName { it.name }) else list
    }

    private fun keepsOwn(playlist: SonarPlaylist, filter: LibraryFilter, offlineFilter: OfflineFilter): Boolean {
        if (filter.shelf != Shelf.Playlists && playlist.hidden) return false
        // офлайн: плейлист без единого трека на телефоне скрыт
        if (filter.offline && offlineFilter.count(playlist.tracks) == 0) return false
        if (!matches(playlist.name, filter.query)) return false
        if (filter.source == SourceFilter.All) return true
        val origin = playlist.sourceRef
        if (origin != null && filter.source.keeps(origin)) return true
        return playlist.tracks.any { filter.source.keeps(it.ref) }
    }

    /** Умные плейлисты: только без фильтра сервиса и не офлайн (треки считаются по правилам); поиск — по названию. */
    fun smartPlaylists(defs: List<SmartPlaylistDef>, filter: LibraryFilter): List<SmartPlaylistDef> {
        if (filter.source != SourceFilter.All || filter.offline) return emptyList()
        val list = defs.filter { matches(it.name, filter.query) }
        return if (filter.sort == LibrarySort.Title) list.sortedWith(byName { it.name }) else list
    }

    /** Альбомы: сохранённые, затем из Любимых — по ref альбома, обложка от первого трека. */
    fun albums(saved: List<SavedAlbum>, liked: List<Track>, filter: LibraryFilter): List<LibraryAlbum> {
        val seen = HashSet<String>()
        val out = ArrayList<LibraryAlbum>()
        for (item in saved) {
            val album = item.album
            if (!filter.source.keeps(album.ref) || album.ref in seen) continue
            if (!matches(album.title, filter.query) && !matches(album.artist, filter.query)) continue
            seen.add(album.ref)
            out.add(LibraryAlbum(album.ref, album.title, album.artist, album.coverUrl))
        }
        for (track in liked) {
            if (!filter.source.keeps(track.ref)) continue
            val album = track.album ?: continue
            if (album.ref in seen) continue
            if (!matches(album.title, filter.query) && !matches(track.artist, filter.query)) continue
            seen.add(album.ref)
            out.add(LibraryAlbum(album.ref, album.title, track.artist, track.coverUrl))
        }
        return if (filter.sort == LibrarySort.Title) out.sortedWith(byName { it.title }) else out
    }

    /** Исполнители: с подпиской — первыми, затем из Любимых (чаще встречаются — выше). */
    fun artists(followed: List<FollowedArtist>, liked: List<Track>, filter: LibraryFilter): List<LibraryArtist> {
        val mine = followed
            .filter { filter.source.keeps(it.artist.ref) && matches(it.artist.name, filter.query) }
            .map { LibraryArtist(it.artist.ref, it.artist.name, it.artist.avatarUrl, cover = null, count = 0, followed = true) }
        val sortedMine = if (filter.sort == LibrarySort.Title) mine.sortedWith(byName { it.name }) else mine
        val followedRefs = mine.mapTo(HashSet()) { it.ref }
        return sortedMine + likedArtists(liked, filter).filter { it.ref !in followedRefs }
    }

    private fun likedArtists(liked: List<Track>, filter: LibraryFilter): List<LibraryArtist> {
        val info = LinkedHashMap<String, LibraryArtist>()
        for (track in liked) {
            if (!filter.source.keeps(track.ref)) continue
            for (artist in track.artists) {
                if (!matches(artist.name, filter.query)) continue
                val known = info[artist.ref]
                info[artist.ref] = if (known == null) {
                    LibraryArtist(artist.ref, artist.name, artist.avatarUrl, track.coverUrl, count = 1)
                } else {
                    known.copy(count = known.count + 1, avatar = known.avatar ?: artist.avatarUrl)
                }
            }
        }
        val list = info.values.toList()
        return if (filter.sort == LibrarySort.Title) list.sortedWith(byName { it.name }) else list.sortedByDescending { it.count }
    }

    /**
     * Плитки в порядке iPhone: Любимые, свои плейлисты, альбомы, исполнители. [likedTitle] — подпись плитки Любимых
     * на языке интерфейса: поиск сверяется с тем, что видно на экране. [downloadedCount] — сколько треков скачано
     * (ноль — плитки «Скачанное» нет), [downloadedTitle] — её подпись; [offlineFilter] — что играет без сети.
     */
    fun content(
        filter: LibraryFilter,
        liked: List<Track>,
        playlists: List<SonarPlaylist>,
        savedAlbums: List<SavedAlbum>,
        followed: List<FollowedArtist>,
        likedTitle: String,
        downloadedCount: Int = 0,
        downloadedTitle: String = "",
        offlineFilter: OfflineFilter = OfflineFilter.all,
        smart: List<SmartPlaylistDef> = emptyList(),
    ): LibraryContent {
        val shelf = shelfFor(filter.shelf, filter.offline)
        val view = filter.copy(shelf = shelf)
        val tiles = ArrayList<LibraryTileItem>()
        val ownShelf = shelf == Shelf.All || shelf == Shelf.Playlists
        if (ownShelf) {
            if (matches(likedTitle, view.query)) tiles.add(LibraryTileItem.Liked)
            if (downloadedCount > 0 && matches(downloadedTitle, view.query)) tiles.add(LibraryTileItem.Downloaded)
            ownPlaylists(playlists, view, offlineFilter).forEach { tiles.add(LibraryTileItem.Playlist(it)) }
            smartPlaylists(smart, view).forEach { tiles.add(LibraryTileItem.Smart(it)) }
        }
        if ((shelf == Shelf.All || shelf == Shelf.Albums) && !view.offline) {
            albums(savedAlbums, liked, view).take(limit(shelf)).forEach { tiles.add(LibraryTileItem.AlbumTile(it)) }
        }
        if ((shelf == Shelf.All || shelf == Shelf.Artists) && !view.offline) {
            artists(followed, liked, view).take(limit(shelf)).forEach { tiles.add(LibraryTileItem.ArtistTile(it)) }
        }
        return LibraryContent(tiles, if (tiles.isEmpty()) emptyKind(shelf, view.query) else null)
    }

    /** Подпись плитки: число треков, а в офлайне — «12 из 40 · офлайн». */
    fun countLine(list: List<Track>, offline: Boolean, filter: OfflineFilter): String =
        if (offline) OfflineFilter.countText(filter.count(list), list.size) else tracksCount(list.size)

    private fun limit(shelf: Shelf): Int = if (shelf == Shelf.All) PREVIEW_LIMIT else FULL_LIMIT

    private fun emptyKind(shelf: Shelf, query: String): LibraryEmpty = when {
        query.isNotBlank() -> LibraryEmpty.NothingFound
        shelf == Shelf.Albums -> LibraryEmpty.Albums
        shelf == Shelf.Artists -> LibraryEmpty.Artists
        else -> LibraryEmpty.NothingFound
    }

    /** Сравнение названий без учёта регистра, как `localizedCompare` iPhone. */
    private fun <T> byName(name: (T) -> String): Comparator<T> =
        Comparator { a, b -> String.CASE_INSENSITIVE_ORDER.compare(name(a), name(b)) }
}
