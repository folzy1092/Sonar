package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** Коллажи без повторов — те же случаи, что `ios/SonarTests/CoversTests.swift` (зеркало ПК `lib/covers.ts`). */
class CoversTest {
    private fun track(url: String?, album: String? = null, artist: String = "A", ref: String = "sc:1") = Track(
        ref = ref, title = "T", artist = artist, album = album?.let { AlbumRef(it, "Album") }, coverUrl = url,
    )

    @Test
    fun keyStripsSizesSchemeAndQuery() {
        assertEquals("i1.sndcdn.com/artworks-a.jpg", Covers.key("https://i1.sndcdn.com/artworks-a-t500x500.jpg"))
        assertEquals("i1.sndcdn.com/artworks-a.jpg", Covers.key("http://i1.sndcdn.com/artworks-a-large.jpg?x=1"))
        assertEquals("i1.sndcdn.com/artworks-a.jpg", Covers.key("https://i1.sndcdn.com/artworks-a-t300x300.jpg"))
        assertEquals("avatars.yandex.net/get-music-content/1/a", Covers.key("https://avatars.yandex.net/get-music-content/1/a/%%"))
        assertEquals("avatars.yandex.net/get-music-content/1/a", Covers.key("https://avatars.yandex.net/get-music-content/1/a/400x400"))
        assertEquals("lh3.googleusercontent.com/abc", Covers.key("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"))
        assertEquals("c/a.jpg", Covers.key("//C/a.jpg#frag"))
    }

    @Test
    fun oneAlbumAndThreeOthersGiveFourDistinct() {
        // Arrange — 10 треков одного альбома + 3 других
        val list = (0 until 10).map { track("https://c/alb-$it.jpg", album = "ym:alb") } +
            track("https://c/x.jpg", album = "ym:x") +
            track("https://c/y.jpg", album = "ym:y") +
            track("https://c/z.jpg", artist = "Z")
        // Act
        val covers = Covers.collage(list)
        // Assert
        assertEquals(listOf("https://c/alb-0.jpg", "https://c/x.jpg", "https://c/y.jpg", "https://c/z.jpg"), covers)
    }

    @Test
    fun samePictureInOtherSizeIsRepeat() {
        val list = listOf(
            track("https://c/a-t500x500.jpg", album = "sc:1"),
            track("https://c/a-large.jpg", album = "sc:2"),
            track("https://c/b.jpg"),
        )
        assertEquals(listOf("https://c/a-t500x500.jpg", "https://c/b.jpg"), Covers.distinct(list))
    }

    @Test
    fun withoutAlbumArtistPlusUrl() {
        val list = listOf(track("https://c/a.jpg"), track("https://c/a.jpg?v=2"), track("https://c/b.jpg"))
        assertEquals(listOf("https://c/a.jpg", "https://c/b.jpg"), Covers.distinct(list))
    }

    @Test
    fun scansPastFirstThirtyTracks() {
        val list = (0 until 40).map { track("https://c/same.jpg", album = "alb") } +
            listOf("1", "2", "3").map { track("https://c/$it.jpg") }
        assertEquals(4, Covers.collage(list).size)
    }

    @Test
    fun shelfCollagesUseTheirOwnDifferentTracksAndOnlyDisplayedKeys() {
        val shared = track("https://c/a-t500x500.jpg", album = "sc:album", ref = "sc:1")
        val sameURL = track("https://c/a-large.jpg?v=2", ref = "ym:1")
        val sameAlbum = track("https://c/other.jpg", album = "sc:album", ref = "sc:2")
        val sameRef = track("https://c/alternate.jpg", ref = "sc:1")
        val b = track("https://c/b.jpg", ref = "sc:3")
        val c = track("https://c/c.jpg", ref = "sc:4")
        val d = track("https://c/d.jpg", ref = "sc:5")
        val rows = listOf(listOf(shared), listOf(sameURL, sameAlbum, sameRef, b, c), listOf(c, d))
        val expected = listOf(listOf("https://c/a-t500x500.jpg"), listOf("https://c/b.jpg", "https://c/c.jpg", "https://c/a-large.jpg?v=2", "https://c/other.jpg"), listOf("https://c/d.jpg"))
        assertEquals(expected, Covers.shelfCollages(rows))
        assertEquals(expected, Covers.shelfCollages(rows))
        assertEquals(listOf(listOf(shared.coverUrl!!), listOf(b.coverUrl!!), listOf(c.coverUrl!!)),
            Covers.shelfCollages(listOf(listOf(shared), listOf(sameURL, b, c), listOf(c, d))))
        assertEquals(listOf("ym:1", "sc:2", "sc:1", "sc:3", "sc:4"), rows[1].map { it.ref })
        assertEquals(listOf(emptyList(), listOf(shared.coverUrl!!), listOf(sameURL.coverUrl!!)),
            Covers.shelfCollages(listOf(emptyList(), listOf(shared), listOf(sameURL))))
    }

