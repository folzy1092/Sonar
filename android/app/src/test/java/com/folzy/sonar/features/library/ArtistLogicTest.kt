package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ArtistTrack
import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `ios/SonarTests` про `ArtistTrackSort` и `SimilarArtists` — те же правила. */
class ArtistLogicTest {
    private fun song(ref: String, title: String = ref, plays: Int? = null, ms: Int = 0, released: String? = null) =
        ArtistTrack(Track(ref = ref, title = title, artist = "A", durationMs = ms, plays = plays), released)

    private fun refs(list: List<ArtistTrack>) = list.map { it.track.ref }

    @Test
    fun `popular goes by plays and keeps the service order on ties`() {
        val list = listOf(song("a", plays = 5), song("b"), song("c", plays = 50), song("d", plays = 5), song("e"))

        assertEquals(listOf("c", "a", "d", "b", "e"), refs(ArtistTrackSort.Popular.apply(list)))
    }

    @Test
    fun `newest goes by release date and puts undated last`() {
        val list = listOf(song("a", released = "2020-05-01"), song("b"), song("c", released = "2024-01-02"), song("d", released = "2020-05-01"))

        assertEquals(listOf("c", "a", "d", "b"), refs(ArtistTrackSort.Newest.apply(list)))
    }

    @Test
    fun `duration goes from the longest and keeps the order on ties`() {
        val list = listOf(song("a", ms = 100), song("b", ms = 300), song("c", ms = 100))

        assertEquals(listOf("b", "a", "c"), refs(ArtistTrackSort.Duration.apply(list)))
    }

    @Test
    fun `title ignores case and reads numbers as numbers`() {
        val titles = listOf("Трек 10", "трек 2", "Apple", "banana", "Трек 1")
        val list = titles.map { song(it, title = it) }

        val sorted = ArtistTrackSort.Title.apply(list, Locale.forLanguageTag("ru")).map { it.track.title }

        assertEquals(listOf("Apple", "banana", "Трек 1", "трек 2", "Трек 10"), sorted)
    }

    @Test
    fun `title order keeps the source order on equal titles and orders strings directly`() {
        val list = listOf(song("a", title = "Трек"), song("b", title = "трек"), song("c", title = "Альфа"))

        val sorted = ArtistTrackSort.Title.apply(list, Locale.forLanguageTag("ru"))

        assertEquals(listOf("c", "a", "b"), refs(sorted))
        assertEquals(listOf("Track 2", "track 10"), listOf("track 10", "Track 2").sortedWith(TitleOrder.comparator(Locale.ENGLISH)))
    }

    @Test
    fun `sorting does not change the source list`() {
        val list = listOf(song("a", plays = 1), song("b", plays = 2))

        ArtistTrackSort.Popular.apply(list)

        assertEquals(listOf("a", "b"), refs(list))
    }

    @Test
    fun `sort labels are the russian keys of the dictionary`() {
        assertEquals(
            listOf("Популярные", "Новые", "Название", "Длительность"),
            ArtistTrackSort.entries.map { it.label },
        )
    }

    private fun withArtists(ref: String, vararg artists: ArtistRef) =
        Track(ref = ref, title = ref, artist = artists.first().name, artists = artists.toList())

    private val main = ArtistRef("sca:1", "Main")
    private val b = ArtistRef("sca:2", "B")
    private val c = ArtistRef("sca:3", "C", avatarUrl = "https://c")

    @Test
    fun `neighbours are ranked by shared tracks then by first appearance`() {
        val tracks = listOf(
            withArtists("t1", main, c),
            withArtists("t2", main, b),
            withArtists("t3", main, b),
            withArtists("t4", c), // без исполнителя — не связь
            withArtists("t5", main, c),
        )

        val neighbours = SimilarArtists.fromTracks(tracks, "sca:1")

        assertEquals(listOf("sca:3" to 2, "sca:2" to 2), neighbours.map { it.artist.ref to it.shared })
    }

    @Test
    fun `a track repeated in the list counts once`() {
        val track = withArtists("t1", main, b)

        val neighbours = SimilarArtists.fromTracks(listOf(track, track, track), "sca:1")

        assertEquals(1, neighbours.single().shared)
    }

    @Test
    fun `neighbour takes the avatar when a later track has one`() {
        val tracks = listOf(withArtists("t1", main, ArtistRef("sca:3", "C")), withArtists("t2", main, c))

        assertEquals("https://c", SimilarArtists.fromTracks(tracks, "sca:1").single().artist.avatarUrl)
    }

    @Test
    fun `own links come first then the service without repeats and without the artist`() {
        val service = listOf(Artist("sca:9", "Z"), Artist("sca:2", "B from service", followers = 10), Artist("sca:1", "Main"))

        val merged = SimilarArtists.merge(listOf(b, c), service, "sca:1")

        assertEquals(listOf("sca:2", "sca:3", "sca:9"), merged.map { it.ref })
        assertEquals("B", merged.first().name)
    }

    @Test
    fun `merge is cut to the limit`() {
        val service = (1..40).map { Artist("sca:${100 + it}", "S$it") }

        assertEquals(SimilarArtists.LIMIT, SimilarArtists.merge(emptyList(), service, "sca:1").size)
    }

    @Test
    fun `nothing similar gives an empty list so the section is hidden`() {
        assertTrue(SimilarArtists.forArtist(emptyList(), emptyList(), "sca:1").isEmpty())
    }

    @Test
    fun `reposts are cut to three rows until opened`() {
        val reposts = (1..7).map { Track(ref = "r$it", title = "R", artist = "A") }

        assertEquals(RepostRows.COLLAPSED, RepostRows.shown(reposts, open = false).size)
        assertEquals(7, RepostRows.shown(reposts, open = true).size)
    }
}
