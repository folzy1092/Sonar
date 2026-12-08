package com.folzy.sonar.playback

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test

// «Нет» / «Никогда» убирают из «Далее» треки артиста, поставленные волной. Как `PlaybackEngine.dropArtists` на iPhone.
class QueueDropTest {
    private fun track(ref: String, artist: String, vararg featured: String) =
        Track(ref = ref, title = ref, artist = artist, artists = (listOf(artist) + featured).map { ArtistRef("sca:$it", it) })

    private fun plain(vararg items: String, pos: Int = 0) = QueueModel(items.toList(), items.indices.toList(), pos)

    @Test
    fun hitNeedsActiveWaveAndMatchingArtistKey() {
        val song = track("sc:1", "Oxxxymiron", "Face")
        assertTrue(QueueDrop.hit(song, setOf("face"), waveActive = true))
        assertTrue(QueueDrop.hit(song, setOf("oxxxymiron"), waveActive = true))
        assertFalse(QueueDrop.hit(song, setOf("face"), waveActive = false), "своя очередь — ручное главнее")
        assertFalse(QueueDrop.hit(song, setOf("other"), waveActive = true))
        assertFalse(QueueDrop.hit(song, emptySet(), waveActive = true))
    }

    @Test
    fun hitMatchesArtistNameWithoutListByWholeString() {
        val song = Track(ref = "sc:2", title = "t", artist = "  Tyler, The Creator ")
        assertTrue(QueueDrop.hit(song, setOf("tyler, the creator"), waveActive = true))
    }

    @Test
    fun dropsOnlyUpcomingMatches() {
        // a — играет и под правилом, но остаётся; x_old — уже сыгран и под правилом, остаётся
        val q = plain("x_old", "a_x", "b", "c_x", "d", pos = 1)
        val after = q.droppingUpcoming { it.endsWith("_x") && it != "x_old" || it == "a_x" }
        assertEquals(listOf("x_old", "a_x", "b", "d"), after.ordered)
        assertEquals("a_x", after.current)
        assertEquals(1, after.pos)
        assertEquals(listOf("b", "d"), after.upcoming)
    }

    @Test
    fun playedTracksStayEvenIfTheyMatch() {
        val q = plain("x", "y", "x", "z", pos = 1)
        val after = q.droppingUpcoming { it == "x" }
        assertEquals(listOf("x", "y", "z"), after.ordered)
        assertEquals("y", after.current)
    }

    @Test
    fun noMatchesReturnsSameQueue() {
        val q = plain("a", "b", "c")
        assertSame(q, q.droppingUpcoming { it == "zzz" })
    }

    @Test
    fun emptyOrBrokenQueueIsLeftAlone() {
        val empty = QueueModel(emptyList<String>(), emptyList(), 0)
        assertSame(empty, empty.droppingUpcoming { true })
        val broken = QueueModel(listOf("a", "b"), listOf(0, 1), pos = 5)
        assertSame(broken, broken.droppingUpcoming { true })
    }

    @Test
    fun lastTrackPlayingMeansNothingToDrop() {
        val q = plain("a", "b", "x", pos = 2)
        assertSame(q, q.droppingUpcoming { it == "x" })
    }

    @Test
    fun shuffledOrderIsRemappedAndDroppedTracksLeaveItems() {
        // порядок игры: c, e, a, d, b; убираем «Далее» с буквами a и d
        val q = QueueModel(listOf("a", "b", "c", "d", "e"), listOf(2, 4, 0, 3, 1), pos = 0)
        val after = q.droppingUpcoming { it == "a" || it == "d" }
        assertEquals(listOf("c", "e", "b"), after.ordered)
        assertEquals(listOf("b", "c", "e"), after.items, "убранных нет и в items — перемешивание их не вернёт")
        assertEquals("c", after.current)
        assertEquals(listOf("e", "b"), after.upcoming)
    }

    @Test
    fun upcomingIndicesPointIntoItems() {
        val q = QueueModel(listOf("a", "b", "c", "d", "e"), listOf(2, 4, 0, 3, 1), pos = 1)
        assertEquals(setOf(0, 3), QueueDrop.upcomingIndices(q) { it == "a" || it == "d" || it == "e" /* e — играет */ })
    }

    @Test
    fun droppingEverythingAfterCurrentLeavesOnlyPlayedAndCurrent() {
        val q = plain("a", "b", "c", "d", pos = 1)
        val after = q.droppingUpcoming { true }
        assertEquals(listOf("a", "b"), after.ordered)
        assertEquals("b", after.current)
        assertTrue(after.upcoming.isEmpty())
    }
}
