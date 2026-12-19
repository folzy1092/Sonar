package com.folzy.sonar.core.history

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** `StatsTests.swift`: подсчёт `StatsEngine` — те же случаи, UTC вместо `Calendar`. */
class ListeningStatsTest {
    private val utc: ZoneId = ZoneOffset.UTC

    /** 2026-11-17 12:00 UTC — вторник. */
    private val now = 1_794_916_800_000L

    private fun row(ref: String, artist: String, daysAgo: Double, hour: Int? = null, ms: Int = 180_000): PlayRow {
        var at = now - (daysAgo * DAY_MS).toLong()
        if (hour != null) {
            val day = Instant.ofEpochMilli(at).atZone(utc).toLocalDate().atStartOfDay(utc).toInstant().toEpochMilli()
            at = day + hour * 3_600_000L + 60_000
        }
        return PlayRow(ref, artist, at, ms)
    }

    private fun compute(rows: List<PlayRow>, period: StatsPeriod, tracks: Map<String, com.folzy.sonar.core.model.Track> = emptyMap()) =
        StatsEngine.compute(rows, tracks, period, now, utc)

    @Test
    fun nowIsTuesday() {
        assertEquals(java.time.DayOfWeek.TUESDAY, Instant.ofEpochMilli(now).atZone(utc).dayOfWeek)
        assertNull(StatsEngine.argmax(listOf(0, 0)))
        assertEquals(1, StatsEngine.argmax(listOf(1, 3, 3)))
    }

    @Test
    fun streakCountsBackFromTodayOrYesterday() {
        val today = LocalDate.of(2026, 11, 17)
        val day = { n: Long -> today.minusDays(n) }

        assertEquals(3, StatsEngine.streak(setOf(day(0), day(1), day(2), day(4)), today))
        assertEquals(2, StatsEngine.streak(setOf(day(1), day(2)), today))
        assertEquals(0, StatsEngine.streak(setOf(day(2)), today))
    }

    @Test
    fun totalsTopsAndDelta() {
        val tracks = mapOf(
            "sc:1" to makeTrack("sc:1", "Alpha", avatar = "https://a/alpha.jpg"),
            "sc:2" to makeTrack("sc:2", "Beta"),
            "sc:3" to makeTrack("sc:3", "alpha"),
        )
        val rows = listOf(
            row("sc:1", "Alpha", 1.0, hour = 22),
            row("sc:1", "Alpha", 2.0, hour = 22),
            row("sc:2", "Beta", 2.0, hour = 9, ms = 60_000),
            row("sc:3", "alpha", 3.0, hour = 22),
            // прошлая неделя — только для «к прошлому периоду»
            row("sc:2", "Beta", 10.0, ms = 300_000),
        )

        val s = compute(rows, StatsPeriod.Week, tracks)

        assertEquals(4, s.plays)
        assertEquals(3, s.trackCount)
        assertEquals(2, s.artistCount) // Alpha и alpha — один артист
        assertEquals(600_000, s.totalMs)
        assertEquals(10, s.totalMinutes)
        assertEquals(100, s.deltaPct) // 600 к 300
        assertEquals("Alpha", s.artists.first().name)
        assertEquals(3, s.artists.first().plays)
        assertEquals("sca:alpha", s.artists.first().ref)
        assertEquals("https://a/alpha.jpg", s.artists.first().avatarUrl)
        assertEquals("sc:1", s.tracks.first().track.ref)
        assertEquals(2, s.tracks.first().plays)
        assertEquals(22, s.peakHour)
        assertEquals(1, s.hours[9])
        assertEquals(1, s.perDay) // 4 прослушивания за 3 дня
        assertEquals(3, s.streakDays) // сегодня не слушал — серия от вчера: 3 дня
        assertEquals(7, s.buckets.size)
        assertEquals(LocalDate.of(2026, 11, 17).atStartOfDay(utc).toInstant().toEpochMilli(), s.buckets.last().start)
        assertEquals(600_000L, s.buckets.sumOf { it.ms })
    }

    @Test
    fun streakUsesAllTimeEvenForShortPeriod() {
        val s = compute(listOf(row("sc:1", "A", 0.0), row("sc:1", "A", 1.0), row("sc:1", "A", 2.0)), StatsPeriod.Week)

        assertEquals(3, s.streakDays)
        assertTrue(s.tracks.isEmpty()) // трека нет в журнале — в топ не попадает
        assertEquals(1, s.trackCount)
    }

    @Test
    fun futureAndOldRowsOutsidePeriod() {
        val rows = listOf(row("sc:1", "A", 40.0), row("sc:1", "A", -1.0))

        val month = compute(rows, StatsPeriod.Month)
        assertTrue(month.isEmpty)
        assertEquals(-100, month.deltaPct) // в прошлом месяце слушал, в этом — нет

        val all = compute(rows, StatsPeriod.All)
        assertEquals(1, all.plays)
        assertNull(all.deltaPct) // за всё время сравнивать не с чем
    }

    @Test
    fun monthlyBucketsTrimLeadingEmptyButKeepHalfYear() {
        val rows = listOf(row("sc:1", "A", 0.0, ms = 1000), row("sc:1", "A", 60.0, ms = 2000))

        val all = compute(rows, StatsPeriod.All)
        assertEquals(6, all.buckets.size)
        assertEquals(1000L, all.buckets.last().ms)
        assertEquals(StatsBucket.Unit.Month, all.buckets.last().unit)

        val year = compute(rows, StatsPeriod.Year)
        assertEquals(12, year.buckets.size)
        assertEquals(3000L, year.buckets.sumOf { it.ms })

        val longAgo = (0 until 20).map { row("sc:1", "A", it * 30.0, ms = 1) }
        assertEquals(20, compute(longAgo, StatsPeriod.All).buckets.size) // апрель 2025 … ноябрь 2026
    }

