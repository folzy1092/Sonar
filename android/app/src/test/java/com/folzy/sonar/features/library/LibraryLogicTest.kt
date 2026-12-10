package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.smart.SmartPlaylistDef
import com.folzy.sonar.core.smart.SmartRules
import com.folzy.sonar.core.smart.SmartRulesJson
import com.folzy.sonar.core.storage.FollowedArtist
import com.folzy.sonar.core.storage.SavedAlbum
import com.folzy.sonar.core.storage.SonarPlaylist
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Что показывает вкладка «Медиатека»: те же правила, что `LibraryView` iPhone. */
class LibraryLogicTest {
    private fun track(n: Int, ref: String = "sc:$n", album: AlbumRef? = null, artists: List<ArtistRef> = emptyList(), artist: String = "A$n") =
        Track(ref = ref, title = "T$n", artist = artist, album = album, artists = artists, coverUrl = "https://c/$n.jpg")

    private fun playlist(id: String, name: String = id, hidden: Boolean = false, tracks: List<Track> = emptyList(), source: String? = null) =
        SonarPlaylist(id = id, name = name, tracks = tracks, hidden = hidden, sourceRef = source)

    private fun saved(ref: String, title: String = ref, artist: String = "X") =
        SavedAlbum(Album(ref = ref, title = title, artist = artist), addedAt = 1)

    private fun follow(ref: String, name: String) = FollowedArtist(Artist(ref = ref, name = name), addedAt = 1)

    private fun content(
        filter: LibraryFilter = LibraryFilter(),
        liked: List<Track> = emptyList(),
        playlists: List<SonarPlaylist> = emptyList(),
        albums: List<SavedAlbum> = emptyList(),
        artists: List<FollowedArtist> = emptyList(),
    ) = LibraryLogic.content(filter, liked, playlists, albums, artists, likedTitle = "Любимые")

    private fun LibraryContent.keys() = tiles.map { it.key }

    // region вкладки

    @Test
    fun `offline leaves only all and playlists`() {
        assertEquals(listOf(Shelf.All, Shelf.Playlists, Shelf.Albums, Shelf.Artists), LibraryLogic.shelves(offline = false))
        assertEquals(listOf(Shelf.All, Shelf.Playlists), LibraryLogic.shelves(offline = true))
        assertEquals(Shelf.All, LibraryLogic.shelfFor(Shelf.Albums, offline = true))
        assertEquals(Shelf.Playlists, LibraryLogic.shelfFor(Shelf.Playlists, offline = true))
    }

    @Test
    fun `matches ignores case and blank query`() {
        assertTrue(LibraryLogic.matches("Любимые", ""))
        assertTrue(LibraryLogic.matches("Любимые", "  "))
        assertTrue(LibraryLogic.matches("Любимые", "люб"))
        assertFalse(LibraryLogic.matches("Любимые", "рок"))
    }

    // endregion

    // region состав сетки

    @Test
    fun `all shelf goes liked then own playlists then albums then artists`() {
        val liked = listOf(track(1, album = AlbumRef("scalb:1", "Альбом"), artists = listOf(ArtistRef("sca:1", "Арт"))))

        val result = content(liked = liked, playlists = listOf(playlist("pl_1")), albums = listOf(saved("scalb:9")), artists = listOf(follow("sca:7", "Сам")))

        assertEquals(
            listOf("liked", "playlist-pl_1", "album-scalb:9", "album-scalb:1", "artist-sca:7", "artist-sca:1"),
            result.keys(),
        )
        assertNull(result.empty)
    }

    @Test
    fun `hidden playlists show only on the playlists shelf`() {
        val lists = listOf(playlist("a"), playlist("b", hidden = true))

        assertEquals(listOf("liked", "playlist-a"), content(LibraryFilter(shelf = Shelf.All), playlists = lists).keys())
        assertEquals(listOf("liked", "playlist-a", "playlist-b"), content(LibraryFilter(shelf = Shelf.Playlists), playlists = lists).keys())
    }

    @Test
    fun `all shelf previews six albums and artists while own shelf shows more`() {
        val albums = (1..10).map { saved("scalb:$it") }
        val artists = (1..10).map { follow("sca:$it", "N$it") }

        val all = content(albums = albums, artists = artists)
        val onlyAlbums = content(LibraryFilter(shelf = Shelf.Albums), albums = albums)

        assertEquals(6, all.tiles.count { it is LibraryTileItem.AlbumTile })
        assertEquals(6, all.tiles.count { it is LibraryTileItem.ArtistTile })
        assertEquals(10, onlyAlbums.tiles.size)
    }

    @Test
    fun `offline drops albums and artists`() {
        val result = content(LibraryFilter(offline = true), albums = listOf(saved("scalb:1")), artists = listOf(follow("sca:1", "A")))

        assertEquals(listOf("liked"), result.keys())
    }

