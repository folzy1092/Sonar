package com.folzy.sonar.core.history

import com.folzy.sonar.core.storage.PlaylistStore
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.*
import org.junit.Test

class ListeningHistoryTest {
    private val utc = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 3, 29)
    private val t = day.atStartOfDay(utc).toInstant().toEpochMilli()
    private val minute = 60_000L
    private val oneDay = 1440 * minute

    private fun row(ref: String, start: Long, end: Long, artist: String = ref) =
        PlayRow(ref, artist, start, (end - start).toInt(), listOf(PlaySpan(start, end)))

    @Test fun mergedSessionsIgnoreNestedDecksAndSplitAtExactlyThirtyMinutes() {
        val rows = listOf(
            row("A", t, t + 10 * minute), row("B", t + minute, t + 5 * minute),
            row("C", t + 9 * minute, t + 11 * minute), row("D", t + 41 * minute - 1, t + 44 * minute),
            row("E", t + 74 * minute, t + 75 * minute),
        )
        val report = ListeningHistory.report(rows.reversed(), utc, day, 7, t + oneDay)
        assertEquals(2, report.sessions.size)
        assertEquals(14 * minute + 1, report.sessions.first().ms)
        assertEquals(4 * minute, report.sessions.first().plays[1].overlapMs)
        assertEquals(15 * minute + 1, report.month[day])
        val stats = StatsEngine.compute(rows, emptyMap(), StatsPeriod.Week, t + oneDay, utc)
        assertEquals(report.month[day], stats.totalMs)
        assertEquals(stats.totalMs, stats.buckets.sumOf { it.ms })
    }

    @Test fun calendarSplitsMidnightAndSurvivesShortAndLongLocalDays() {
        val rows = listOf(row("a", t - 10_000, t + 5_000))
        val here = ListeningHistory.report(rows, utc, day, 7, t + oneDay)
        assertEquals(5_000L, here.month[day])
        assertEquals(10_000L, here.month[day.minusDays(1)])
        val zone = ZoneId.of("Europe/Berlin")
        assertEquals(15_000L, ListeningHistory.report(rows, zone, day, 7, t + oneDay).month[day])
        for ((date, hours) in listOf(day to 23, LocalDate.of(2026, 10, 25) to 25)) {
            val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val report = ListeningHistory.report(listOf(row("all", start, end)), zone, date, 30, end)
            assertEquals(hours * 60 * minute, report.month[date])
        }
    }

    @Test fun equalPeriodsUseFirstKnownArtistAndOnlyTheClosestPreviousPlay() {
        fun ago(ref: String, n: Int, artist: String) = row(ref, t - n * oneDay, t - n * oneDay + minute, artist)
        val rows = listOf(ago("a", 31, "Old"), ago("b", 30, "Old"), ago("b", 9, "OLD"),
            ago("a", 1, "Old"), ago("a", 0, "old"), ago("b", 0, "Old"), ago("c", 0, "New"), ago("f", -1, "Future"))
        val report = ListeningHistory.report(rows, utc, day, 7, t + oneDay)
        assertEquals(listOf(1, 4), report.samples.map { it.plays })
        assertEquals(listOf(0, 1), report.samples.map { it.newArtists })
        assertEquals(1, report.samples.last().repeats)
        assertEquals(75, report.samples.last().uniquePercent)
        assertEquals(listOf("a"), report.rediscoveries.map { it.ref })
        for (days in listOf(7, 30, 90)) {
            val empty = ListeningHistory.report(emptyList(), utc, day, days, t + oneDay)
            assertTrue(empty.month.values.all { it == 0L })
            assertEquals(31, empty.month.size)
            assertTrue(empty.sessions.isEmpty())
            assertTrue(empty.samples.all { it.uniquePercent == null && it.first.plusDays(days - 1L) == it.last })
        }
    }

    @Test fun actualTicksSkipPausesAndSeeksAndKeepAnEarlierDeckOverlap() {
        val track = makeTrack("one", "A", 1_000)
        val meter = ListeningMeter()
        assertTrue(meter.begin(track, 500, 500, now = t))
        meter.tick(track, 1_000, true, now = t + 500)
        meter.tick(track, 1_000, false, now = t + 1000)
        meter.tick(track, 1_000, true, now = t + 40 * minute)
        meter.tick(track, 10_000, true, now = t + 40 * minute + 500)
        meter.tick(track, 10_500, true, now = t + 40 * minute + 1_000)
        assertEquals(listOf(PlaySpan(t - 500, t + 500), PlaySpan(t + 40 * minute + 500, t + 40 * minute + 1_000)), meter.spans())
        meter.reset()
        assertNull(meter.spans())
    }

    @Test fun legacyLocalHistoryAndOwnerProfilesAreSeparateAfterRelaunchAndClear() {
        val dir = tempDir()
        try {
            var owner: String? = null
            fun log() = PlayLog(File(dir, "log"), directWriter, owner = { owner })
            val journal = log()
            val track = makeTrack("one", "A")
            journal.started(track, t, 1000)
            assertTrue(ListeningHistory.report(journal.rows, utc, day, 7, t + oneDay).sessions.single().plays.single().estimated)
            owner = "owner-a"
            assertTrue(journal.rows.isEmpty())
            journal.started(track, t, 2000, listOf(PlaySpan(t, t + 2_000)))
            owner = "owner-b"
            assertTrue(journal.tracks.isEmpty())
            journal.started(track.copy(title = "B"), t, 3000)
            assertEquals("B", log().tracks.getValue("one").title)
            journal.clear()
            owner = "owner-a"
            assertEquals(track.title, log().tracks.getValue("one").title)
            assertEquals(PlaySpan(t, t + 2_000), log().rows.single().spans.single())
            owner = null
            assertEquals(1000, log().rows.single().ms)
        } finally { dir.deleteRecursively() }
    }

    @Test fun newPlaylistCannotBeSeenOrSyncedBeforePrivacyIsSet() {
        val dir = tempDir()
        try {
            val store = PlaylistStore(File(dir, "lists"), writer = directWriter)
            val tracks = listOf(makeTrack("one", "A"))
            val hidden = mutableSetOf<String>()
            store.onChange = { assertTrue(store.playlists.value.all { it.id in hidden }) }
            assertNull(store.createPrivate("P", tracks) { false })
            assertTrue(store.playlists.value.isEmpty())
            val id = store.createPrivate("P", tracks) {
                assertTrue(store.playlists.value.isEmpty())
                hidden.add(it)
            }
            assertEquals(id, store.playlists.value.single().id)
        } finally { dir.deleteRecursively() }
    }
}
