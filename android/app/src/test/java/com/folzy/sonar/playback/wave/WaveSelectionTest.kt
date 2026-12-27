package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import kotlin.test.*
import org.junit.Test

class WaveSelectionTest {
    @Test fun measuredFamiliarityAndDiversityOverHundredPortions() {
        val catalog = (1..800).flatMap { artist ->
            (1..4).map { song -> makeTrack("ym:$artist$song", "Artist $artist", title = "Track $song") }
        }
        val taste = Taste(plays = (1..800).filter { (it - 1) % 80 < 40 }.associate { "artist $it" to 1.0 })
        for ((mode, expected) in listOf("low" to 10, "medium" to 40, "high" to 70)) {
            val out = mutableListOf<Track>()
            var session = WaveSession()
            repeat(100) { portion ->
                val first = (portion / 10) * 320
                val filter = WaveFilter(discovery = mode, exclude = session.served)
                val tracks = WaveMath.portion(catalog.subList(first, first + 320), taste, WaveOrigin(), session, filter, n = 10, noise = zero)
                for (track in tracks) session = session.serve(track)
                out += tracks
            }
            assertEquals(1_000, out.distinctBy { it.ref }.size)
            assertEquals(expected * 10, out.count { !taste.isKnown(it) }, mode)
            for (window in out.windowed(10)) {
                assertTrue(window.groupingBy { it.artistKey }.eachCount().values.all { it <= 2 }, mode)
            }
            assertTrue(out.windowed(4).all { it.distinctBy { track -> track.artistKey }.size == 4 }, mode)
        }
    }

    @Test fun oldOptionsAndSourceResetAreIndependent() {
        assertEquals("high", WaveOptionsStore.normalize(WaveOptionsStore.DISCOVERY, "high"))
        assertEquals("medium", WaveOptionsStore.normalize(WaveOptionsStore.DISCOVERY, "legacy"))
        assertEquals("ru", WaveOptionsStore.normalize(WaveOptionsStore.LANGUAGE, "ru"))
        assertEquals("rap", WaveOptionsStore.normalize(WaveOptionsStore.GENRE, "rap"))
        assertEquals("any", WaveOptionsStore.normalize(WaveOptionsStore.GENRE, null))
        try {
            val before = WaveSources.state.value
            WaveSources.select(ServiceID.Ym)
            val chosen = WaveSources.state.value
            assertTrue(chosen.accepts("ym:1"))
            assertFalse(chosen.accepts("sc:1"))
            WaveSources.select(null, ownerChanged = true)
            assertNull(WaveSources.state.value.service)
            assertNotEquals(before, WaveSources.state.value)
            assertTrue(WaveSources.state.value.accepts("sc:1"))
        } finally {
            WaveSources.select(null)
        }
    }

    @Test fun explanationsDependOnActualOriginAndUndoOnlyChangesTheLastChoice() {
        val tracks = candidates(listOf("One", "Two", "Three", "Four", "Five", "Six"))
        val found = WaveFeedback()
        val origin = WaveOrigin().add("sc:1", tracks.take(1), live = false).addArtist("sca:2", listOf(tracks[1]))
        found.accountFor(tracks, origin, setOf(tracks[4].ref), setOf(tracks[2].ref), setOf(tracks[3].ref))
        assertEquals(WaveReason.entries.toList(), tracks.mapNotNull { found.explanation[it.ref] })
        assertNull(found.explanation[tracks[5].ref])
        assertTrue(found.reduce(tracks[0]))
        assertTrue(found.reduce(tracks[1]))
        assertFalse(found.undo("one"))
        assertTrue(found.undo("two"))
        assertEquals(setOf("one"), found.excluded)
        assertFalse(found.reduce(tracks[5]))
    }
}
