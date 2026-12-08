package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.ArtistRef
import java.io.File
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test

/** `testPlayLogStartedEndedAndPersists` из `ios/SonarTests/StatsTests.swift` и правила `PlayLog.swift`. */
class PlayLogTest {
    private lateinit var dir: File
    private val now = 1_794_916_800_000L

    @Before
    fun setUp() {
        dir = tempDir()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun log() = PlayLog(File(dir, "plays.json"), writer = directWriter)

    @Test
    fun startedEndedAndPersists() {
        val log = log()
        val track = makeTrack("sc:1", "Alpha", durationMs = 200_000)
        log.started(track, now, 30_000)
        log.ended(track, 150_000, now + 200_000)
        log.ended(track, 10_000, now + 300_000) // меньше — не трогаем

        assertEquals(1, log.rows.size)
        assertEquals(150_000, log.rows[0].ms)
        assertEquals("Alpha", log.rows[0].artist)

        val again = log()
        assertEquals(log.rows, again.rows)
        assertEquals(track.title, again.tracks["sc:1"]?.title)
        assertTrue(again.fileBytes > 0)
        again.clear()
        assertTrue(log().rows.isEmpty())
    }

    @Test
    fun endedIgnoresRowOlderThanSixHours() {
        val log = log()
        val track = makeTrack("sc:1", "A")
        log.started(track, now, 30_000)
        log.ended(track, 150_000, now + 6 * 3_600_000L)

        assertEquals(30_000, log.rows[0].ms)
    }

    @Test
    fun endedUpdatesLastRowOfThatTrackOnly() {
        val log = log()
        val a = makeTrack("sc:1", "A")
        val b = makeTrack("sc:2", "B")
        log.started(a, now, 30_000)
        log.started(b, now + 1, 30_000)
        log.started(a, now + 2, 30_000)
        log.ended(a, 100_000, now + 1000)

        assertEquals(listOf(30_000, 30_000, 100_000), log.rows.map { it.ms })
    }

    @Test
    fun endedWithoutRowDoesNothing() {
        val log = log()
        log.ended(makeTrack("sc:1", "A"), 100_000, now)

        assertTrue(log.rows.isEmpty())
        assertEquals(0, log.revision.value)
    }

    @Test
    fun startedClampsNegativeAndBumpsRevision() {
        val log = log()
        log.started(makeTrack("sc:1", "A"), now, -5)

        assertEquals(0, log.rows[0].ms)
        assertEquals(1, log.revision.value)
    }

    @Test
    fun mainArtistIsFirstTrimmedNameOrFallsBackToLine() {
        val track = makeTrack("sc:1", "Line").copy(artists = listOf(ArtistRef("sca:1", "  First  "), ArtistRef("sca:2", "Second")))
        assertEquals("First", PlayLog.mainArtist(track))
        assertEquals("Line", PlayLog.mainArtist(track.copy(artists = emptyList())))
        assertEquals("Line", PlayLog.mainArtist(track.copy(artists = listOf(ArtistRef("sca:1", "   ")))))
    }

    @Test
    fun rowLimitDropsOldestRowsAndTheirTracks() {
        val log = PlayLog(File(dir, "plays.json"), writer = Executor { }, rowLimit = 100)
        for (i in 0 until 103) log.started(makeTrack("sc:$i", "A"), now + i, 1)

        assertEquals(100, log.rows.size)
        assertEquals("sc:3", log.rows.first().ref)
        assertEquals(100, log.tracks.size)
        assertEquals(50_000, PlayLog.ROW_LIMIT)
    }

    @Test
    fun fileKeepsCompactRowKeys() {
        val log = log()
        log.started(makeTrack("sc:1", "A"), now, 30_000)

        val text = File(dir, "plays.json").readText()
        assertTrue(text.contains("\"r\":\"sc:1\""), text)
        assertTrue(text.contains("\"m\":30000"), text)
    }
}
