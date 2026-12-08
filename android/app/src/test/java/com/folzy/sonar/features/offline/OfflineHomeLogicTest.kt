package com.folzy.sonar.features.offline

import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.offline.OfflineGroup
import com.folzy.sonar.core.offline.OfflineGroupKind
import com.folzy.sonar.core.offline.OfflineMix
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Главная в офлайне: полки, ряды групп, порог микса и подписи — порт вычислений `OfflineHome` iOS. */
class OfflineHomeLogicTest {
    private fun track(ref: String, artist: String = "A", album: String? = null) = Track(
        ref = ref,
        title = "T-$ref",
        artist = artist,
        artists = listOf(ArtistRef("a:$artist", artist)),
        album = album?.let { AlbumRef("al:$it", it) },
        durationMs = 1000,
    )

    private val titles = ShelfTitles("Недавно", "Любимые офлайн", "Скачанное")

    @Test
    fun emptyShelvesAreDropped() {
        val content = OfflineHomeLogic.content(emptyList(), emptyList(), emptyList(), emptyList(), OfflineFilter.all, titles)
        assertTrue(content.isEmpty)
        assertFalse(content.hasMix)
    }

    @Test
    fun recentAndLikedAreCutByFilterButDownloadedIsNot() {
        val a = track("sc:1")
        val b = track("sc:2")
        val filter = OfflineFilter { it == "sc:1" }
        val content = OfflineHomeLogic.content(listOf(a), listOf(a, b), listOf(b), listOf(a, b), filter, titles)
        assertEquals(listOf(OfflineShelfKind.Recent, OfflineShelfKind.Downloaded), content.shelves.map { it.kind })
        assertEquals(listOf("sc:1"), content.shelves[0].tracks.map { it.ref })
        assertEquals(listOf("sc:1", "sc:2"), content.shelves[1].tracks.map { it.ref })
    }

    @Test
    fun shelfPreviewHasFiveRows() {
        val many = (1..9).map { track("sc:$it") }
        val content = OfflineHomeLogic.content(many, emptyList(), emptyList(), many, OfflineFilter.all, titles)
        assertEquals(OfflineHomeLogic.SHELF_ROWS, content.shelves.single().preview.size)
        assertEquals(9, content.shelves.single().tracks.size)
    }

    @Test
    fun groupRowsAreCappedAtTwelveTiles() {
        val many = (1..15).map { track("sc:$it", artist = "Артист $it", album = "Альбом $it") }
        val content = OfflineHomeLogic.content(many, emptyList(), emptyList(), many, OfflineFilter.all, titles)
        assertEquals(OfflineHomeLogic.GROUP_TILES, content.albums.size)
        assertEquals(OfflineHomeLogic.GROUP_TILES, content.artists.size)
    }

    @Test
    fun mixNeedsTwentyTracks() {
        val enough = (1..OfflineMix.MIN_POOL).map { track("sc:$it") }
        assertTrue(OfflineHomeLogic.hasMix(enough))
        assertFalse(OfflineHomeLogic.hasMix(enough.drop(1)))
    }

    @Test
    fun mixPutsLikedAndOftenPlayedFirstAndKeepsOnlyPool() {
        val pool = (1..30).map { track("sc:$it", artist = "A$it") }
        val liked = listOf(pool[7])
        val signals = listOf(PlaySignal("sc:3", listOf("a3"), PlaySignal.Kind.Play, 1.0, 1_000_000))
        val mix = OfflineHomeLogic.mix(pool, liked, signals, recent = emptyList(), now = 2_000_000, rand = { 0.0 })
        assertEquals("sc:8", mix.first().ref)
        assertTrue(mix.all { track -> pool.any { it.ref == track.ref } })
        assertEquals(mix.size, mix.map { it.ref }.toSet().size)
    }

    @Test
    fun subtitlesFollowIosWording() {
        assertEquals("Играет только то, что есть на этом телефоне · 3 трека", OfflineHomeLogic.subtitle(3))
        val tracks = listOf(track("sc:1"), track("sc:2"))
        val album = OfflineGroup(OfflineGroupKind.Album, "k", "Альбом", "Кино", null, tracks)
        val artist = OfflineGroup(OfflineGroupKind.Artist, "k", "Кино", "", null, tracks)
        assertEquals("Кино", OfflineHomeLogic.tileSubtitle(album))
        assertEquals("2 трека", OfflineHomeLogic.tileSubtitle(artist))
        assertEquals("Кино · 2 трека", OfflineHomeLogic.sheetSubtitle(album))
        assertEquals("2 трека", OfflineHomeLogic.sheetSubtitle(artist))
    }
}
