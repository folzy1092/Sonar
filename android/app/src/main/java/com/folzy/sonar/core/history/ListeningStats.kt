package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.Track
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor

// Порт `ios/Sonar/Core/Stats/ListeningStats.swift` (как `Stats.svelte` / `store/stats.rs` на ПК, без «дня» и «полугода»).
// **Менять в обоих местах: iOS и Android.** Отличия: время — миллисекунды Unix, а `Calendar` — `ZoneId` (по умолчанию
// местный пояс; тесты передают UTC); начало дня и месяца у столбика — мс Unix.

/** Период «Статистики». */
enum class StatsPeriod {
    Week, Month, Year, All,
}

/** Столбик графика: день (неделя, месяц) или месяц (год, всё время). */
data class StatsBucket(
    /** Начало дня / месяца (местное время), мс Unix. */
    val start: Long,
    val unit: Unit,
    val ms: Long,
) {
    enum class Unit { Day, Month }
}

data class ArtistStat(
    val name: String,
    val ref: String?,
    val avatarUrl: String?,
    val ms: Long,
    val plays: Int,
) {
    val id: String get() = name.lowercase()
}

data class TrackStat(val track: Track, val plays: Int, val ms: Long) {
    val id: String get() = track.ref
}

/**
 * Итоги за период — те же поля, что `Stats` в docs/API.md §5 / `store/stats.rs`, плюс раскладка по часам и дням недели
 * для колец и столбиков.
 */
data class ListeningStats(
    val period: StatsPeriod,
    val totalMs: Long = 0,
    /** Изменение времени к прошлому такому же периоду, % (null — сравнивать не с чем). */
    val deltaPct: Int? = null,
    val buckets: List<StatsBucket> = emptyList(),
    /** Прослушиваний по часу суток (0–23, местное время). */
    val hours: List<Int> = List(24) { 0 },
    /** Прослушиваний по дню недели: 0 — пн … 6 — вс. */
    val weekdays: List<Int> = List(7) { 0 },
    val artists: List<ArtistStat> = emptyList(),
    val tracks: List<TrackStat> = emptyList(),
    /** Прослушиваний, разных треков, разных артистов. */
    val plays: Int = 0,
    val trackCount: Int = 0,
    val artistCount: Int = 0,
    /** Дней подряд со слушанием (по сегодня или вчера) — за всё время. */
    val streakDays: Int = 0,
    val peakHour: Int? = null,
    /** Треков в день — в среднем по дням, когда слушал. */
    val perDay: Int = 0,
    val favWeekday: Int? = null,
) {
    val isEmpty: Boolean get() = plays == 0
    val totalMinutes: Int get() = StatsEngine.roundHalfAway(totalMs / 60_000.0)
    val totalHours: Int get() = (totalMs / 3_600_000).toInt()
}

object StatsEngine {
    const val TOP_ARTISTS = 10
    const val TOP_TRACKS = 10
    private const val WEEK_DAYS = 7
    private const val MONTH_DAYS = 30
    private const val YEAR_MONTHS = 12
    private const val ALL_MONTHS = 24
    private const val ALL_MIN_MONTHS = 6

    private class ArtistAcc(val name: String) {
        var ms = 0L
        var plays = 0
    }

    private class TrackAcc(var last: Long) {
        var plays = 0
        var ms = 0L
    }

    /** Посчитать статистику за период. [now] — мс Unix; [zone] — местный пояс (тесты передают UTC). */
    fun compute(
        rows: List<PlayRow>,
        tracks: Map<String, Track>,
        period: StatsPeriod,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ListeningStats {
        val today = dayOf(now, zone)
        val from = periodStart(period, today, previous = false)?.let { startMs(it, zone) }
        val measured = ListeningHistory.measuredRows(rows)
        val inPeriod = measured.filter { it.at <= now && (from == null || it.at >= from) }

        val totalMs = inPeriod.sumOf { it.ms.toLong() }
        var deltaPct: Int? = null
        val previous = periodStart(period, today, previous = true)
        if (from != null && previous != null) {
            val prevFrom = startMs(previous, zone)
            val prev = measured.filter { it.at >= prevFrom && it.at < from }.sumOf { it.ms.toLong() }
            if (prev > 0) deltaPct = roundHalfAway((totalMs - prev).toDouble() / prev * 100)
        }

        val byArtist = LinkedHashMap<String, ArtistAcc>()
        val byTrack = LinkedHashMap<String, TrackAcc>()
        val days = HashSet<LocalDate>()
        val hours = IntArray(24)
        val weekdays = IntArray(7)
        for (row in inPeriod) {
            val time = Instant.ofEpochMilli(row.at).atZone(zone)
            val artist = byArtist.getOrPut(row.artist.lowercase()) { ArtistAcc(row.artist) }
            artist.ms += row.ms
            artist.plays += 1
            val track = byTrack.getOrPut(row.ref) { TrackAcc(row.at) }
            track.plays += 1
            track.ms += row.ms
            track.last = maxOf(track.last, row.at)
            hours[time.hour] += 1
            weekdays[time.dayOfWeek.value - 1] += 1
            days.add(time.toLocalDate())
        }

        val artistList = byArtist.values.sortedWith(
            compareByDescending<ArtistAcc> { it.ms }.thenByDescending { it.plays }.thenBy { it.name },
        )
        val faces = artistFaces(tracks)
        val topArtists = artistList.take(TOP_ARTISTS).map { a ->
            val face = faces[a.name.lowercase()]
            ArtistStat(a.name, face?.ref, face?.avatarUrl, a.ms, a.plays)
        }
        val topTracks = byTrack.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, TrackAcc>> { it.value.plays }
                    .thenByDescending { it.value.ms }.thenByDescending { it.value.last },
            )
            .mapNotNull { (ref, v) -> tracks[ref]?.let { TrackStat(it, v.plays, v.ms) } }
            .take(TOP_TRACKS)

        val allDays = if (period == StatsPeriod.All) days else rows.mapTo(HashSet()) { dayOf(it.at, zone) }
        val hourList = hours.toList()
        val weekdayList = weekdays.toList()
        return ListeningStats(
            period = period,
            totalMs = totalMs,
            deltaPct = deltaPct,
            buckets = buckets(period, inPeriod, today, zone),
            hours = hourList,
            weekdays = weekdayList,
            artists = topArtists,
            tracks = topTracks,
            plays = inPeriod.size,
            trackCount = byTrack.size,
            artistCount = byArtist.size,
            streakDays = streak(allDays, today),
            peakHour = argmax(hourList),
            perDay = if (days.isEmpty()) 0 else roundHalfAway(inPeriod.size.toDouble() / days.size),
            favWeekday = argmax(weekdayList),
        )
    }

