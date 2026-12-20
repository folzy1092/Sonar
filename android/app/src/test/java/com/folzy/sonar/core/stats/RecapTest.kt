package com.folzy.sonar.core.stats

import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.TrackStat
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.Track
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** «Итоги месяца и года»: подсчёт по журналу — примеры один в один из `ios/SonarTests/RecapTests.swift` и `RecapMusicTests.swift`. */
class RecapTest {
    private val utc: ZoneId = ZoneOffset.UTC

    private fun at(y: Int, m: Int, d: Int, h: Int = 12): Long =
        LocalDate.of(y, m, d).atTime(h, 1).atZone(utc).toInstant().toEpochMilli()

    private fun day(y: Int, m: Int, d: Int): Long = RecapRef.startOf(LocalDate.of(y, m, d), utc)

    private fun row(ref: String, artist: String, date: Long, ms: Int) = PlayRow(ref, artist, date, ms)

    private fun makeTrack(ref: String, artist: String, cover: String? = null): Track {
        val prefix = if (ref.startsWith("ym")) "yma" else "sca"
        return Track(
            ref = ref,
            title = "Song $ref",
            artist = artist,
            artists = listOf(com.folzy.sonar.core.model.ArtistRef("$prefix:${artist.lowercase()}", artist, null)),
            durationMs = 200_000,
            coverUrl = cover,
        )
    }

    private val tracks = mapOf(
        "sc:1" to makeTrack("sc:1", "Alpha"),
        "sc:2" to makeTrack("sc:2", "Beta"),
        "ym:3" to makeTrack("ym:3", "alpha"),
    )

    /**
     * Ноябрь 2026: sc:9 (Gamma) слушали больше всех, но трека нет среди сохранённых — в топ и «на повторе» он не попадает.
     * В октябре — только Beta, это история до периода.
     */
    private val november: List<PlayRow> = buildList {
        add(row("sc:2", "Beta", at(2026, 10, 10, 10), 300_000))
        repeat(3) { add(row("sc:1", "Alpha", at(2026, 11, 3, 22), 200_000)) }
        add(row("ym:3", "alpha", at(2026, 11, 5, 22), 100_000))
        add(row("sc:2", "Beta", at(2026, 11, 5, 9), 60_000))
        repeat(4) { add(row("sc:9", "Gamma", at(2026, 11, 6, 9), 150_000)) }
    }

    private fun compute(rows: List<PlayRow>, ref: RecapRef, tracks: Map<String, Track> = this.tracks) =
        RecapEngine.compute(rows, tracks, ref, utc)

    @Test
    fun refIdsPreviousAndBounds() {
        assertEquals("month-2026-01", RecapRef.month(2026, 1).id)
        assertEquals("month-2026-11", RecapRef.month(2026, 11).id)
        assertEquals("year-2026", RecapRef.year(2026).id)
        assertEquals(RecapRef.month(2025, 12), RecapRef.month(2026, 1).previous)
        assertEquals(RecapRef.month(2026, 6), RecapRef.month(2026, 7).previous)
        assertEquals(RecapRef.year(2025), RecapRef.year(2026).previous)
        val dec = RecapRef.month(2026, 12).interval(utc)
        assertEquals(day(2026, 12, 1), dec?.start)
        assertEquals(day(2027, 1, 1), dec?.end)
        val year = RecapRef.year(2024).interval(utc)
        assertEquals(day(2024, 1, 1), year?.start)
        assertEquals(day(2025, 1, 1), year?.end)
    }

    @Test
    fun intervalFollowsLocalCalendar() {
        val berlin = ZoneId.of("Europe/Berlin")
        val nov = RecapRef.month(2026, 11).interval(berlin)
        assertEquals(day(2026, 11, 1) - 3_600_000L, nov?.start) // местная полночь на час раньше UTC
        assertEquals(day(2026, 12, 1) - 3_600_000L, nov?.end)
    }

    @Test
    fun percentsAlwaysSumTo100() {
        assertEquals(listOf(34, 33, 33), RecapEngine.percents(listOf(1, 1, 1)))
        assertEquals(listOf(67, 33), RecapEngine.percents(listOf(2, 1)))
        assertEquals(listOf(0, 0), RecapEngine.percents(listOf(0, 0)))
        assertEquals(emptyList(), RecapEngine.percents(emptyList()))
        assertEquals(listOf(93, 7), RecapEngine.percents(listOf(1_260_000, 100_000)))
    }

