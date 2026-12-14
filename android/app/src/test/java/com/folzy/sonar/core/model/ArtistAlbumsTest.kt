package com.folzy.sonar.core.model

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

/** Релизы исполнителя: дубли и синглы отдельно — те же случаи, что `windows/src/lib/artist-albums.test.ts`. */
class ArtistAlbumsTest {
    private fun al(
        ref: String,
        title: String,
        kind: String? = null,
        trackCount: Int = 10,
        year: Int? = 2020,
    ) = Album(ref = ref, title = title, artist = "A", year = year, trackCount = trackCount, kind = kind)

    private fun refs(list: List<Album>) = list.map { it.ref }

    @Test
    fun duplicatesIgnoreCaseAndOuterSpacesFirstStays() {
        val r = ArtistAlbums.group(listOf(al("1", "Utopia", "album"), al("2", "  utopia ", "album"), al("3", "UTOPIA", "album")))
        assertEquals(listOf("1"), refs(r.albums))
    }

    @Test
    fun differentTrackCountOrYearAreNotDuplicates() {
        val r = ArtistAlbums.group(
            listOf(al("1", "Utopia", "album"), al("2", "Utopia", "album", trackCount = 19), al("3", "Utopia", "album", year = 2023)),
        )
        assertEquals(listOf("1", "2", "3"), refs(r.albums))
    }

    @Test
    fun differentKindIsNotDuplicate() {
        val r = ArtistAlbums.group(listOf(al("1", "Utopia", "album"), al("2", "Utopia", "compilation")))
        assertEquals(listOf("1", "2"), refs(r.albums))
    }

    @Test
    fun withoutKindEqualReleasesStayTogether() {
        val r = ArtistAlbums.group(listOf(al("1", "Utopia"), al("2", "Utopia"), al("3", "Utopia", kind = null)))
        assertEquals(listOf("1", "2", "3"), refs(r.albums))
    }

    @Test
    fun zeroTrackCountIsNotMergedEvenWithKind() {
        val r = ArtistAlbums.group(listOf(al("1", "Utopia", "album", trackCount = 0), al("2", "Utopia", "album", trackCount = 0)))
        assertEquals(listOf("1", "2"), refs(r.albums))
    }

    @Test
    fun singlesAndEpGoToSinglesAlbumsAndCompilationsStay() {
        val r = ArtistAlbums.group(
            listOf(
                al("1", "A", "album"),
                al("2", "B", "single", trackCount = 1),
                al("3", "C", "ep", trackCount = 5),
                al("4", "D", "compilation"),
            ),
        )
        assertEquals(listOf("1", "4"), refs(r.albums))
        assertEquals(listOf("2", "3"), refs(r.singles))
    }

    @Test
    fun duplicateSinglesAreMerged() {
        val r = ArtistAlbums.group(listOf(al("1", "S", "single", trackCount = 1), al("2", "s", "single", trackCount = 1)))
        assertEquals(listOf("1"), refs(r.singles))
        assertTrue(r.albums.isEmpty())
    }

    @Test
    fun withoutKindEverythingIsAlbums() {
        val r = ArtistAlbums.group(listOf(al("1", "A"), al("2", "B", kind = null), al("3", "C")))
        assertEquals(3, r.albums.size)
        assertTrue(r.singles.isEmpty())
    }

    @Test
    fun orderIsKeptInBothGroups() {
        val r = ArtistAlbums.group(
            listOf(
                al("1", "S1", "single", trackCount = 1),
                al("2", "A1"),
                al("3", "S2", "ep", trackCount = 4),
                al("4", "A2"),
            ),
        )
        assertEquals(listOf("2", "4"), refs(r.albums))
        assertEquals(listOf("1", "3"), refs(r.singles))
    }

    @Test
    fun withoutSinglesDuplicatesWithKindAreStillMerged() {
        // Экран при пустых singles показывает одну полку из `albums`: дубли с видом в ней уже склеены.
        val r = ArtistAlbums.group(listOf(al("1", "Utopia", "album"), al("2", "utopia", "album"), al("3", "Other", "album")))
        assertTrue(r.singles.isEmpty())
        assertEquals(listOf("1", "3"), refs(r.albums))
    }

    @Test
    fun emptyGivesTwoEmptyGroups() {
        val r = ArtistAlbums.group(emptyList())
        assertTrue(r.albums.isEmpty() && r.singles.isEmpty())
    }

    @Test
    fun oldSavedJsonWithoutKindStillReads() {
        val old = SonarJson.decodeFromString(
            Album.serializer(),
            """{"ref":"spalb:abc","title":"X","artist":"","artists":[],"cover_url":null,"year":null,"track_count":0,"url":null}""",
        )
        assertEquals(null, old.kind)
    }
}