    /** Индекс наибольшего (первый при равенстве), null — всё нули. */
    fun argmax(values: List<Int>): Int? {
        val top = values.maxOrNull() ?: return null
        return if (top > 0) values.indexOf(top) else null
    }

    /** Дни подряд со слушанием, заканчивая сегодня (или вчера — сегодня ещё не слушал). */
    fun streak(days: Set<LocalDate>, today: LocalDate): Int {
        var day = if (today in days) today else today.minusDays(1)
        var n = 0
        while (day in days) {
            n += 1
            day = day.minusDays(1)
        }
        return n
    }

    /**
     * Столбики: неделя — 7 дней, месяц — 30 дней, год — 12 месяцев, всё время — до 24 месяцев без пустых в начале, но не
     * меньше полугода.
     */
    fun buckets(period: StatsPeriod, rows: List<PlayRow>, today: LocalDate, zone: ZoneId): List<StatsBucket> {
        if (period == StatsPeriod.Week || period == StatsPeriod.Month) {
            val n = if (period == StatsPeriod.Week) WEEK_DAYS else MONTH_DAYS
            val first = requireNotNull(periodStart(period, today, previous = false))
            val starts = (0 until n).map { first.plusDays(it.toLong()) }
            val ms = LongArray(n)
            val index = starts.withIndex().associate { (i, d) -> d to i }
            for (row in rows) index[dayOf(row.at, zone)]?.let { ms[it] += row.ms }
            return starts.mapIndexed { i, d -> StatsBucket(startMs(d, zone), StatsBucket.Unit.Day, ms[i]) }
        }
        val n = if (period == StatsPeriod.Year) YEAR_MONTHS else ALL_MONTHS
        val first = periodStart(period, today, previous = false)?.let(YearMonth::from)
            ?: YearMonth.from(today).minusMonths((n - 1).toLong())
        val starts = (0 until n).map { first.plusMonths(it.toLong()) }
        val ms = LongArray(n)
        val index = starts.withIndex().associate { (i, m) -> m to i }
        for (row in rows) index[YearMonth.from(dayOf(row.at, zone))]?.let { ms[it] += row.ms }
        val out = starts.mapIndexed { i, m -> StatsBucket(startMs(m.atDay(1), zone), StatsBucket.Unit.Month, ms[i]) }
        if (period != StatsPeriod.All) return out
        val firstFilled = out.indexOfFirst { it.ms > 0 }.let { if (it < 0) out.size else it }
        return out.drop(minOf(firstFilled, maxOf(0, out.size - ALL_MIN_MONTHS)))
    }

    private fun periodStart(period: StatsPeriod, today: LocalDate, previous: Boolean): LocalDate? {
        val windows = if (previous) 2L else 1L
        return when (period) {
            StatsPeriod.Week -> today.minusDays(windows * WEEK_DAYS - 1)
            StatsPeriod.Month -> today.minusDays(windows * MONTH_DAYS - 1)
            StatsPeriod.Year -> YearMonth.from(today).minusMonths(windows * YEAR_MONTHS - 1).atDay(1)
            StatsPeriod.All -> null
        }
    }

    /** Артист → ref и аватар. Два разных ref с одним именем оставляют имя без ссылки. */
    fun artistFaces(tracks: Map<String, Track>): Map<String, ArtistFace> {
        val out = HashMap<String, ArtistFace>()
        val ambiguous = HashSet<String>()
        for (track in tracks.values) {
            for (artist in track.artists) {
                val key = artist.name.lowercase()
                if (key in ambiguous || artist.ref.isBlank()) continue
                val known = out[key]
                if (known != null && known.ref != artist.ref) {
                    out.remove(key)
                    ambiguous.add(key)
                    continue
                }
                val avatar = artist.avatarUrl?.takeIf { it.isNotBlank() }
                val preferred = listOfNotNull(known?.avatarUrl, avatar).minOrNull()
                out[key] = ArtistFace(artist.ref, preferred)
            }
        }
        return out
    }

    /** Округление к ближайшему, половина — от нуля (как `rounded()` в Swift). */
    fun roundHalfAway(value: Double): Int = (if (value < 0) -floor(abs(value) + 0.5) else floor(value + 0.5)).toInt()

    private fun dayOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    private fun startMs(day: LocalDate, zone: ZoneId): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()
}

/** Ref и аватар артиста из сохранённых треков. */
data class ArtistFace(val ref: String, val avatarUrl: String?)