    @Test
    fun sixHundredHoursRemainPositiveAcrossRecapCards() {
        val plays = List(12_000) { row("sc:1", "Alpha", at(2026, 11, 3, 10), 180_000) }
        val recap = compute(plays, RecapRef.year(2026))
        val expected = 2_160_000_000L
        assertEquals(expected, recap.totalMs)
        assertEquals(expected, recap.topArtists.single().ms)
        assertEquals(expected, recap.topTracks.single().ms)
        assertEquals(expected, recap.hours.sum())
        assertEquals(expected, recap.longestDay?.ms)
        assertEquals(expected, recap.repeatTrack?.track?.ms)
        assertEquals(expected, recap.services.single().ms)
        assertEquals(100, recap.services.single().pct)
        assertEquals(10, recap.peakHour)
    }

    @Test
    fun monthTotalsAndTops() {
        val r = compute(november, RecapRef.month(2026, 11))
        assertEquals(1_360_000L, r.totalMs)
        assertEquals(9, r.plays)
        assertEquals(4, r.tracks)
        assertEquals(3, r.artists) // Alpha и alpha — один артист
        assertEquals(3, r.activeDays)
        assertEquals(353, r.deltaPct) // 1360 к 300 в октябре
        assertEquals(listOf("sc:1", "ym:3", "sc:2"), r.topTracks.map { it.track.ref })
        assertEquals(3, r.topTracks.first().plays)
        assertEquals(listOf("Alpha", "Gamma", "Beta"), r.topArtists.map { it.name })
        assertEquals(700_000L, r.topArtists.first().ms)
        assertNull(r.topArtists.first().ref) // одно имя у разных ref в SoundCloud и Яндекс Музыке
        assertNull(r.topArtists[1].ref) // Gamma нет среди сохранённых
    }

    @Test
    fun monthHourDayRepeatAndServices() {
        val r = compute(november, RecapRef.month(2026, 11))
        assertEquals(700_000L, r.hours[22])
        assertEquals(660_000L, r.hours[9])
        assertEquals(22, r.peakHour)
        // 3 и 6 ноября — по 600 000 мс: при равенстве — более ранний день
        assertEquals(RecapDay(day(2026, 11, 3), 600_000, 3), r.longestDay)
        assertEquals("sc:1", r.repeatTrack?.track?.track?.ref)
        assertEquals(3, r.repeatTrack?.count)
        assertEquals(day(2026, 11, 3), r.repeatTrack?.date)
        assertEquals(listOf(ServiceID.Sc, ServiceID.Ym), r.services.map { it.service })
        assertEquals(listOf(93, 7), r.services.map { it.pct })
        assertEquals("Alpha", r.newArtist?.artist?.name)
        assertEquals(day(2026, 11, 3), r.newArtist?.firstPlayed)
    }

    @Test
    fun cardsInOrder() {
        val r = compute(november, RecapRef.month(2026, 11))
        val cards = RecapEngine.cards(r)
        assertEquals(
            listOf("intro", "minutes", "tracks", "artists", "new_artist", "hour", "day", "repeat", "services"),
            cards.map { it.id },
        )
        assertEquals(RecapCard.Minutes(minutes = 23, delta = 353, days = 3, plays = 9), cards[1])
        assertNull(RecapEngine.coverUrl(r)) // у тестовых треков обложек нет
    }

    @Test
    fun coverComesFromTopTrackThenRepeat() {
        val withCover = tracks + ("sc:1" to makeTrack("sc:1", "Alpha", cover = "https://c/1.jpg"))
        assertEquals("https://c/1.jpg", RecapEngine.coverUrl(compute(november, RecapRef.month(2026, 11), withCover)))
    }

    @Test
    fun newArtistNeedsHistoryBeforePeriod() {
        val rows = november.filter { it.at >= day(2026, 11, 1) }
        val r = compute(rows, RecapRef.month(2026, 11))
        assertNull(r.newArtist)
        assertNull(r.deltaPct)
        assertFalse(RecapEngine.cards(r).map { it.id }.contains("new_artist"))
    }

    @Test
    fun emptyPeriodHasNoCards() {
        val r = compute(november, RecapRef.month(2026, 12))
        assertEquals(0L, r.totalMs)
        assertNull(r.peakHour)
        assertNull(r.longestDay)
        assertNull(r.repeatTrack)
        assertEquals(-100, r.deltaPct)
        assertEquals(emptyList(), RecapEngine.cards(r))
    }

    @Test
    fun yearSpansAllMonths() {
        val rows = november + row("sc:1", "Alpha", at(2025, 12, 31, 23), 50_000)
        val r = compute(rows, RecapRef.year(2026))
        assertEquals(1_660_000L, r.totalMs)
        assertEquals(Math.round(1_610_000.0 / 50_000.0 * 100).toInt(), r.deltaPct)
        assertEquals("Gamma", r.newArtist?.artist?.name) // Alpha слушал ещё в 2025
    }