    @Test
    fun shelfCollagesKeepFourDistinctWhenEnoughAlternatives() {
        val first = (0 until 4).map { track("https://c/$it.jpg", ref = "sc:$it") }
        val second = (4 until 8).map { track("https://c/$it.jpg", ref = "sc:$it") }
        assertEquals(listOf(first.mapNotNull { it.coverUrl }, second.mapNotNull { it.coverUrl }),
            Covers.shelfCollages(listOf(first, first + second)))
        assertEquals(listOf(first.mapNotNull { it.coverUrl }, first.mapNotNull { it.coverUrl }),
            Covers.shelfCollages(listOf(first, first)))
    }

    @Test
    fun twoOrThreeCollapseToFirstAndEmptyStaysEmpty() {
        val three = listOf("1", "2", "3").map { track("https://c/$it.jpg") }
        assertEquals(listOf("https://c/1.jpg"), Covers.collage(three))
        assertEquals(emptyList(), Covers.collage(listOf(track(null), track(""))))
        assertEquals(Covers.collage(three), Covers.collage(three))
    }
}

/** `ios/SonarTests/RemovedTracksTests.swift`. */
class RemovedTracksTest {
    @Test
    fun detectsSoundCloud404Only() {
        assertTrue(RemovedTracks.isRemoved("sc:1", ServiceError.http("SoundCloud", 404)))
        assertFalse(RemovedTracks.isRemoved("sc:1", ServiceError.http("SoundCloud", 429)))
        assertFalse(RemovedTracks.isRemoved("ym:1", ServiceError.http("Яндекс Музыка", 404)))
        assertFalse(RemovedTracks.isRemoved("sc:1", IllegalStateException("SoundCloud: x (HTTP 404)")))
    }

    @Test
    fun markUnmarkAndPersist() {
        var saved = ""
        val store = RemovedTracks(RemovedTracks.load(saved)) { saved = RemovedTracks.save(it) }
        store.mark("sc:1", true)
        assertTrue(store.isMarked("sc:1"))
        assertTrue(RemovedTracks(RemovedTracks.load(saved)) {}.isMarked("sc:1"))
        store.mark("sc:1", false)
        assertTrue(store.refs.value.isEmpty())
        assertEquals("", saved)
    }

    @Test
    fun keepsOnlyLastFiveHundred() {
        val store = RemovedTracks(emptyList()) {}
        for (i in 0 until RemovedTracks.LIMIT + 10) store.mark("sc:$i", true)
        assertEquals(RemovedTracks.LIMIT, store.refs.value.size)
        assertFalse(store.isMarked("sc:0"))
        assertTrue(store.isMarked("sc:${RemovedTracks.LIMIT + 9}"))
    }

    @Test
    fun soundCloud404FromPlayerMarksTrack() {
        val store = RemovedTracks(emptyList()) {}
        store.onStreamFailed("sc:1", ServiceError.http("SoundCloud", 404))
        assertTrue(store.isMarked("sc:1"))
    }

    @Test
    fun successfulStartClearsMark() {
        val store = RemovedTracks(emptyList()) {}
        store.mark("sc:1", true)
        store.onStreamResolved("sc:1")
        assertFalse(store.isMarked("sc:1"))
    }

    @Test
    fun otherServiceOrErrorLeavesMarksAlone() {
        var saves = 0
        val store = RemovedTracks(emptyList()) { saves += 1 }
        store.onStreamFailed("ym:1", ServiceError.http("Яндекс Музыка", 404))
        store.onStreamFailed("sc:2", ServiceError.http("SoundCloud", 429))
        store.onStreamFailed("sc:3", IllegalStateException("SoundCloud: x (HTTP 404)"))
        assertTrue(store.refs.value.isEmpty())
        assertEquals(0, saves)
    }

    @Test
    fun labelFallsBackToRussianText() {
        assertTrue(RemovedTracks.label().contains("по жалобе правообладателя"))
    }
}