    @Test
    fun `offline with a removed shelf falls back to all`() {
        val result = content(LibraryFilter(shelf = Shelf.Albums, offline = true), playlists = listOf(playlist("a", tracks = listOf(track(1)))))

        assertEquals(listOf("liked", "playlist-a"), result.keys())
    }

    // endregion

    // region сортировка, сервис, поиск

    @Test
    fun `title sort orders playlists albums and artists by name ignoring case`() {
        val lists = listOf(playlist("1", "бета"), playlist("2", "Альфа"), playlist("3", "Гамма"))
        val result = content(LibraryFilter(sort = LibrarySort.Title), playlists = lists)

        assertEquals(listOf("liked", "playlist-2", "playlist-1", "playlist-3"), result.keys())
    }

    @Test
    fun `added sort keeps store order`() {
        val lists = listOf(playlist("new"), playlist("old"))

        assertEquals(listOf("liked", "playlist-new", "playlist-old"), content(playlists = lists).keys())
    }

    @Test
    fun `source filter keeps playlists by origin or by tracks`() {
        val lists = listOf(
            playlist("moved", source = "ympl:1:2"),
            playlist("mixed", tracks = listOf(track(1, ref = "sc:1"), track(2, ref = "ym:2"))),
            playlist("soundcloud-only", tracks = listOf(track(3, ref = "sc:3"))),
            playlist("empty"),
        )

        val yandex = content(LibraryFilter(shelf = Shelf.Playlists, source = SourceFilter.Yandex), playlists = lists)

        assertEquals(listOf("liked", "playlist-moved", "playlist-mixed"), yandex.keys())
    }

    @Test
    fun `source filter applies to albums and artists`() {
        val liked = listOf(
            track(1, ref = "sc:1", album = AlbumRef("scalb:1", "SC"), artists = listOf(ArtistRef("sca:1", "SC артист"))),
            track(2, ref = "ym:2", album = AlbumRef("ymalb:2", "YM"), artists = listOf(ArtistRef("yma:2", "YM артист"))),
        )
        val filter = LibraryFilter(source = SourceFilter.Yandex)

        val result = content(filter, liked = liked)

        assertEquals(listOf("liked", "album-ymalb:2", "artist-yma:2"), result.keys())
    }

    @Test
    fun `query filters by name and hides liked tile when it does not match`() {
        val lists = listOf(playlist("a", "Дорога"), playlist("b", "Спорт"))

        val result = content(LibraryFilter(query = "дор"), playlists = lists)

        assertEquals(listOf("playlist-a"), result.keys())
    }

    @Test
    fun `query finds liked tile by its title`() {
        val result = content(LibraryFilter(query = "любим"), playlists = listOf(playlist("a", "Дорога")))

        assertEquals(listOf("liked"), result.keys())
    }

    // endregion

    // region альбомы и исполнители

    @Test
    fun `liked albums come after saved ones with no repeats and cover of the first track`() {
        val liked = listOf(
            track(1, album = AlbumRef("scalb:5", "Пять")),
            track(2, album = AlbumRef("scalb:5", "Пять")),
            track(3, album = AlbumRef("scalb:6", "Шесть")),
            track(4),
        )

        val albums = LibraryLogic.albums(listOf(saved("scalb:6", "Сохранён")), liked, LibraryFilter())

        assertEquals(listOf("scalb:6", "scalb:5"), albums.map { it.ref })
        assertEquals("Сохранён", albums[0].title)
        assertEquals("https://c/1.jpg", albums[1].cover)
        assertEquals("A1", albums[1].artist)
    }

    @Test
    fun `followed artists go first then liked artists by count`() {
        val liked = listOf(
            track(1, artists = listOf(ArtistRef("sca:1", "Один"), ArtistRef("sca:2", "Два"))),
            track(2, artists = listOf(ArtistRef("sca:2", "Два"))),
            track(3, artists = listOf(ArtistRef("sca:9", "Подписан"))),
        )

        val artists = LibraryLogic.artists(listOf(follow("sca:9", "Подписан")), liked, LibraryFilter())

        assertEquals(listOf("sca:9", "sca:2", "sca:1"), artists.map { it.ref })
        assertTrue(artists[0].followed)
        assertEquals(2, artists[1].count)
        assertFalse(artists[1].followed)
    }

    @Test
    fun `liked artist takes the first avatar it meets`() {
        val liked = listOf(
            track(1, artists = listOf(ArtistRef("sca:1", "Один", avatarUrl = null))),
            track(2, artists = listOf(ArtistRef("sca:1", "Один", avatarUrl = "https://a/1.jpg"))),
        )

        val artist = LibraryLogic.artists(emptyList(), liked, LibraryFilter()).single()

        assertEquals("https://a/1.jpg", artist.avatar)
        assertEquals("https://c/1.jpg", artist.cover)
    }

    @Test
    fun `title sort puts liked artists by name and followed ones first`() {
        val liked = listOf(
            track(1, artists = listOf(ArtistRef("sca:1", "Яр"), ArtistRef("sca:2", "Аня"))),
        )

        val artists = LibraryLogic.artists(listOf(follow("sca:3", "Борис")), liked, LibraryFilter(sort = LibrarySort.Title))

        assertEquals(listOf("Борис", "Аня", "Яр"), artists.map { it.name })
    }

