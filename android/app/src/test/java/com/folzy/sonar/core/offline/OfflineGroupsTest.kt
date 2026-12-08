package com.folzy.sonar.core.offline

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

/** Альбомы и исполнители офлайн — порт `ios/SonarTests/OfflineGroupsTests.swift` и `offline-groups.test.ts` на тех же данных. */
class OfflineGroupsTest {
    private fun tr(ref: String, artist: String, album: String?, artists: List<String>? = null, cover: String? = null) = Track(
        ref = ref,
        title = "t",
        artist = artist,
        artists = (artists ?: listOf(artist)).map { ArtistRef("a:$it", it) },
        album = album?.let { AlbumRef("al:$it", it) },
        durationMs = 1,
        coverUrl = cover,
    )

    @Test
    fun albumsOneAlbumTwoServicesOneGroup() {
        val got = OfflineGroups.albums(
            listOf(
                tr("sc:1", "Кино", "Группа крови", cover = "c1"),
                tr("ym:2", "кино", "группа крови"),
                tr("ym:3", "Аквариум", "Радио Африка"),
                tr("sc:4", "Кино", null),
            ),
        )
        assertEquals(listOf("Группа крови", "Радио Африка"), got.map { it.title })
        assertEquals(listOf("Кино", "Аквариум"), got.map { it.subtitle })
        assertEquals(listOf(listOf("sc:1", "ym:2"), listOf("ym:3")), got.map { g -> g.tracks.map { it.ref } })
        assertEquals("c1", got[0].cover)
    }

    @Test
    fun artistsFeatGoesToEveryoneRepeatedNameOnce() {
        val got = OfflineGroups.artists(listOf(tr("1", "A", null, artists = listOf("A", "B", "a")), tr("2", "B", "X")))
        assertEquals(listOf("B", "A"), got.map { it.title })
        assertEquals(listOf(listOf("1", "2"), listOf("1")), got.map { g -> g.tracks.map { it.ref } })
    }

    @Test
    fun artistsWithoutListUseArtistString() {
        val solo = Track(ref = "1", title = "t", artist = "Solo", durationMs = 1)
        assertEquals(listOf("Solo"), OfflineGroups.artists(listOf(solo)).map { it.title })
    }

    @Test
    fun tiesSortByTitle() {
        val got = OfflineGroups.albums(listOf(tr("1", "Я", "Яблоко"), tr("2", "А", "Арбуз")))
        assertEquals(listOf("Арбуз", "Яблоко"), got.map { it.title })
    }

    @Test
    fun groupIdRoundTripKeyWithColonIntact() {
        val id = OfflineGroups.id(OfflineGroupKind.Album, "a:b|c")
        val parsed = OfflineGroups.parse(id)
        assertEquals(OfflineGroupKind.Album, parsed?.first)
        assertEquals("a:b|c", parsed?.second)
        assertNull(OfflineGroups.parse("pl_123"))
        assertNull(OfflineGroups.parse("offline:playlist:x"))
    }

    @Test
    fun findGroupByIdAndSilentWhenGone() {
        val tracks = listOf(tr("1", "Кино", "Звезда"), tr("2", "Кино", "Звезда"))
        val album = OfflineGroups.albums(tracks)[0]
        assertEquals(2, OfflineGroups.find(tracks, OfflineGroups.id(OfflineGroupKind.Album, album.key))?.tracks?.size)
        assertEquals("Кино", OfflineGroups.find(tracks, OfflineGroups.id(OfflineGroupKind.Artist, "кино"))?.title)
        assertNull(OfflineGroups.find(tracks, OfflineGroups.id(OfflineGroupKind.Artist, "нет такого")))
    }
}