    @Test
    fun weekdayAndPerDay() {
        val rows = listOf(row("sc:1", "A", 0.0), row("sc:2", "A", 0.0), row("sc:3", "A", 7.0))

        val s = compute(rows, StatsPeriod.Month)

        assertEquals(1, s.favWeekday) // вторник
        assertEquals(3, s.weekdays[1])
        assertEquals(2, s.perDay) // 3 за 2 дня → 1.5 → 2
    }

    @Test
    fun sundayIsIndexSix() {
        val sunday = LocalDate.of(2026, 11, 15).atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

        val s = compute(listOf(PlayRow("sc:1", "A", sunday, 1000)), StatsPeriod.Week)

        assertEquals(6, s.favWeekday)
        assertEquals(10, s.peakHour)
    }

    @Test
    fun topArtistsSortByTimeThenPlaysThenName() {
        val rows = listOf(
            row("sc:1", "Zed", 1.0, ms = 100),
            row("sc:2", "Abe", 1.0, ms = 100),
            row("sc:3", "Big", 1.0, ms = 500),
        )

        assertEquals(listOf("Big", "Abe", "Zed"), compute(rows, StatsPeriod.Week).artists.map { it.name })
    }

    @Test
    fun topTracksAreCappedAtTen() {
        val tracks = (0 until 15).associate { "sc:$it" to makeTrack("sc:$it", "A") }
        val rows = (0 until 15).map { row("sc:$it", "A", 1.0) }

        assertEquals(StatsEngine.TOP_TRACKS, compute(rows, StatsPeriod.Week, tracks).tracks.size)
    }

    @Test
    fun roundingGoesAwayFromZero() {
        assertEquals(2, StatsEngine.roundHalfAway(1.5))
        assertEquals(-1, StatsEngine.roundHalfAway(-0.5))
        assertEquals(-2, StatsEngine.roundHalfAway(-1.5))
        assertEquals(0, StatsEngine.roundHalfAway(0.4))
    }

    @Test
    fun chartAndTotalsUseSameLocalBoundaries() {
        val zone = ZoneId.of("America/New_York")
        val end = Instant.parse("2026-03-10T12:00:00Z").toEpochMilli()
        val date = LocalDate.of(2026, 3, 10)
        for ((period, firstDate) in listOf(
            StatsPeriod.Week to date.minusDays(6),
            StatsPeriod.Month to date.minusDays(29),
            StatsPeriod.Year to LocalDate.of(2025, 4, 1),
        )) {
            val first = firstDate.atStartOfDay(zone).toInstant().toEpochMilli()
            val rows = listOf(
                PlayRow("sc:1", "A", first - 1, 200),
                PlayRow("sc:1", "A", first, 100),
                PlayRow("sc:1", "A", first + 1, 100),
                PlayRow("sc:1", "A", end, 100),
                PlayRow("sc:1", "A", end + 1, 200),
            )
            val stats = StatsEngine.compute(rows, emptyMap(), period, end, zone)
            assertEquals(300L, stats.totalMs)
            assertEquals(300L, stats.buckets.sumOf { it.ms })
            assertEquals(first, stats.buckets.first().start)
            assertEquals(50, stats.deltaPct)
        }
    }

    @Test
    fun intBoundaryAndSixHundredHoursUseLongAcrossTheStats() {
        val track = makeTrack("sc:1", "A")
        for (total in listOf(Int.MAX_VALUE - 1L, Int.MAX_VALUE + 1L, 2_160_000_000L)) {
            val fullPlays = (total / 180_000).toInt()
            val rows = List(fullPlays) { row(track.ref, "A", 0.0) } +
                listOfNotNull((total % 180_000).toInt().takeIf { it > 0 }?.let { row(track.ref, "A", 0.0, ms = it) })
            val stats = compute(rows, StatsPeriod.All, mapOf(track.ref to track))
            assertEquals(total, stats.artists.single().ms)
            assertEquals(total, stats.tracks.single().ms)
            assertEquals(total, stats.buckets.last().ms)
        }
    }

    @Test
    fun namesakesNeverContributeEachOthersProfile() {
        val a = makeTrack("sc:1", "Artist")
        val original = a.artists.single()
        val b = a.copy(ref = "sc:2", artists = listOf(original.copy(ref = "sca:2", avatarUrl = "https://a/b.png")))
        for (tracks in listOf(listOf(a, b), listOf(b, a))) {
            val stats = compute(listOf(row(a.ref, "Artist", 0.0)), StatsPeriod.Week, tracks.associateBy { it.ref })
            assertNull(stats.artists.single().ref)
            assertNull(stats.artists.single().avatarUrl)
        }
        val picture = a.copy(ref = "sc:3", artists = listOf(original.copy(avatarUrl = "https://a/a.png")))
        val secondPicture = picture.copy(ref = "sc:4", artists = listOf(original.copy(avatarUrl = "https://a/z.png")))
        assertEquals(ArtistFace(original.ref, "https://a/a.png"),
            StatsEngine.artistFaces(listOf(secondPicture, picture, a).associateBy { it.ref })["artist"])
    }

    @Test
    fun emptyRowsGiveEmptyStats() {
        val s = compute(emptyList(), StatsPeriod.Week)

        assertTrue(s.isEmpty)
        assertEquals(0, s.perDay)
        assertNull(s.peakHour)
        assertEquals(0, s.streakDays)
        assertEquals(7, s.buckets.size)
    }
}