    @Test
    fun repeatNeedsThreePlaysInOneDay() {
        val rows = listOf(
            row("sc:1", "Alpha", at(2026, 11, 3, 10), 1000),
            row("sc:1", "Alpha", at(2026, 11, 4, 10), 1000),
            row("sc:1", "Alpha", at(2026, 11, 5, 10), 1000),
        )
        assertNull(compute(rows, RecapRef.month(2026, 11)).repeatTrack)
    }

    @Test
    fun periodsNewestFirst() {
        val rows = listOf(
            row("sc:1", "A", at(2025, 12, 5), 1000),
            row("sc:1", "A", at(2026, 1, 5), 2000),
            row("sc:1", "A", at(2026, 11, 5), 3000),
            row("sc:1", "A", at(2026, 11, 6), 4000),
            row("sc:1", "A", at(2027, 3, 1), 9000), // в будущем — не считаем
        )
        val p = RecapEngine.periods(rows, at(2026, 11, 20), utc)
        assertEquals(listOf(RecapRef.month(2026, 11), RecapRef.month(2026, 1), RecapRef.month(2025, 12)), p.months.map { it.ref })
        assertEquals(listOf(7000L, 2000L, 1000L), p.months.map { it.totalMs })
        assertEquals(listOf(RecapRef.year(2026), RecapRef.year(2025)), p.years.map { it.ref })
        assertEquals(listOf(9000L, 1000L), p.years.map { it.totalMs })
        assertTrue(RecapEngine.periods(emptyList(), at(2026, 11, 20), utc).isEmpty)
    }

    @Test
    fun inviteTiming() {
        val big = RecapEngine.MIN_INVITE_MS
        val periods = RecapPeriods(
            months = listOf(RecapPeriod(RecapRef.month(2026, 11), big), RecapPeriod(RecapRef.month(2026, 10), big)),
            years = listOf(RecapPeriod(RecapRef.year(2026), big * 10)),
        )
        val invite = { now: Long, seen: String? -> RecapEngine.invite(now, periods, seen, utc) }
        assertEquals(RecapRef.month(2026, 10), invite(at(2026, 11, 3), null))
        assertEquals(RecapRef.month(2026, 10), invite(at(2026, 11, 7), null)) // первая неделя — включительно
        assertNull(invite(at(2026, 11, 8), null))
        assertNull(invite(at(2026, 11, 3), "month-2026-10"))
        assertEquals(RecapRef.year(2026), invite(at(2026, 12, 20), null))
        assertEquals(RecapRef.year(2026), invite(at(2027, 1, 2), null))
        assertNull(invite(at(2027, 1, 2), "year-2026"))
        assertNull(invite(at(2026, 10, 3), null)) // за сентябрь ничего нет
    }

    @Test
    fun inviteRemembersSeveralSeenRecaps() {
        val big = RecapEngine.MIN_INVITE_MS
        val periods = RecapPeriods(
            months = listOf(
                RecapPeriod(RecapRef.month(2026, 11), big),
                RecapPeriod(RecapRef.month(2026, 10), big),
                RecapPeriod(RecapRef.month(2025, 12), big),
            ),
            years = listOf(RecapPeriod(RecapRef.year(2026), big * 10), RecapPeriod(RecapRef.year(2025), big)),
        )
        val invite = { now: Long, seen: String? -> RecapEngine.invite(now, periods, seen, utc) }
        // открыл старые итоги из Статистики — приглашение на текущие не возвращается
        val seen = RecapEngine.markSeen(RecapEngine.markSeen("", "month-2026-10"), "month-2025-12")
        assertNull(invite(at(2026, 11, 2), seen))
        // начало декабря: сначала год, потом ноябрь
        assertEquals(RecapRef.year(2026), invite(at(2026, 12, 2), null))
        assertEquals(RecapRef.month(2026, 11), invite(at(2026, 12, 2), "year-2026"))
        assertNull(invite(at(2026, 12, 2), "year-2026,month-2026-11"))
        assertNull(invite(at(2026, 12, 20), "year-2026"))
        // начало января: прошлый год, потом декабрь
        assertEquals(RecapRef.month(2025, 12), invite(at(2026, 1, 3), "year-2025"))
    }

    @Test
    fun inviteCandidatesAroundNewYear() {
        assertEquals(listOf(RecapRef.year(2026), RecapRef.month(2026, 11)), RecapEngine.inviteCandidates(2026, 12, 1))
        assertEquals(listOf(RecapRef.year(2026)), RecapEngine.inviteCandidates(2026, 12, 8))
        assertEquals(listOf(RecapRef.year(2025), RecapRef.month(2025, 12)), RecapEngine.inviteCandidates(2026, 1, 7))
        assertEquals(emptyList(), RecapEngine.inviteCandidates(2026, 1, 8))
        assertEquals(listOf(RecapRef.month(2026, 4)), RecapEngine.inviteCandidates(2026, 5, 1))
        assertEquals(emptyList(), RecapEngine.inviteCandidates(2026, 5, 15))
    }

