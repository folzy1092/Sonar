package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

class TravelPlaylistsTest {
    private val tracks = listOf("sc:1", "ym:2", "sc:3", "sc:4", "yt:5", "sp:6", "local:7", "sc:8").map {
        Track(ref = it, title = it, artist = "A", durationMs = 1000, available = it != "sc:8", coverUrl = "https://example.org/a.jpg")
    }

    @Test
    fun selectedOnlyOnceWithKnownFilesExcluded() = runBlocking {
        val source = listOf(SonarPlaylist("a", "A", tracks), SonarPlaylist("b", "B", tracks.take(2)))
        val plan = TravelPlaylists.estimate(11, source, "high", 60001, { it == "sc:3" || it == "sc:4" }, { false }, { it == "ym:2" })
        assertEquals(tracks.take(2), plan.pending)
        assertEquals(60000L, plan.batch.bytes)
        assertEquals(1, plan.covers)
        assertEquals(1, plan.lyrics)
        assertTrue(plan.accepts(plan.copy(free = 100000)))
        assertFalse(plan.accepts(plan.copy(free = 1)))
        assertFalse(plan.accepts(plan.copy(owner = 12)))
        assertFalse(plan.accepts(plan.copy(quality = "medium")))
        assertFalse(plan.accepts(plan.copy(source = source.reversed())))
        assertFalse(plan.accepts(plan.copy(pending = tracks.take(3))))
    }

    @Test
    fun allDownloadedNeverRequestsMetadata() = runBlocking {
        val plan = TravelPlaylists.estimate(2, listOf(SonarPlaylist("a", "A", tracks)), "low", null,
            { true }, { error("cover") }, { error("lyrics") })
        assertTrue(plan.pending.isEmpty())
    }
}
