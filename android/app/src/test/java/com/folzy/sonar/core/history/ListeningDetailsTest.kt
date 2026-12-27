package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.ArtistRef
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class ListeningDetailsTest {
    private val day = LocalDate.parse("2026-10-25")
    private val zone = ZoneId.of("Europe/Berlin")
    private val start = Instant.parse("2026-10-25T00:30:00Z").toEpochMilli()
    private val now = start + 5_000_000
    private val track = makeTrack("local:/private/marker", "А и Б").copy(
        title = "Тест «曲»", coverUrl = "private-cover", url = "private-url",
        artists = listOf(ArtistRef("1", "А"), ArtistRef("2", "Б"), ArtistRef("1", " а ")),
    )
    private val plays = listOf(PlayRow(track.ref, "А", start, 21000), PlayRow(track.ref, "А", start + 3600001, 30123))
    private val tracks = mapOf(track.ref to track)
    private fun report(rows: List<PlayRow>) = ListeningHistory.report(rows, zone, day, 7, now)

    @Test fun graphKeepsOnlyExplicitDeduplicatedCreditsAndShowsSongs() {
        val solo = makeTrack("solo", "Name, Band & Singer")
        val rows = plays + PlayRow("solo", "X", start, 1) + PlayRow("missing", "Unknown", start, 1)
        val data = tracks + ("solo" to solo)
        val period = report(rows).period
        val credits = period.credits(data)
        assertEquals(listOf("А", "Б"), credits.map { it.name })
        val link = period.credits(data, credits.first()).single()
        assertEquals("Б", link.name)
        assertEquals(listOf(track), link.tracks)
        assertTrue(period.credits(emptyMap()).isEmpty())
        assertTrue(report(emptyList()).period.credits(data).isEmpty())
    }

    @Test fun highlightsCountStartsAndSplitElapsedTimeAcrossMonthsWithoutCountingOverlapTwice() {
        val earlier = start - 29 * DAY_MS
        val entries = plays + PlayRow("other", "Other", earlier, 60000) + PlayRow("nested", "Other", earlier, 45000)
        val period = ListeningHistory.report(entries, zone, day, 30, now).period
        assertEquals(day.minusDays(29), period.busiest?.key)
        assertEquals(60000L, period.busiest?.value)
        assertEquals(track.ref, period.top?.key)
        assertEquals(2, period.top?.value)
        assertNull(report(emptyList()).period.top)
        assertNull(report(emptyList()).period.busiest)
    }

    @Test fun exportMatchesWindowsFormatAcrossDstAndOmitsPrivateKeysByDefault() {
        val expected = javaClass.getResourceAsStream("/sonar-s08-format.json")!!.bufferedReader().use { it.readText() }
        val period = report(plays).period
        for (names in listOf(false, true)) for (times in listOf(false, true)) {
            val document = period.export(tracks, "ru", names, times) { it }
            if (names && times) assertEquals(Json.parseToJsonElement(expected), document)
            val keys = setOf("day", "listened_ms") + (if (names) setOf("title", "artist") else emptySet()) +
                (if (times) setOf("started_at") else emptySet())
            assertEquals(keys, document.getValue("columns").jsonObject.keys)
            for (entry in document.getValue("rows").jsonArray) assertEquals(keys, entry.jsonObject.keys)
            val text = document.toString()
            assertFalse("private" in text)
            assertEquals(names, "曲" in text)
            assertEquals(times, "30:00" in text)
            val bytes = text.encodeToByteArray()
            assertTrue(verifyListeningFile(bytes, bytes.inputStream()))
            assertFalse(verifyListeningFile(bytes, (bytes + 0.toByte()).inputStream()))
            assertFalse(verifyListeningFile(bytes, bytes.copyOf(bytes.size - 1).inputStream()))
            assertFalse(verifyListeningFile(bytes, bytes.reversedArray().inputStream()))
        }
    }

    @Test fun correctionPreservesOriginalPausesAndGuardsAccountRevisionAndBounds() {
        val dir = tempDir()
        try {
            var owner = "a"
            fun log() = PlayLog(File(dir, "log"), directWriter, owner = { owner })
            val journal = log()
            val spans = listOf(PlaySpan(start, start + 10000), PlaySpan(start + 50000, start + 55000))
            journal.started(track, start, 15000, spans)
            val original = journal.rows.single()
            fun edit(duration: Int) = journal.adjust(0, 1, original, duration, false, now)
            owner = "b"
            assertFalse(edit(3000))
            owner = "a"
            assertFalse(edit(-1))
            assertFalse(edit(5_000_000))
            assertTrue(edit(10250))
            assertFalse(edit(32000))
            val restored = log()
            val revised = restored.rows.single()
            assertEquals(15000, revised.originalMs)
            assertEquals(10250, revised.ms)
            assertEquals(start + 50250, revised.spans.last().end)
            assertEquals(10250L, report(restored.rows).month[day])
            assertEquals(10250L, StatsEngine.compute(restored.rows, tracks, StatsPeriod.Week, now, zone).totalMs)
            assertTrue(restored.adjust(0, 0, revised, 18000, true, now))
            assertEquals(start + 58000, restored.rows.single().spans.last().end)
            assertTrue(restored.adjust(0, 1, restored.rows.single(), 15000, false, now))
            assertEquals(original, log().rows.single())
        } finally { dir.deleteRecursively() }
    }

    @Test fun exclusionHidesOneOccurrenceWithItsOutcomeNotTheOtherOrTheOriginal() {
        val dir = tempDir()
        try {
            val log = PlayLog(File(dir, "log"), directWriter)
            fun history() = PlayHistory(File(dir, "history"), { start }, directWriter, log)
            val history = history()
            val song = makeTrack("sc:1", "A")
            repeat(2) {
                history.record(song)
                history.ended(song, song.durationMs, manualSkip = false)
            }
            val source = history.signals
            assertEquals(4, source.size)
            fun toggle(index: Int, hide: Boolean) = assertTrue(log.adjust(index, log.revision.value, log.rows[index], song.durationMs, hide, now))
            toggle(0, true)
            assertEquals(source.takeLast(2), history.signals)
            assertEquals(1.0, history.taste(emptyList()).plays["a"])
            assertEquals(listOf(song), history.recommendationRecent())
            toggle(1, true)
            assertTrue(history().signals.isEmpty())
            assertTrue(history.finishedRefs(10).isEmpty())
            assertTrue(history.recommendationRecent().isEmpty())
            assertEquals(listOf(song), history.recent.value)
            assertEquals(2, log.rows.size)
            toggle(0, false)
            toggle(1, false)
            assertEquals(source, history().signals)
        } finally { dir.deleteRecursively() }
    }
}