    @Test
    fun seenListIsBoundedWithoutDuplicates() {
        assertEquals(listOf("month-2026-10"), RecapEngine.seenIds("month-2026-10"))
        assertEquals(emptyList(), RecapEngine.seenIds(""))
        assertEquals(emptyList(), RecapEngine.seenIds(null))
        assertEquals(listOf("a", "b"), RecapEngine.seenIds(" a , ,b "))
        assertEquals("b,a", RecapEngine.markSeen("a,b", "a"))
        var raw = ""
        for (i in 0 until RecapEngine.MAX_SEEN + 5) raw = RecapEngine.markSeen(raw, "id-$i")
        val ids = RecapEngine.seenIds(raw)
        assertEquals(RecapEngine.MAX_SEEN, ids.size)
        assertEquals("id-5", ids.first())
        assertEquals("id-${RecapEngine.MAX_SEEN + 4}", ids.last())
    }

    @Test
    fun inviteNeedsEnoughListening() {
        val periods = RecapPeriods(months = listOf(RecapPeriod(RecapRef.month(2026, 10), RecapEngine.MIN_INVITE_MS - 1)))
        assertNull(RecapEngine.invite(at(2026, 11, 2), periods, null, utc))
    }

    @Test
    fun partOfDay() {
        assertEquals(
            listOf(0, 0, 1, 1, 2, 2, 3, 3, 0, 3),
            listOf(0, 5, 6, 11, 12, 17, 18, 23, 24, -1).map { RecapEngine.partOfDay(it) },
        )
    }

    @Test
    fun colorsFromCover() {
        val neutral = RecapColors.from(null)
        assertEquals(neutral, RecapColors.from(Rgb(128, 128, 128))) // серая — как без обложки
        val red = RecapColors.from(Rgb(220, 40, 40))
        assertNotEquals(neutral, red)
        assertTrue(Oklch.of(red.bg).l < 0.35)
        assertTrue(Oklch.of(red.bg2).l < Oklch.of(red.bg).l)
        assertTrue(Oklch.of(red.accent).l > 0.7)
        assertTrue(Oklch.of(red.accentInk).l < 0.35)
        assertEquals(Rgb(246, 246, 248), red.ink)
    }

    @Test
    fun hexColors() {
        assertEquals(Rgb(255, 85, 0), Rgb.fromHex("#FF5500"))
        assertEquals(Rgb(255, 204, 0), Rgb.fromHex("ffcc00"))
        assertNull(Rgb.fromHex("#FFF"))
        assertNull(Rgb.fromHex("#GG0000"))
    }

    @Test
    fun coverAccentSkipsGreyAndFindsColor() {
        val grey = IntArray(64) { 0xFF808080.toInt() }
        assertNull(CoverAccent.pick(grey))
        val orange = IntArray(64) { 0xFFFF5500.toInt() }
        val accent = CoverAccent.pick(orange)
        assertEquals(Rgb(255, 85, 0), accent)
        assertNull(CoverAccent.pick(IntArray(0)))
        assertNull(CoverAccent.pick(IntArray(16) { 0x00FF5500 })) // прозрачные пиксели не считаем
    }

    // ---- Музыка итогов (RecapMusicTests.swift) ----

    private val top = listOf("sc:1", "ym:2", "sc:3").map { TrackStat(makeTrack(it, "A"), 1, 1) }

    @Test
    fun musicPicksFirstTrack() {
        assertEquals("sc:1", RecapMusic.pick(top, { true })?.ref)
    }

    @Test
    fun musicSkipsUnavailable() {
        assertEquals("ym:2", RecapMusic.pick(top, { it.ref != "sc:1" })?.ref)
    }

    @Test
    fun musicSkipsAlreadyTried() {
        assertEquals("sc:3", RecapMusic.pick(top, { true }, setOf("sc:1", "ym:2"))?.ref)
    }

    @Test
    fun musicNoneLeftIsNull() {
        assertNull(RecapMusic.pick(top, { false }))
        assertNull(RecapMusic.pick(emptyList(), { true }))
    }

    @Test
    fun musicFadeEnds() {
        assertEquals(0.0, RecapMusic.fade(0.0, rising = true))
        assertEquals(1.0, RecapMusic.fade(1.0, rising = true))
        assertEquals(1.0, RecapMusic.fade(0.0, rising = false))
        assertEquals(0.0, RecapMusic.fade(1.0, rising = false))
        assertEquals(1.0, RecapMusic.fade(2.0, rising = true))
    }
}