    // endregion

    // region пусто

    @Test
    fun `empty albums and artists shelves name what will appear`() {
        assertEquals(LibraryEmpty.Albums, content(LibraryFilter(shelf = Shelf.Albums)).empty)
        assertEquals(LibraryEmpty.Artists, content(LibraryFilter(shelf = Shelf.Artists)).empty)
    }

    @Test
    fun `query without matches says nothing found on any shelf`() {
        for (shelf in Shelf.entries) {
            val result = content(LibraryFilter(shelf = shelf, query = "zzz"), playlists = listOf(playlist("a")))
            assertEquals(LibraryEmpty.NothingFound, result.empty, "shelf $shelf")
        }
    }

    @Test
    fun `all shelf is never empty without a query`() {
        val result = content()

        assertEquals(listOf("liked"), result.keys())
        assertNull(result.empty)
    }

    // endregion

    // region скачанное и офлайн

    @Test
    fun `downloaded tile sits right after liked and only when something is downloaded`() {
        val lists = listOf(playlist("a"))

        val with = LibraryLogic.content(LibraryFilter(), emptyList(), lists, emptyList(), emptyList(), likedTitle = "Любимые", downloadedCount = 3, downloadedTitle = "Скачанное")
        val without = LibraryLogic.content(LibraryFilter(), emptyList(), lists, emptyList(), emptyList(), likedTitle = "Любимые", downloadedCount = 0, downloadedTitle = "Скачанное")

        assertEquals(listOf("liked", "downloaded", "playlist-a"), with.keys())
        assertEquals(listOf("liked", "playlist-a"), without.keys())
    }

    @Test
    fun `downloaded tile follows the search query`() {
        val result = LibraryLogic.content(
            LibraryFilter(query = "скач"), emptyList(), emptyList(), emptyList(), emptyList(),
            likedTitle = "Любимые", downloadedCount = 1, downloadedTitle = "Скачанное",
        )

        assertEquals(listOf("downloaded"), result.keys())
    }

    @Test
    fun `offline hides playlists with nothing on the phone`() {
        val playable = track(1)
        val away = track(2)
        val lists = listOf(playlist("here", tracks = listOf(playable, away)), playlist("gone", tracks = listOf(away)), playlist("empty"))
        val onPhone = OfflineFilter { it == playable.ref }

        val offline = LibraryLogic.ownPlaylists(lists, LibraryFilter(offline = true), onPhone)
        val online = LibraryLogic.ownPlaylists(lists, LibraryFilter(), onPhone)

        assertEquals(listOf("here"), offline.map { it.id })
        assertEquals(listOf("here", "gone", "empty"), online.map { it.id })
    }

    @Test
    fun `count line shows available of total only offline`() {
        val list = listOf(track(1), track(2), track(3))
        val onPhone = OfflineFilter { it == "sc:1" }

        assertEquals("1 из 3 · офлайн", LibraryLogic.countLine(list, offline = true, filter = onPhone))
        assertEquals("3 трека", LibraryLogic.countLine(list, offline = false, filter = onPhone))
        assertEquals("3 трека", LibraryLogic.countLine(list, offline = true, filter = OfflineFilter.all))
    }

    // endregion

    // region умные плейлисты

    private fun smart(id: String, name: String) = SmartPlaylistDef(id, name, SmartRulesJson.encode(SmartRules.blank), 0, 0)

    @Test
    fun `smart playlists follow own playlists on all and playlists shelves`() {
        val defs = listOf(smart("sm_1", "Вечер"))
        val tiles = { shelf: Shelf ->
            LibraryLogic.content(LibraryFilter(shelf = shelf), emptyList(), listOf(playlist("pl_1")), emptyList(), emptyList(), likedTitle = "Любимые", smart = defs).keys()
        }

        assertEquals(listOf("liked", "playlist-pl_1", "smart-sm_1"), tiles(Shelf.All))
        assertEquals(listOf("liked", "playlist-pl_1", "smart-sm_1"), tiles(Shelf.Playlists))
        assertEquals(emptyList(), tiles(Shelf.Albums).filter { it.startsWith("smart") })
    }

    @Test
    fun `smart playlists are hidden by query miss offline and service filter`() {
        val defs = listOf(smart("sm_1", "Вечер"), smart("sm_2", "Бег"))

        assertEquals(listOf("sm_1"), LibraryLogic.smartPlaylists(defs, LibraryFilter(query = "веч")).map { it.id })
        assertEquals(emptyList(), LibraryLogic.smartPlaylists(defs, LibraryFilter(offline = true)))
        assertEquals(emptyList(), LibraryLogic.smartPlaylists(defs, LibraryFilter(source = SourceFilter.SoundCloud)))
    }

    // endregion
}
